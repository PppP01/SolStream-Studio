/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.GlShaderBank
import com.solgaming.solstreamstudio.SolVideoPipeline
import com.solgaming.solstreamstudio.recorder.SolHudAndQrRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * OpenGL ES 3.0/2.0 EGL Config, 10 Hz Blur FBO, SolClarity™ 3.0 (L1-Cached 3D LUT) Composite Pass,
 * 1-Tap Bilinear Tactical HUD Loupes, Clean Offscreen Screenshot FBO & Framing Geometry Engine:
 * Offloads all GPU drawing & coordinate math cleanly out of SolVideoPipeline.kt.
 */
internal object SolGlCompositorHelper {

    const val BLUR_FBO_WIDTH = 270
    const val BLUR_FBO_HEIGHT = 480
    const val BLUR_FBO_REFRESH_INTERVAL_MS = 100L // 10 Hz (-33.3% blur FBO GPU load vs 15 Hz)

    private val HDR10_LOUPE_BORDER_RGB = GlShaderBank.applySdrGraphicsToHdr10HlgCpu(0.0f, 0.72f, 0.90f)

    data class VisualDrawState(
        val framingMode: String,
        val smartZoomPercent: Int,
        val landscapeFlip: Int,
        val upscalerMode: String,
        val cinemaGradeMode: String,
        val amoledVivid: Boolean,
        val shadowBoost: Boolean,
        val colorTempFilter: String,
        val gpuSharpen: Boolean,
        val shortsBackdropMode: String,
        val overlayPosition: String,
        val bannerPosition: String,
        val minimapShieldEnabled: Boolean,
        val minimapShieldCorner: String,
        val keyboardBlurActive: Boolean,
        val hudTelemetryCorner: String,
        val qrOverlayCorner: String,
        val pngTuberCorner: String,
        val pngTuberSizePercent: Int,
        val shortsVerticalAnchor: String,
        val shortsMinimapLoupe: String,
        val shortsScoreLoupe: String,
        val shortsHeaderLayout: Boolean,
        val shortsLoupesPaused: Boolean,
        val liveAvgQp: Int
    )

    data class CompositePassArgs(
        val visual: VisualDrawState,
        val oesHandles: GlShaderBank.OesHandles,
        val rgbaHandles: GlShaderBank.Rgba2dHandles,
        val oesTexId: Int,
        val sceneNow: String,
        val sceneTexId: Int,
        val posterTexId: Int,
        val cachedBlurTexId: Int,
        val overlayTexId: Int,
        val overlayBmpW: Int,
        val overlayBmpH: Int,
        val hudTexId: Int,
        val qrTexId: Int,
        val pngTuberTexId: Int,
        val pngTuberBmpW: Int,
        val pngTuberBmpH: Int,
        val pngTuberBounceFrac: Float,
        val bannerTexId: Int,
        val hasFirstFrame: Boolean,
        val coolModeActive: Boolean,
        val srcW: Int,
        val srcH: Int,
        val dstW: Int,
        val dstH: Int,
        val isHdr10Surface: Boolean,
        val fullQuadVerts: FloatBuffer,
        val bannerTopVerts: FloatBuffer,
        val bannerBottomVerts: FloatBuffer,
        val loupeQuadVerts: FloatBuffer,
        val loupeTexCoords: FloatBuffer,
        val oesTexCoords: FloatBuffer,
        val bitmapTexCoords: FloatBuffer,
        val stMatrix: FloatArray,
        val mvpMatrix: FloatArray,
        val overlayMvpMatrix: FloatArray,
        val identityMvp: FloatArray,
        val colorLutTexId: Int = 0,
        val colorLutEnabled: Boolean = false
    )

    // === EGL 10-BIT / 8-BIT CONFIG & 10 HZ CACHED BLUR FBO ===

    fun canCreateRecordable10BitEglConfig(): Boolean {
        var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
        val prevDpy = EGL14.eglGetCurrentDisplay()
        return try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (dpy == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return false
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040,
                0x3142, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            val ok = EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, num, 0) &&
                num[0] > 0 &&
                configs[0] != null
            if (!ok) return false
            val redBits = IntArray(1)
            EGL14.eglGetConfigAttrib(dpy, configs[0], EGL14.EGL_RED_SIZE, redBits, 0)
            redBits[0] >= 10
        } catch (_: Exception) {
            false
        } finally {
            if (dpy != EGL14.EGL_NO_DISPLAY && prevDpy == EGL14.EGL_NO_DISPLAY) {
                try { EGL14.eglTerminate(dpy) } catch (_: Exception) {}
            }
        }
    }

    fun chooseEncoderEglConfig(
        eglDisplay: EGLDisplay,
        wantEs30: Boolean,
        want10Bit: Boolean
    ): Triple<EGLConfig, Int, Boolean>? {
        val es3Bit = 0x0040
        val candidates = buildList {
            if (wantEs30 && want10Bit) add(Triple(es3Bit, 3, true))
            if (wantEs30) add(Triple(es3Bit, 3, false))
            add(Triple(EGL14.EGL_OPENGL_ES2_BIT, 2, false))
        }

        for ((renderBit, clientVer, tenBit) in candidates) {
            val rBits = if (tenBit) 10 else 8
            val aBits = if (tenBit) 2 else 8
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, rBits,
                EGL14.EGL_GREEN_SIZE, rBits,
                EGL14.EGL_BLUE_SIZE, rBits,
                EGL14.EGL_ALPHA_SIZE, aBits,
                EGL14.EGL_RENDERABLE_TYPE, renderBit,
                0x3142, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numCfg = IntArray(1)
            if (EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numCfg, 0) &&
                numCfg[0] > 0 &&
                configs[0] != null
            ) {
                val cfg = configs[0]!!
                val actualRed = IntArray(1)
                EGL14.eglGetConfigAttrib(eglDisplay, cfg, EGL14.EGL_RED_SIZE, actualRed, 0)
                return Triple(cfg, clientVer, tenBit && actualRed[0] >= 10)
            }
        }
        return null
    }

    fun createLowResBlurFbo(w: Int = BLUR_FBO_WIDTH, h: Int = BLUR_FBO_HEIGHT): Pair<Int, Int> {
        val fboIds = IntArray(1)
        val texIds = IntArray(1)
        return try {
            GLES20.glGenFramebuffers(1, fboIds, 0)
            GLES20.glGenTextures(1, texIds, 0)
            val fboId = fboIds[0]
            val texId = texIds[0]
            if (fboId == 0 || texId == 0) {
                releaseBlurFbo(fboId, texId)
                return 0 to 0
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texId, 0)
            val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            if (ok) fboId to texId else {
                releaseBlurFbo(fboId, texId)
                0 to 0
            }
        } catch (_: Exception) {
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Exception) {}
            releaseBlurFbo(fboIds[0], texIds[0])
            0 to 0
        }
    }

    fun releaseBlurFbo(fboId: Int, texId: Int) {
        if (fboId != 0) {
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, 0, 0)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            } catch (_: Exception) {
            }
        }
        if (texId != 0) GlShaderBank.deleteTexture2d(texId)
    }

    fun buildSecurityAlertSlateBitmap(
        isVertical: Boolean,
        rawHeadline: String,
        rawSubtitle: String
    ): Bitmap {
        val w = if (isVertical) 720 else 1280
        val h = if (isVertical) 1280 else 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(Color.parseColor("#08040B"), Color.parseColor("#1D0914"), Color.parseColor("#060A14")),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val marginX = w * 0.08f
        val cardH = if (isVertical) h * 0.30f else h * 0.48f
        val cardTop = (h - cardH) * 0.5f
        val cardRect = RectF(marginX, cardTop, w - marginX, cardTop + cardH)

        canvas.drawRoundRect(
            cardRect, 28f, 28f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E6100914"); style = Paint.Style.FILL }
        )
        canvas.drawRoundRect(
            cardRect, 28f, 28f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4.0f
                shader = LinearGradient(
                    cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
                    Color.parseColor("#F59E0B"), Color.parseColor("#FF1744"), Shader.TileMode.CLAMP
                )
            }
        )

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F59E0B")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = if (isVertical) 22f else 24f
            letterSpacing = 0.14f
        }
        canvas.drawText("SOLSHIELD™ ACTIVE SELF-DEFENSE", w * 0.5f, cardRect.top + cardH * 0.26f, badgePaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = if (isVertical) 38f else 52f
        }
        val headline = rawHeadline.trim().ifBlank { "DEVICE INTEGRITY ALERT" }.take(34)
        canvas.drawText(headline, w * 0.5f, cardRect.top + cardH * 0.52f, titlePaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FDE68A")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = if (isVertical) 17f else 21f
        }
        val sub = rawSubtitle.trim().ifBlank { "RUNNING COUNTERMEASURES • AUTO-SAFETY INITIATING • STAND BY" }.take(76)
        canvas.drawText(sub, w * 0.5f, cardRect.top + cardH * 0.72f, subPaint)

        val barMargin = w * 0.14f
        val barTop = cardRect.top + cardH * 0.82f
        val barH = 12f
        canvas.drawRoundRect(
            RectF(barMargin, barTop, w - barMargin, barTop + barH), 6f, 6f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A1B2E") }
        )
        canvas.drawRoundRect(
            RectF(barMargin, barTop, barMargin + (w - 2f * barMargin) * 0.72f, barTop + barH), 6f, 6f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    barMargin, barTop, w - barMargin, barTop,
                    Color.parseColor("#F59E0B"), Color.parseColor("#00E5FF"), Shader.TileMode.CLAMP
                )
            }
        )
        return bmp
    }

    // === COMPOSITE RENDER PASS & CLEAN OFFSCREEN SCREENSHOT FBO ===

    fun renderCompositePass(args: CompositePassArgs) {
        val v = args.visual
        GLES20.glViewport(0, 0, args.dstW, args.dstH)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glClearColor(0.02f, 0.03f, 0.05f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (args.sceneNow != "LIVE") {
            if (args.sceneTexId != 0) {
                drawRgbaQuad(args.rgbaHandles, args.sceneTexId, args.identityMvp, args.fullQuadVerts, args.bitmapTexCoords, false, args.isHdr10Surface)
            }
            return
        }
        if (!args.hasFirstFrame) return

        val dstIsVertical = args.dstH > args.dstW
        val srcIsLandscape = args.srcW > args.srcH
        val framing = v.framingMode
        val zoomPct = v.smartZoomPercent
        val srcAspect = max(1, args.srcW).toFloat() / max(1, args.srcH).toFloat()
        val dstAspect = max(1, args.dstW).toFloat() / max(1, args.dstH).toFloat()

        val activeZoom = if (framing == "SMART") (zoomPct.coerceIn(100, 250) / 100.0f) else 1.0f
        val sharpScaleY = if (dstIsVertical && srcIsLandscape && framing != "FILL") {
            ((dstAspect / srcAspect) * activeZoom).coerceIn(0.10f, 1.50f)
        } else 1.0f
        val shortsTranslateY = computeShortsVerticalOffsetNdc(dstIsVertical, srcIsLandscape, framing, sharpScaleY, v.shortsVerticalAnchor)

        if (dstIsVertical && srcIsLandscape && framing != "FILL") {
            val needBlurBackdrop = v.shortsBackdropMode == "BLUR" || (v.shortsBackdropMode == "POSTER" && args.posterTexId == 0)
            if (v.shortsBackdropMode == "POSTER" && args.posterTexId != 0) {
                drawRgbaQuad(args.rgbaHandles, args.posterTexId, args.identityMvp, args.fullQuadVerts, args.bitmapTexCoords, false, args.isHdr10Surface)
            } else if (needBlurBackdrop && sharpScaleY < 0.998f) {
                val bottomNdc = (shortsTranslateY - sharpScaleY).coerceIn(-1.0f, 1.0f)
                val topNdc = (shortsTranslateY + sharpScaleY).coerceIn(-1.0f, 1.0f)
                val bottomEdgePx = (((bottomNdc + 1.0f) * 0.5f * args.dstH).roundToInt() + 4).coerceIn(0, args.dstH)
                val topStartPx = (((topNdc + 1.0f) * 0.5f * args.dstH).roundToInt() - 4).coerceIn(0, args.dstH)
                val topBarH = (args.dstH - topStartPx).coerceIn(0, args.dstH)

                val useCachedBlurBlit = !args.isHdr10Surface && args.cachedBlurTexId != 0
                if (!useCachedBlurBlit) {
                    computeFramingMatrixAndScaleRatio(args.mvpMatrix, args.srcW, args.srcH, args.dstW, args.dstH, "FILL", 100, v.landscapeFlip, 0.0f)
                }

                fun drawBlurBar(yStart: Int, heightPx: Int) {
                    if (heightPx <= 0) return
                    GLES20.glScissor(0, yStart, args.dstW, heightPx)
                    if (useCachedBlurBlit) {
                        drawRgbaQuad(args.rgbaHandles, args.cachedBlurTexId, args.identityMvp, args.fullQuadVerts, args.oesTexCoords, false, false)
                    } else {
                        drawOesGameplayQuad(
                            v = v,
                            h = args.oesHandles,
                            oesTexId = args.oesTexId,
                            mvp = args.mvpMatrix,
                            texMatrix = args.stMatrix,
                            verts = args.fullQuadVerts,
                            texCoords = args.oesTexCoords,
                            srcW = args.srcW,
                            srcH = args.srcH,
                            dstW = args.dstW,
                            dstH = args.dstH,
                            scaleRatio = 1.0f,
                            isBlurPass = true,
                            coolModeActive = args.coolModeActive,
                            isHdr10 = args.isHdr10Surface,
                            colorLutTexId = args.colorLutTexId,
                            colorLutEnabled = false
                        )
                    }
                }

                GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
                drawBlurBar(0, bottomEdgePx)
                drawBlurBar(topStartPx, topBarH)
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            }
        }

        // 1. Game Frame + SolClarity™ 3.0 (1-Cycle L1 10-Bit 3D LUT)
        val mainScaleRatio = computeFramingMatrixAndScaleRatio(
            args.mvpMatrix, args.srcW, args.srcH, args.dstW, args.dstH, framing, zoomPct, v.landscapeFlip, shortsTranslateY
        )
        drawOesGameplayQuad(
            v = v,
            h = args.oesHandles,
            oesTexId = args.oesTexId,
            mvp = args.mvpMatrix,
            texMatrix = args.stMatrix,
            verts = args.fullQuadVerts,
            texCoords = args.oesTexCoords,
            srcW = args.srcW,
            srcH = args.srcH,
            dstW = args.dstW,
            dstH = args.dstH,
            scaleRatio = mainScaleRatio,
            isBlurPass = false,
            coolModeActive = args.coolModeActive,
            isHdr10 = args.isHdr10Surface,
            colorLutTexId = args.colorLutTexId,
            colorLutEnabled = args.colorLutEnabled
        )

        // Shared 9:16 Top-Area Safe-Stack Calculation (Row 1 Pro Overlays + Row 2 55%/38% Loupes)
        val allowLoupes = dstIsVertical && srcIsLandscape && framing != "FILL"
        val scoreCrop = if (allowLoupes) resolveShortsLoupeSourceCrop(v.shortsScoreLoupe, isMinimap = false) else null
        val minimapSuppressed = isMinimapLoupeSuppressedByShield(v.shortsMinimapLoupe, v.minimapShieldEnabled, v.minimapShieldCorner)
        val minimapCrop = if (allowLoupes && !minimapSuppressed) resolveShortsLoupeSourceCrop(v.shortsMinimapLoupe, isMinimap = true) else null
        val gameTopNdc = if (allowLoupes) (shortsTranslateY + sharpScaleY).coerceIn(-0.60f, 0.92f) else 1.0f
        val shortsTopLayout = if (dstIsVertical) {
            SolHudAndQrRenderer.computeShortsTopLayout(
                dstW = args.dstW,
                dstH = args.dstH,
                gameTopNdc = gameTopNdc,
                hasScoreLoupe = scoreCrop != null,
                hasMinimapLoupe = minimapCrop != null,
                loupesPaused = v.shortsLoupesPaused,
                shortsHeaderLayout = v.shortsHeaderLayout,
                hudEnabled = args.hudTexId != 0,
                qrEnabled = args.qrTexId != 0,
                pngTuberEnabled = args.pngTuberTexId != 0,
                pngTuberAspect = max(1, args.pngTuberBmpW).toFloat() / max(1, args.pngTuberBmpH).toFloat(),
                pngTuberBounceNdc = args.pngTuberBounceFrac * 0.014f
            )
        } else null

        if (shortsTopLayout != null && shortsTopLayout.hasLoupeBand) {
            if (scoreCrop != null) {
                val cropAspect = ((scoreCrop.x1 - scoreCrop.x0) * args.srcW) / max(1f, (scoreCrop.yBot - scoreCrop.yTop) * args.srcH)
                computeShortsLoupeDestNdc(
                    shortsTopLayout.scoreSlotLeftNdc, shortsTopLayout.scoreSlotRightNdc,
                    shortsTopLayout.loupeBottomNdc, shortsTopLayout.loupeTopNdc, cropAspect, dstAspect, alignRight = false
                )?.let { dest ->
                    drawTacticalLoupe(args, scoreCrop, dest)
                }
            }
            if (minimapCrop != null) {
                val cropAspect = ((minimapCrop.x1 - minimapCrop.x0) * args.srcW) / max(1f, (minimapCrop.yBot - minimapCrop.yTop) * args.srcH)
                computeShortsLoupeDestNdc(
                    shortsTopLayout.minimapSlotLeftNdc, shortsTopLayout.minimapSlotRightNdc,
                    shortsTopLayout.loupeBottomNdc, shortsTopLayout.loupeTopNdc, cropAspect, dstAspect, alignRight = true
                )?.let { dest ->
                    drawTacticalLoupe(args, minimapCrop, dest)
                }
            }
        }

        // 2. Privacy Blur (Minimap Shield + Independent Keyboard Blur)
        if (v.minimapShieldEnabled) {
            val (scX, scY, boxW, boxH) = resolvePrivacyBlurRect(args.dstW, args.dstH, v.minimapShieldCorner)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(scX, scY, boxW, boxH)
            drawOesGameplayQuad(
                v = v,
                h = args.oesHandles,
                oesTexId = args.oesTexId,
                mvp = args.mvpMatrix,
                texMatrix = args.stMatrix,
                verts = args.fullQuadVerts,
                texCoords = args.oesTexCoords,
                srcW = args.srcW,
                srcH = args.srcH,
                dstW = args.dstW,
                dstH = args.dstH,
                scaleRatio = 1.0f,
                isBlurPass = true,
                coolModeActive = args.coolModeActive,
                isHdr10 = args.isHdr10Surface,
                colorLutTexId = args.colorLutTexId,
                colorLutEnabled = false
            )
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }
        if (v.keyboardBlurActive && !(v.minimapShieldEnabled && v.minimapShieldCorner == "KEYBOARD")) {
            val kbH = (args.dstH * 0.54f).roundToInt().coerceIn(64, args.dstH)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(0, 0, args.dstW, kbH)
            drawOesGameplayQuad(
                v = v,
                h = args.oesHandles,
                oesTexId = args.oesTexId,
                mvp = args.mvpMatrix,
                texMatrix = args.stMatrix,
                verts = args.fullQuadVerts,
                texCoords = args.oesTexCoords,
                srcW = args.srcW,
                srcH = args.srcH,
                dstW = args.dstW,
                dstH = args.dstH,
                scaleRatio = 1.0f,
                isBlurPass = true,
                coolModeActive = args.coolModeActive,
                isHdr10 = args.isHdr10Surface,
                colorLutTexId = args.colorLutTexId,
                colorLutEnabled = false
            )
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }

        // 3. .PNG Stream Frame / Logo Overlay
        if (args.overlayTexId != 0) {
            val posMode = v.overlayPosition
            if (posMode == "FULL") {
                drawRgbaQuad(args.rgbaHandles, args.overlayTexId, args.identityMvp, args.fullQuadVerts, args.bitmapTexCoords, true, args.isHdr10Surface)
            } else {
                SolHudAndQrRenderer.computeCornerQuadMvp(args.overlayMvpMatrix, args.overlayBmpW, args.overlayBmpH, args.dstW, args.dstH, posMode, 0.18f, 0.22f)
                drawRgbaQuad(args.rgbaHandles, args.overlayTexId, args.overlayMvpMatrix, args.fullQuadVerts, args.bitmapTexCoords, true, args.isHdr10Surface)
            }
        }

        // 4. Pro Broadcast Overlays (SolHUD™, Corner QR, PNGTuber)
        val activeShortsHeader = if (dstIsVertical && v.shortsHeaderLayout) shortsTopLayout else null
        if (args.hudTexId != 0) {
            val hdrHudRect = activeShortsHeader?.hudRect
            if (hdrHudRect != null) {
                SolHudAndQrRenderer.computeRectQuadMvp(args.overlayMvpMatrix, hdrHudRect)
            } else {
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    args.overlayMvpMatrix, SolHudAndQrRenderer.HUD_WIDTH_PX, SolHudAndQrRenderer.HUD_HEIGHT_PX,
                    args.dstW, args.dstH, v.hudTelemetryCorner, if (dstIsVertical) 0.042f else 0.062f, if (dstIsVertical) 0.52f else 0.30f
                )
            }
            drawRgbaQuad(args.rgbaHandles, args.hudTexId, args.overlayMvpMatrix, args.fullQuadVerts, args.bitmapTexCoords, true, args.isHdr10Surface)
        }

        if (args.qrTexId != 0) {
            val hdrQrRect = activeShortsHeader?.qrRect
            if (hdrQrRect != null) {
                SolHudAndQrRenderer.computeRectQuadMvp(args.overlayMvpMatrix, hdrQrRect)
            } else {
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    args.overlayMvpMatrix, SolHudAndQrRenderer.QR_SIZE_PX, SolHudAndQrRenderer.QR_SIZE_PX,
                    args.dstW, args.dstH, v.qrOverlayCorner, if (dstIsVertical) 0.13f else 0.18f, if (dstIsVertical) 0.24f else 0.14f
                )
            }
            drawRgbaQuad(args.rgbaHandles, args.qrTexId, args.overlayMvpMatrix, args.fullQuadVerts, args.bitmapTexCoords, true, args.isHdr10Surface)
        }

        if (args.pngTuberTexId != 0) {
            val hdrAvatarRect = activeShortsHeader?.pngTuberRect
            if (hdrAvatarRect != null) {
                SolHudAndQrRenderer.computeRectQuadMvp(args.overlayMvpMatrix, hdrAvatarRect)
            } else {
                val sizeFrac = (v.pngTuberSizePercent.coerceIn(12, 30) / 100.0f) * (if (dstIsVertical) 0.78f else 1.0f)
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    args.overlayMvpMatrix, args.pngTuberBmpW, args.pngTuberBmpH, args.dstW, args.dstH,
                    v.pngTuberCorner, sizeFrac, if (dstIsVertical) 0.34f else 0.24f, extraOffsetY = args.pngTuberBounceFrac * 0.032f
                )
            }
            drawRgbaQuad(args.rgbaHandles, args.pngTuberTexId, args.overlayMvpMatrix, args.fullQuadVerts, args.bitmapTexCoords, true, args.isHdr10Surface)
        }

        // 5. Live Text Banner (topmost layer)
        if (args.bannerTexId != 0) {
            val bannerVerts = if (v.bannerPosition == "BOTTOM") args.bannerBottomVerts else args.bannerTopVerts
            drawRgbaQuad(args.rgbaHandles, args.bannerTexId, args.identityMvp, bannerVerts, args.bitmapTexCoords, true, args.isHdr10Surface)
        }
    }

    fun captureCleanFboScreenshot(
        appContext: Context,
        screenshotInFlight: AtomicBoolean,
        glClientVer: Int,
        primaryW: Int,
        primaryH: Int,
        baseArgs: CompositePassArgs,
        onComplete: (Result<String>) -> Unit
    ) {
        val (shotW, shotH) = computeScreenshotDimensions(primaryW, primaryH)
        val fboIds = IntArray(1)
        val texIds = IntArray(1)
        var rgbaBytes: ByteArray? = null
        var captureError: Throwable? = null

        try {
            GLES20.glGenFramebuffers(1, fboIds, 0)
            GLES20.glGenTextures(1, texIds, 0)
            val fboId = fboIds[0]
            val texId = texIds[0]
            if (fboId == 0 || texId == 0) throw IllegalStateException("Could not allocate screenshot FBO.")

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, shotW, shotH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texId, 0)
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Screenshot FBO incomplete (status=0x${Integer.toHexString(status)})")
            }

            renderCompositePass(
                baseArgs.copy(dstW = shotW, dstH = shotH, coolModeActive = false, isHdr10Surface = false)
            )

            val readBuf = ByteBuffer.allocateDirect(shotW * shotH * 4).order(ByteOrder.nativeOrder())
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4)
            GLES20.glReadPixels(0, 0, shotW, shotH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuf)
            readBuf.rewind()
            rgbaBytes = ByteArray(shotW * shotH * 4).also { readBuf.get(it) }

            if (glClientVer >= 3) {
                try {
                    GLES30.glInvalidateFramebuffer(GLES20.GL_FRAMEBUFFER, 1, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0), 0)
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            captureError = t
        } finally {
            if (fboIds[0] != 0) {
                try {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, 0, 0)
                } catch (_: Exception) {}
            }
            try { GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0) } catch (_: Exception) {}
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Exception) {}
            try { GLES20.glViewport(0, 0, primaryW, primaryH) } catch (_: Exception) {}
            if (texIds[0] != 0) try { GLES20.glDeleteTextures(1, texIds, 0) } catch (_: Exception) {}
            if (fboIds[0] != 0) try { GLES20.glDeleteFramebuffers(1, fboIds, 0) } catch (_: Exception) {}
            try { GLES20.glFlush() } catch (_: Exception) {}
        }

        val capturedBytes = rgbaBytes
        if (capturedBytes == null || captureError != null) {
            screenshotInFlight.set(false)
            val err = captureError ?: IllegalStateException("Screenshot capture failed.")
            DiagnosticsLogger.log("SHOT_ERR", "Clean screenshot failed: ${err.message}")
            try { onComplete(Result.failure(err)) } catch (_: Exception) {}
            return
        }

        Thread({
            val res = try {
                SolHudAndQrRenderer.saveRgbaScreenshotToMediaStore(appContext, capturedBytes, shotW, shotH)
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                screenshotInFlight.set(false)
            }
            res.onSuccess { fileName ->
                DiagnosticsLogger.log("SCREENSHOT", "Saved clean YouTube thumbnail to Pictures/SolStream/$fileName (${shotW}x${shotH}).")
            }.onFailure { err ->
                DiagnosticsLogger.log("SHOT_ERR", "Could not save clean screenshot: ${err.message}")
            }
            try { onComplete(res) } catch (_: Exception) {}
        }, "SolScreenshotSave").start()
    }

    private fun drawTacticalLoupe(
        args: CompositePassArgs,
        crop: SolVideoPipeline.CropUvRect,
        dest: SolVideoPipeline.NdcRect
    ) {
        val borderPx = 2
        val pxLeft = (((dest.left + 1.0f) * 0.5f * args.dstW).roundToInt() - borderPx).coerceIn(0, args.dstW - 1)
        val pxRight = (((dest.right + 1.0f) * 0.5f * args.dstW).roundToInt() + borderPx).coerceIn(pxLeft + 1, args.dstW)
        val pxBottom = (((dest.bottom + 1.0f) * 0.5f * args.dstH).roundToInt() - borderPx).coerceIn(0, args.dstH - 1)
        val pxTop = (((dest.top + 1.0f) * 0.5f * args.dstH).roundToInt() + borderPx).coerceIn(pxBottom + 1, args.dstH)

        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(pxLeft, pxBottom, pxRight - pxLeft, pxTop - pxBottom)
        if (args.isHdr10Surface) {
            GLES20.glClearColor(HDR10_LOUPE_BORDER_RGB[0], HDR10_LOUPE_BORDER_RGB[1], HDR10_LOUPE_BORDER_RGB[2], 1.0f)
        } else {
            GLES20.glClearColor(0.0f, 0.72f, 0.90f, 1.0f)
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

        args.loupeQuadVerts.clear()
        args.loupeQuadVerts.put(dest.left).put(dest.bottom).put(dest.right).put(dest.bottom)
            .put(dest.left).put(dest.top).put(dest.right).put(dest.top).position(0)

        args.loupeTexCoords.clear()
        if (args.visual.landscapeFlip == 180) {
            args.loupeTexCoords.put(1.0f - crop.x0).put(crop.yBot).put(1.0f - crop.x1).put(crop.yBot)
                .put(1.0f - crop.x0).put(crop.yTop).put(1.0f - crop.x1).put(crop.yTop).position(0)
        } else {
            args.loupeTexCoords.put(crop.x0).put(1.0f - crop.yBot).put(crop.x1).put(1.0f - crop.yBot)
                .put(crop.x0).put(1.0f - crop.yTop).put(crop.x1).put(1.0f - crop.yTop).position(0)
        }

        val srcCropW = max(1f, (crop.x1 - crop.x0) * args.srcW.toFloat())
        val srcCropH = max(1f, (crop.yBot - crop.yTop) * args.srcH.toFloat())
        val dstQuadW = max(1f, (dest.right - dest.left) * 0.5f * args.dstW.toFloat())
        val dstQuadH = max(1f, (dest.top - dest.bottom) * 0.5f * args.dstH.toFloat())
        val loupeScaleRatio = min(dstQuadW / srcCropW, dstQuadH / srcCropH)

        // 1-Tap Bilinear + 1-Cycle L1 3D LUT on Tactical Loupes (-85.7% Loupe external YUV bandwidth)
        drawOesGameplayQuad(
            v = args.visual,
            h = args.oesHandles,
            oesTexId = args.oesTexId,
            mvp = args.identityMvp,
            texMatrix = args.stMatrix,
            verts = args.loupeQuadVerts,
            texCoords = args.loupeTexCoords,
            srcW = args.srcW,
            srcH = args.srcH,
            dstW = args.dstW,
            dstH = args.dstH,
            scaleRatio = loupeScaleRatio,
            isBlurPass = false,
            coolModeActive = args.coolModeActive,
            isHdr10 = args.isHdr10Surface,
            forceBilinear = true,
            colorLutTexId = args.colorLutTexId,
            colorLutEnabled = args.colorLutEnabled
        )
    }

    fun drawOesGameplayQuad(
        v: VisualDrawState,
        h: GlShaderBank.OesHandles,
        oesTexId: Int,
        mvp: FloatArray,
        texMatrix: FloatArray,
        verts: FloatBuffer,
        texCoords: FloatBuffer,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        scaleRatio: Float,
        isBlurPass: Boolean,
        coolModeActive: Boolean,
        isHdr10: Boolean,
        forceBilinear: Boolean = false,
        colorLutTexId: Int = 0,
        colorLutEnabled: Boolean = false
    ) {
        GLES20.glUseProgram(h.programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(h.uTexSamplerLoc, 0)

        // Always keep sColorLut pinned to Unit 1 (prevents ES 3.0 mixed-sampler Unit-0 collision)
        val useLut = !isBlurPass && colorLutEnabled && colorLutTexId != 0 && h.uLutSamplerLoc >= 0
        if (h.uLutSamplerLoc >= 0) {
            GLES20.glUniform1i(h.uLutSamplerLoc, 1)
            if (useLut) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                val lutTarget = if (h.isEs30Program) GLES30.GL_TEXTURE_3D else GLES20.GL_TEXTURE_2D
                GLES20.glBindTexture(lutTarget, colorLutTexId)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            }
        }
        if (h.uLutEnabledLoc >= 0) {
            GLES20.glUniform1f(h.uLutEnabledLoc, if (useLut) 1.0f else 0.0f)
        }

        val safeSrcW = max(1, srcW).toFloat()
        val safeSrcH = max(1, srcH).toFloat()
        GLES20.glUniformMatrix4fv(h.uMvpLoc, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(h.uTexMatLoc, 1, false, texMatrix, 0)
        GLES20.glUniform2f(h.uTexelStepLoc, 1.0f / safeSrcW, 1.0f / safeSrcH)
        GLES20.glUniform2f(h.uTexSizeLoc, safeSrcW, safeSrcH)
        GLES20.glUniform1f(h.uScaleRatioLoc, scaleRatio.coerceIn(0.35f, 1.0f))

        val spatialMode = GlShaderBank.resolveSpatialMode(v.upscalerMode, scaleRatio, forceBilinear, isBlurPass, coolModeActive)
        val sharpVal = if (!forceBilinear && !isBlurPass && !coolModeActive && v.gpuSharpen) 0.72f else 0.0f
        val fastPassthrough = !isBlurPass && !isHdr10 && spatialMode < 0.5f && !useLut && sharpVal < 0.01f

        GLES20.glUniform1f(h.uFastPassthroughLoc, if (fastPassthrough) 1.0f else 0.0f)
        GLES20.glUniform1f(h.uSpatialModeLoc, spatialMode)
        GLES20.glUniform1f(h.uBlurModeLoc, if (isBlurPass) 1.0f else 0.0f)
        GLES20.glUniform1f(h.uSharpenLoc, sharpVal)
        GLES20.glUniform1f(h.uIsHdr10Loc, if (isHdr10) 1.0f else 0.0f)
        if (h.uPulseGainLoc >= 0) {
            val pulseGain = if (isBlurPass) 1.0f else GlShaderBank.computeSolPulseGain(dstW, dstH, v.liveAvgQp)
            GLES20.glUniform1f(h.uPulseGainLoc, pulseGain)
        }

        verts.position(0)
        GLES20.glEnableVertexAttribArray(h.aPosLoc)
        GLES20.glVertexAttribPointer(h.aPosLoc, 2, GLES20.GL_FLOAT, false, 0, verts)
        texCoords.position(0)
        GLES20.glEnableVertexAttribArray(h.aTexLoc)
        GLES20.glVertexAttribPointer(h.aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(h.aPosLoc)
        GLES20.glDisableVertexAttribArray(h.aTexLoc)
    }

    fun drawRgbaQuad(
        h: GlShaderBank.Rgba2dHandles,
        texId: Int,
        mvp: FloatArray,
        verts: FloatBuffer,
        texCoords: FloatBuffer,
        enableBlend: Boolean,
        isHdr10: Boolean
    ) {
        if (enableBlend) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        } else {
            GLES20.glDisable(GLES20.GL_BLEND)
        }

        GLES20.glUseProgram(h.programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(h.uSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(h.uMvpLoc, 1, false, mvp, 0)
        if (h.uIsHdr10Loc >= 0) GLES20.glUniform1f(h.uIsHdr10Loc, if (isHdr10) 1.0f else 0.0f)

        verts.position(0)
        GLES20.glEnableVertexAttribArray(h.aPosLoc)
        GLES20.glVertexAttribPointer(h.aPosLoc, 2, GLES20.GL_FLOAT, false, 0, verts)
        texCoords.position(0)
        GLES20.glEnableVertexAttribArray(h.aTexLoc)
        GLES20.glVertexAttribPointer(h.aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(h.aPosLoc)
        GLES20.glDisableVertexAttribArray(h.aTexLoc)
        if (enableBlend) GLES20.glDisable(GLES20.GL_BLEND)
    }

    fun computeFramingMatrixAndScaleRatio(
        mvp: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        mode: String,
        smartZoomPct: Int,
        flipDeg: Int,
        translateNdcY: Float = 0.0f
    ): Float {
        val (scaleX, scaleY) = computeFramingNdcScale(srcW, srcH, dstW, dstH, mode, smartZoomPct)
        Matrix.setIdentityM(mvp, 0)
        if (translateNdcY != 0.0f) Matrix.translateM(mvp, 0, 0f, translateNdcY, 0f)
        if (flipDeg == 180) Matrix.rotateM(mvp, 0, 180f, 0f, 0f, 1f)
        Matrix.scaleM(mvp, 0, scaleX, scaleY, 1.0f)
        val ratioX = (scaleX * max(1, dstW).toFloat()) / max(1, srcW).toFloat()
        val ratioY = (scaleY * max(1, dstH).toFloat()) / max(1, srcH).toFloat()
        return min(ratioX, ratioY)
    }

    // === PURE FRAMING, SOLSHORTS™ LOUPE, CAPTURE COOLER & PRIVACY BLUR GEOMETRY ===

    fun computeFramingNdcScale(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        mode: String,
        smartZoomPct: Int
    ): Pair<Float, Float> {
        val srcAspect = max(1, srcW).toFloat() / max(1, srcH).toFloat()
        val dstAspect = max(1, dstW).toFloat() / max(1, dstH).toFloat()
        val sameOrientation = (srcW >= srcH) == (dstW >= dstH)
        val norm = mode.trim().uppercase(Locale.US)

        var scaleX = 1.0f
        var scaleY = 1.0f
        when {
            norm == "STRETCH" && sameOrientation -> { scaleX = 1.0f; scaleY = 1.0f }
            norm == "FILL" -> {
                if (srcAspect > dstAspect) scaleX = srcAspect / dstAspect else scaleY = dstAspect / srcAspect
            }
            else -> {
                if (srcAspect > dstAspect) scaleY = dstAspect / srcAspect else scaleX = srcAspect / dstAspect
                if (norm == "SMART") {
                    val zoom = (smartZoomPct.coerceIn(100, 250)) / 100.0f
                    scaleX *= zoom
                    scaleY *= zoom
                }
            }
        }
        return scaleX to scaleY
    }

    fun computeFramingPixelScaleRatio(srcW: Int, srcH: Int, dstW: Int, dstH: Int, mode: String, smartZoomPct: Int): Float {
        val (scaleX, scaleY) = computeFramingNdcScale(srcW, srcH, dstW, dstH, mode, smartZoomPct)
        return min((scaleX * max(1, dstW).toFloat()) / max(1, srcW).toFloat(), (scaleY * max(1, dstH).toFloat()) / max(1, srcH).toFloat())
    }

    fun buildHudDirtySignature(fps: Int, tempC: Float, mbps: Float, isCoolMode: Boolean): String {
        val tempTenth = if (tempC > 0f) (tempC * 10f).roundToInt() else -1
        val mbpsTenth = (mbps.coerceAtLeast(0f) * 10f).roundToInt()
        return "$fps:$tempTenth:$mbpsTenth:$isCoolMode"
    }

    fun scaleCaptureForShortsCooler(
        rawW: Int,
        rawH: Int,
        framingMode: String,
        smartZoomPercent: Int,
        coolerEnabled: Boolean,
        outShortSidePx: Int = 1080,
        hasActiveLoupes: Boolean = false
    ): Pair<Int, Int> {
        val safeW = max(2, rawW).let { if (it % 2 == 0) it else it - 1 }
        val safeH = max(2, rawH).let { if (it % 2 == 0) it else it - 1 }
        if (!coolerEnabled || outShortSidePx > 1080) return safeW to safeH

        val normMode = framingMode.trim().uppercase(Locale.US)
        val maxLongCap = when {
            normMode == "FILL" || (normMode == "SMART" && smartZoomPercent >= 175) -> 1920
            (normMode == "SMART" && smartZoomPercent >= 135) || hasActiveLoupes -> 1760
            else -> 1600
        }
        val longSide = max(safeW, safeH)
        if (longSide <= maxLongCap) return safeW to safeH

        val scale = maxLongCap.toFloat() / longSide.toFloat()
        val w = max(2, (safeW * scale).roundToInt()).let { if (it % 2 == 0) it else it - 1 }
        val h = max(2, (safeH * scale).roundToInt()).let { if (it % 2 == 0) it else it - 1 }
        return w to h
    }

    fun computeShortsVerticalOffsetNdc(
        isVerticalDst: Boolean,
        isLandscapeSrc: Boolean,
        framingMode: String,
        sharpScaleY: Float,
        anchorMode: String
    ): Float {
        if (!isVerticalDst || !isLandscapeSrc) return 0.0f
        if (framingMode.equals("FILL", ignoreCase = true)) return 0.0f
        if (!anchorMode.equals("ABOVE_CHAT", ignoreCase = true)) return 0.0f
        val maxSafeShift = max(0.0f, 1.0f - sharpScaleY - 0.16f)
        return min(0.20f, maxSafeShift)
    }

    fun resolveShortsLoupeSourceCrop(loupeMode: String, isMinimap: Boolean): SolVideoPipeline.CropUvRect? {
        val m = loupeMode.trim().uppercase(Locale.US)
        if (m == "OFF") return null
        return if (isMinimap) {
            when (m) {
                "TOP_RIGHT" -> SolVideoPipeline.CropUvRect(0.835f, 0.015f, 1.00f, 0.265f)
                "TOP_LEFT" -> SolVideoPipeline.CropUvRect(0.00f, 0.015f, 0.165f, 0.265f)
                else -> null
            }
        } else {
            when (m) {
                "TOP_LEFT_FEED" -> SolVideoPipeline.CropUvRect(0.00f, 0.00f, 0.28f, 0.27f)
                "TOP_LEFT" -> SolVideoPipeline.CropUvRect(0.00f, 0.00f, 0.24f, 0.20f)
                "TOP_CENTER" -> SolVideoPipeline.CropUvRect(0.34f, 0.00f, 0.66f, 0.16f)
                else -> null
            }
        }
    }

    fun isMinimapLoupeSuppressedByShield(minimapLoupe: String, shieldEnabled: Boolean, shieldCorner: String): Boolean {
        if (!shieldEnabled) return false
        val loupe = minimapLoupe.trim().uppercase(Locale.US)
        val corner = shieldCorner.trim().uppercase(Locale.US)
        return when (loupe) {
            "TOP_RIGHT" -> corner.startsWith("TOP_RIGHT")
            "TOP_LEFT" -> corner == "TOP_LEFT"
            else -> false
        }
    }

    fun computeShortsLoupeDestNdc(
        slotLeftNdc: Float,
        slotRightNdc: Float,
        slotBottomNdc: Float,
        slotTopNdc: Float,
        cropAspect: Float,
        dstAspect: Float,
        alignRight: Boolean
    ): SolVideoPipeline.NdcRect? {
        val availW = slotRightNdc - slotLeftNdc
        val availH = slotTopNdc - slotBottomNdc
        if (availW <= 0.05f || availH <= 0.05f || cropAspect <= 0.05f || dstAspect <= 0.05f) return null

        val targetNdcRatio = cropAspect / dstAspect
        var w = availH * targetNdcRatio
        var h = availH
        if (w > availW) {
            w = availW
            h = availW / targetNdcRatio
        }
        if (w <= 0.02f || h <= 0.02f) return null

        val left = if (alignRight) (slotRightNdc - w) else slotLeftNdc
        return SolVideoPipeline.NdcRect(
            left = left.coerceIn(-0.98f, 0.98f),
            bottom = slotBottomNdc.coerceIn(-0.98f, 0.98f),
            right = (left + w).coerceIn(-0.98f, 0.98f),
            top = (slotBottomNdc + h).coerceIn(-0.98f, 0.98f)
        )
    }

    fun shouldAcceptCaptureResize(
        isVerticalPrimary: Boolean,
        reqW: Int,
        reqH: Int,
        isVisible: Boolean,
        currentCapW: Int,
        currentCapH: Int
    ): Boolean {
        if (reqW < 128 || reqH < 128) return false
        if (!isVisible) return false
        if (reqW == currentCapW && reqH == currentCapH) return false
        if (!isVerticalPrimary && reqW < reqH) return false
        return true
    }

    fun computeScreenshotDimensions(primaryW: Int, primaryH: Int): Pair<Int, Int> {
        val safeW = max(2, primaryW)
        val safeH = max(2, primaryH)
        val longSide = max(safeW, safeH)
        val scale = if (longSide > 1920) 1920f / longSide.toFloat() else 1.0f
        val w = max(2, (safeW * scale).roundToInt()).let { if (it % 2 == 0) it else it - 1 }
        val h = max(2, (safeH * scale).roundToInt()).let { if (it % 2 == 0) it else it - 1 }
        return w to h
    }

    fun resolvePrivacyBlurRect(dstW: Int, dstH: Int, zone: String): SolVideoPipeline.ScissorRect {
        return when (zone.uppercase(Locale.US)) {
            "KEYBOARD" -> SolVideoPipeline.ScissorRect(0, 0, dstW, (dstH * 0.54f).roundToInt().coerceIn(64, dstH))
            "CENTER_BOX" -> {
                val w = (dstW * 0.44f).roundToInt().coerceAtLeast(64)
                val h = (dstH * 0.36f).roundToInt().coerceAtLeast(64)
                SolVideoPipeline.ScissorRect((dstW - w) / 2, (dstH - h) / 2, w, h)
            }
            "TOP_RIGHT_SMALL" -> {
                val w = (dstW * 0.14f).roundToInt().coerceAtLeast(32)
                val h = (dstH * 0.12f).roundToInt().coerceAtLeast(32)
                SolVideoPipeline.ScissorRect(dstW - w, dstH - h, w, h)
            }
            "TOP_RIGHT_LARGE" -> {
                val w = (dstW * 0.28f).roundToInt().coerceAtLeast(48)
                val h = (dstH * 0.36f).roundToInt().coerceAtLeast(48)
                SolVideoPipeline.ScissorRect(dstW - w, dstH - h, w, h)
            }
            "TOP_LEFT" -> {
                val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                SolVideoPipeline.ScissorRect(0, dstH - h, w, h)
            }
            "BOTTOM_LEFT" -> {
                val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                SolVideoPipeline.ScissorRect(0, 0, w, h)
            }
            "BOTTOM_RIGHT" -> {
                val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                SolVideoPipeline.ScissorRect(dstW - w, 0, w, h)
            }
            else -> {
                val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                SolVideoPipeline.ScissorRect(dstW - w, dstH - h, w, h)
            }
        }
    }
}

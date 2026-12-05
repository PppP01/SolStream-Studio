/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Self-contained OpenGL ES 3.0 (Fast-FP16) & ES 2.0 shader bank + 256x16 2D-strip 3D LUT generator.
 *
 * Single-pass ordered visual pipeline (0% CPU, ES 2.0 + ES 3.0 compatible across 360p–4K):
 * 1. Precomputed uTexSize spatial upscaler (BILINEAR / 5-tap TMU BICUBIC / 5-tap TMU LANCZOS)
 *    or single-pass 5-tap rotated Kawase blur (-44.4% GPU blur reads on Shorts/Privacy shields)
 * 2. True AMD FidelityFX RCAS (halo-free negative-lobe contrast-adaptive sharpen) + Adaptive Shadow Boost
 * 3. Cinema Grade: OFF | AGX (SDR-normalized Troy Sobotka AgX) | BLOCKBUSTER (Gold & Teal 16 KiB LUT) | ESPORTS (Clarity 16 KiB LUT)
 * 4. Highlight-Safe Perceptual AMOLED Vivid Pop
 * 5. 5-Step BT.709 Luminance-Balanced Kelvin White Balance (ICY | COOL | NEUTRAL | GOLDEN | WARM)
 */
internal object GlShaderBank {

    const val LUT_SLICE_DIM = 16
    const val LUT_WIDTH = 256   // 16 slices * 16 red steps
    const val LUT_HEIGHT = 16   // 16 green steps
    const val LUT_BYTE_SIZE = LUT_WIDTH * LUT_HEIGHT * 4 // 16,384 bytes (16 KiB)

    // BT.709 luminance-balanced RGB weights (0.2126*R + 0.7152*G + 0.0722*B == 1.000)
    private val KELVIN_ICY = floatArrayOf(0.9389f, 1.0069f, 1.1115f)     // 7500K
    private val KELVIN_COOL = floatArrayOf(0.9691f, 1.0034f, 1.0578f)    // 6800K
    private val KELVIN_NEUTRAL = floatArrayOf(1.0000f, 1.0000f, 1.0000f) // 6500K
    private val KELVIN_GOLDEN = floatArrayOf(1.0362f, 0.9956f, 0.9371f)  // 5600K
    private val KELVIN_WARM = floatArrayOf(1.0717f, 0.9909f, 0.8786f)    // 4800K

    data class OesHandles(
        val programId: Int,
        val aPosLoc: Int,
        val aTexLoc: Int,
        val uMvpLoc: Int,
        val uTexMatLoc: Int,
        val uTexSamplerLoc: Int,
        val uLutSamplerLoc: Int,
        val uTexelStepLoc: Int,
        val uTexSizeLoc: Int,
        val uFastPassthroughLoc: Int,
        val uUpscalerLoc: Int,
        val uBlurModeLoc: Int,
        val uShadowBoostLoc: Int,
        val uGradeModeLoc: Int,
        val uVividLoc: Int,
        val uKelvinTintLoc: Int,
        val uSharpenLoc: Int
    )

    data class Rgba2dHandles(
        val programId: Int,
        val aPosLoc: Int,
        val aTexLoc: Int,
        val uMvpLoc: Int,
        val uSamplerLoc: Int
    )

    fun resolveKelvinTintRgb(tempMode: String): FloatArray {
        return when (tempMode.trim().uppercase(Locale.US)) {
            "ICY" -> KELVIN_ICY
            "COOL" -> KELVIN_COOL
            "GOLDEN" -> KELVIN_GOLDEN
            "WARM" -> KELVIN_WARM
            else -> KELVIN_NEUTRAL
        }
    }

    fun resolveCinemaGradeUniform(gradeMode: String): Float {
        return when (gradeMode.trim().uppercase(Locale.US)) {
            "AGX" -> 1.0f
            "BLOCKBUSTER", "ESPORTS" -> 2.0f
            else -> 0.0f
        }
    }

    fun isLutCinemaGrade(gradeMode: String): Boolean {
        val norm = gradeMode.trim().uppercase(Locale.US)
        return norm == "BLOCKBUSTER" || norm == "ESPORTS"
    }

    /**
     * Pure-Kotlin CPU mirror of the shader's SDR-normalized Troy Sobotka AgX cinema transform.
     * Used both to bake the Blockbuster 256x16 LUT and for deterministic JVM unit tests.
     */
    fun applyAgxSdrCinemaCpu(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val r0 = rIn.coerceIn(0.0f, 1.0f)
        val g0 = gIn.coerceIn(0.0f, 1.0f)
        val b0 = bIn.coerceIn(0.0f, 1.0f)

        val srgbLuma = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
        val hlBoost = 1.0f + 1.8f * srgbLuma * srgbLuma * srgbLuma

        val lr = max(r0, 0.0002f).toDouble().pow(2.2).toFloat() * hlBoost
        val lg = max(g0, 0.0002f).toDouble().pow(2.2).toFloat() * hlBoost
        val lb = max(b0, 0.0002f).toDouble().pow(2.2).toFloat() * hlBoost

        // Official AgX Inset Matrix (row-major product: each output row sums to ~1.000)
        val inR = 0.84247906f * lr + 0.07843360f * lg + 0.07922375f * lb
        val inG = 0.04232824f * lr + 0.87846864f * lg + 0.07916613f * lb
        val inB = 0.04237565f * lr + 0.07843360f * lg + 0.87914297f * lb

        val invLn2 = 1.44269504f
        val xR = ((ln(max(inR, 0.0002f)) * invLn2).coerceIn(-12.47393f, 4.026069f) + 12.47393f) / 16.5f
        val xG = ((ln(max(inG, 0.0002f)) * invLn2).coerceIn(-12.47393f, 4.026069f) + 12.47393f) / 16.5f
        val xB = ((ln(max(inB, 0.0002f)) * invLn2).coerceIn(-12.47393f, 4.026069f) + 12.47393f) / 16.5f

        val sR = agxSigmoidPoly(xR)
        val sG = agxSigmoidPoly(xG)
        val sB = agxSigmoidPoly(xB)

        // Official AgX Outset Matrix (inverse of Inset)
        val outR = (1.19687900f * sR - 0.09802088f * sG - 0.09902974f * sB).coerceIn(0.0f, 1.0f)
        val outG = (-0.05289685f * sR + 1.15190313f * sG - 0.09896118f * sB).coerceIn(0.0f, 1.0f)
        val outB = (-0.05297164f * sR - 0.09804345f * sG + 1.15107367f * sB).coerceIn(0.0f, 1.0f)

        // SDR white-point normalization (1.0 -> 1.000) + cinema punchy gamma + shadow toe guard
        val nR = max((outR / 0.897f).coerceIn(0.0f, 1.0f), 0.0002f).toDouble().pow(1.28).toFloat()
        val nG = max((outG / 0.897f).coerceIn(0.0f, 1.0f), 0.0002f).toDouble().pow(1.28).toFloat()
        val nB = max((outB / 0.897f).coerceIn(0.0f, 1.0f), 0.0002f).toDouble().pow(1.28).toFloat()

        // Preserve pure zero black and guard deep shadow visibility (prevents dark-corner crush)
        val safeR = if (r0 <= 0.0003f) 0.0f else max(nR, r0 * 0.86f).coerceIn(0.0f, 1.0f)
        val safeG = if (g0 <= 0.0003f) 0.0f else max(nG, g0 * 0.86f).coerceIn(0.0f, 1.0f)
        val safeB = if (b0 <= 0.0003f) 0.0f else max(nB, b0 * 0.86f).coerceIn(0.0f, 1.0f)

        return floatArrayOf(
            (r0 + (safeR - r0) * 0.78f).coerceIn(0.0f, 1.0f),
            (g0 + (safeG - g0) * 0.78f).coerceIn(0.0f, 1.0f),
            (b0 + (safeB - b0) * 0.78f).coerceIn(0.0f, 1.0f)
        )
    }

    private fun agxSigmoidPoly(x: Float): Float {
        val x2 = x * x
        val x4 = x2 * x2
        val x6 = x4 * x2
        return (-17.86f * x6 * x + 78.01f * x6 - 126.7f * x4 * x + 92.06f * x4 - 28.72f * x2 * x + 4.361f * x2 - 0.1718f * x + 0.002857f)
            .coerceIn(0.0f, 1.0f)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (abs(edge1 - edge0) < 1e-6f) return if (x >= edge1) 1.0f else 0.0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }

    /**
     * Generates a 256x16 RGBA8 2D-strip 3D LUT (16x16x16 cube = 16 KiB) in pure Kotlin.
     * Layout: row y = green [0..15], col x = blueSlice * 16 + red [0..255].
     * Pure black (0,0,0) and pure white (1,1,1) are strictly preserved for HUD & UI legibility.
     */
    fun buildCinemaLutRgbaBytes(gradeMode: String): ByteArray {
        val norm = gradeMode.trim().uppercase(Locale.US)
        val out = ByteArray(LUT_BYTE_SIZE)

        for (gIdx in 0 until LUT_SLICE_DIM) {
            val gIn = gIdx / 15.0f
            for (bIdx in 0 until LUT_SLICE_DIM) {
                val bIn = bIdx / 15.0f
                for (rIdx in 0 until LUT_SLICE_DIM) {
                    val rIn = rIdx / 15.0f
                    val rgb = when (norm) {
                        "BLOCKBUSTER" -> evaluateBlockbusterLutSample(rIn, gIn, bIn)
                        "ESPORTS" -> evaluateEsportsClarityLutSample(rIn, gIn, bIn)
                        else -> floatArrayOf(rIn, gIn, bIn)
                    }
                    val x = bIdx * LUT_SLICE_DIM + rIdx
                    val offset = (gIdx * LUT_WIDTH + x) * 4
                    out[offset] = (rgb[0].coerceIn(0.0f, 1.0f) * 255.0f).roundToInt().toByte()
                    out[offset + 1] = (rgb[1].coerceIn(0.0f, 1.0f) * 255.0f).roundToInt().toByte()
                    out[offset + 2] = (rgb[2].coerceIn(0.0f, 1.0f) * 255.0f).roundToInt().toByte()
                    out[offset + 3] = 0xFF.toByte()
                }
            }
        }
        return out
    }

    /**
     * Blockbuster (RRR / ARRI 2383 inspired): AgX creamy highlight roll-off + deep cool teal
     * shadows + warm golden-amber highlights/flames, fading smoothly at black and pure white.
     */
    private fun evaluateBlockbusterLutSample(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val agx = applyAgxSdrCinemaCpu(rIn, gIn, bIn)
        var r = agx[0]
        var g = agx[1]
        var b = agx[2]

        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b

        // Cool teal-slate shadow separation (fades out at deep black so pure black stays neutral)
        val shadowWeight = smoothstep(0.04f, 0.14f, luma) * smoothstep(0.56f, 0.12f, luma)
        r -= 0.024f * shadowWeight
        g += 0.005f * shadowWeight
        b += 0.030f * shadowWeight

        // Warm golden-amber highlights & skin/fire glow (fades out near pure white for crisp HUD)
        val hiWeight = smoothstep(0.32f, 0.78f, luma) * smoothstep(0.995f, 0.88f, luma)
        r += 0.038f * hiWeight
        g += 0.012f * hiWeight
        b -= 0.034f * hiWeight

        // Gentle cinema contrast & subtle vibrance separation
        val newLuma = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0.0f, 1.0f)
        val satGain = 1.08f
        r = (newLuma + (r - newLuma) * satGain).coerceIn(0.0f, 1.0f)
        g = (newLuma + (g - newLuma) * satGain).coerceIn(0.0f, 1.0f)
        b = (newLuma + (b - newLuma) * satGain).coerceIn(0.0f, 1.0f)

        // Strict endpoints: pure black stays (0,0,0), pure white stays (1,1,1)
        if (rIn <= 0.0001f && gIn <= 0.0001f && bIn <= 0.0001f) return floatArrayOf(0f, 0f, 0f)
        if (rIn >= 0.9999f && gIn >= 0.9999f && bIn >= 0.9999f) return floatArrayOf(1f, 1f, 1f)
        return floatArrayOf(r, g, b)
    }

    /**
     * Esports Clarity (Khronos PBR Neutral inspired): zero hue/color tint, crisp midtone separation,
     * gentle dark-silhouette lift, and soft highlight roll-off so crosshairs and enemies pop cleanly.
     */
    private fun evaluateEsportsClarityLutSample(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        if (rIn <= 0.0001f && gIn <= 0.0001f && bIn <= 0.0001f) return floatArrayOf(0f, 0f, 0f)
        if (rIn >= 0.9999f && gIn >= 0.9999f && bIn >= 0.9999f) return floatArrayOf(1f, 1f, 1f)

        val luma = 0.2126f * rIn + 0.7152f * gIn + 0.0722f * bIn
        // Smooth S-curve micro-contrast + subtle dark-corner separation
        val sCurve = luma * luma * (3.0f - 2.0f * luma)
        val shadowLift = 0.032f * luma * (1.0f - luma) * (1.0f - luma)
        val targetLuma = (luma + (sCurve - luma) * 0.24f + shadowLift).coerceIn(0.0f, 1.0f)
        val scale = if (luma > 0.001f) (targetLuma / luma).coerceIn(0.85f, 1.18f) else 1.0f

        val r = (rIn * scale).coerceIn(0.0f, 1.0f)
        val g = (gIn * scale).coerceIn(0.0f, 1.0f)
        val b = (bIn * scale).coerceIn(0.0f, 1.0f)

        // Tiny neutral chroma crispness (+5%) with zero hue rotation
        val outLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        return floatArrayOf(
            (outLuma + (r - outLuma) * 1.05f).coerceIn(0.0f, 1.0f),
            (outLuma + (g - outLuma) * 1.05f).coerceIn(0.0f, 1.0f),
            (outLuma + (b - outLuma) * 1.05f).coerceIn(0.0f, 1.0f)
        )
    }

    fun uploadCinemaLutTexture2d(gradeMode: String): Int {
        val rgba = buildCinemaLutRgbaBytes(gradeMode)
        val directBuf = ByteBuffer.allocateDirect(rgba.size)
            .order(ByteOrder.nativeOrder())
            .put(rgba)
        directBuf.position(0)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            LUT_WIDTH,
            LUT_HEIGHT,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            directBuf
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return texId
    }

    private const val OES_VS_ES30 = """#version 300 es
        precision highp float;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        uniform vec2 uTexelStep;
        in vec4 aPosition;
        in vec4 aTexCoord;
        out vec2 vTexCoord;
        out vec2 vUvN;
        out vec2 vUvS;
        out vec2 vUvE;
        out vec2 vUvW;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vec2 uv = (uTexMatrix * aTexCoord).xy;
            vTexCoord = uv;
            vUvN = uv + vec2(0.0, uTexelStep.y);
            vUvS = uv - vec2(0.0, uTexelStep.y);
            vUvE = uv + vec2(uTexelStep.x, 0.0);
            vUvW = uv - vec2(uTexelStep.x, 0.0);
        }
    """

    private const val OES_FS_BODY_CORE = """
        uniform highp vec2 uTexelStep;
        uniform highp vec2 uTexSize;
        uniform mediump float uFastPassthrough;
        uniform mediump float uUpscaler;
        uniform mediump float uBlurMode;
        uniform mediump float uShadowBoost;
        uniform mediump float uGradeMode;
        uniform mediump float uVivid;
        uniform mediump vec3 uKelvinTint;
        uniform mediump float uSharpen;

        mediump vec3 agxContrastPoly(mediump vec3 x) {
            mediump vec3 x2 = x * x;
            mediump vec3 x4 = x2 * x2;
            mediump vec3 x6 = x4 * x2;
            return clamp(
                -17.86 * x6 * x + 78.01 * x6 - 126.7 * x4 * x + 92.06 * x4
                - 28.72 * x2 * x + 4.361 * x2 - 0.1718 * x + 0.002857,
                0.0,
                1.0
            );
        }

        mediump vec3 applyAgxSdrCinema(mediump vec3 col) {
            mediump mat3 agxMat = mat3(
                0.84247906, 0.04232824, 0.04237565,
                0.07843360, 0.87846864, 0.07843360,
                0.07922375, 0.07916613, 0.87914297
            );
            mediump mat3 agxMatInv = mat3(
                1.19687900, -0.05289685, -0.05297164,
                -0.09802088, 1.15190313, -0.09804345,
                -0.09902974, -0.09896118, 1.15107367
            );

            mediump float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
            mediump float hlBoost = 1.0 + 1.8 * luma * luma * luma;
            mediump vec3 lin = pow(max(col, vec3(0.0002)), vec3(2.2)) * hlBoost;
            lin = agxMat * lin;
            mediump vec3 logCol = clamp(log2(max(lin, vec3(0.0002))), -12.47393, 4.026069);
            mediump vec3 x = (logCol + 12.47393) / 16.5;
            mediump vec3 y = agxContrastPoly(x);
            mediump vec3 outCol = clamp(agxMatInv * y, 0.0, 1.0);
            mediump vec3 normCol = clamp(outCol / 0.897, 0.0, 1.0);
            mediump vec3 punch = pow(max(normCol, vec3(0.0002)), vec3(1.28));
            mediump vec3 safeAgx = max(punch, col * 0.86);
            return clamp(mix(col, safeAgx, 0.78), 0.0, 1.0);
        }

        mediump vec3 sampleLut256x16(mediump vec3 col) {
            mediump vec3 c = clamp(col, 0.0, 1.0);
            highp float blueScaled = c.b * 15.0;
            highp float slice0 = floor(blueScaled);
            highp float slice1 = min(slice0 + 1.0, 15.0);
            mediump float bFrac = float(blueScaled - slice0);
            highp float uOff = (0.5 + c.r * 15.0) / 256.0;
            highp float vCoord = (0.5 + c.g * 15.0) / 16.0;
            highp float u0 = slice0 / 16.0 + uOff;
            highp float u1 = slice1 / 16.0 + uOff;
            mediump vec3 c0 = TEX_FETCH(sLutTex, vec2(u0, vCoord)).rgb;
            mediump vec3 c1 = TEX_FETCH(sLutTex, vec2(u1, vCoord)).rgb;
            return mix(c0, c1, bFrac);
        }

        mediump vec3 applyOrderedVisualFilters(mediump vec3 baseCol) {
            mediump vec3 col = baseCol;

            if (uSharpen > 0.01 || uShadowBoost > 0.5) {
                mediump vec3 n = TEX_FETCH(sTexture, vUvN).rgb;
                mediump vec3 s = TEX_FETCH(sTexture, vUvS).rgb;
                mediump vec3 e = TEX_FETCH(sTexture, vUvE).rgb;
                mediump vec3 w = TEX_FETCH(sTexture, vUvW).rgb;

                if (uSharpen > 0.01) {
                    // True AMD FidelityFX RCAS (halo-free negative-lobe sharpening, FP16-safe bounds)
                    mediump vec3 mn4 = min(min(n, s), min(e, w));
                    mediump vec3 mx4 = max(max(n, s), max(e, w));
                    mediump vec3 mn5 = min(mn4, col);
                    mediump vec3 mx5 = max(mx4, col);
                    mediump vec3 limitLo = mn5 / max(4.0 * mx4, vec3(0.001));
                    mediump vec3 limitHi = (1.0 - mx5) / max(4.0 * (1.0 - mn4), vec3(0.001));
                    mediump vec3 lobeVec = min(limitLo, limitHi);
                    mediump float lobeMag = min(min(lobeVec.r, min(lobeVec.g, lobeVec.b)), 0.1875);

                    mediump float cL = dot(col, vec3(0.2126, 0.7152, 0.0722));
                    mediump float nL = dot(n, vec3(0.2126, 0.7152, 0.0722));
                    mediump float sL = dot(s, vec3(0.2126, 0.7152, 0.0722));
                    mediump float eL = dot(e, vec3(0.2126, 0.7152, 0.0722));
                    mediump float wL = dot(w, vec3(0.2126, 0.7152, 0.0722));
                    mediump float nz = 0.25 * (nL + sL + eL + wL) - cL;
                    mediump float lRange = max(max(max(nL, sL), max(eL, wL)), cL)
                        - min(min(min(nL, sL), min(eL, wL)), cL);
                    mediump float denoise = 1.0 - 0.5 * clamp(abs(nz) / max(lRange, 0.001), 0.0, 1.0);

                    mediump float lobe = -lobeMag * uSharpen * denoise;
                    mediump float rcpL = 1.0 / (1.0 + 4.0 * lobe);
                    col = clamp((col + lobe * (n + s + e + w)) * rcpL, 0.0, 1.0);
                }

                if (uShadowBoost > 0.5) {
                    mediump vec3 avg = 0.25 * (n + s + e + w);
                    mediump float ambLuma = dot(0.5 * (col + avg), vec3(0.2126, 0.7152, 0.0722));
                    mediump float darkMask = 1.0 - smoothstep(0.08, 0.44, ambLuma);
                    col = clamp(col + (0.22 * darkMask) * col * (1.0 - col) * (1.0 - col), 0.0, 1.0);
                }
            }

            if (uGradeMode > 1.5) {
                col = sampleLut256x16(col);
            } else if (uGradeMode > 0.5) {
                col = applyAgxSdrCinema(col);
            }

            if (uVivid > 0.5) {
                // Perceptual highlight- & skin-safe saturation pop (prevents neon blue/red HEVC clipping)
                mediump float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                mediump float maxC = max(col.r, max(col.g, col.b));
                mediump float minC = min(col.r, min(col.g, col.b));
                mediump float curSat = maxC - minC;
                mediump float skinProtect = 1.0 - 0.28 * clamp(col.r - col.g, 0.0, 1.0);
                mediump float hiProtect = 1.0 - 0.35 * smoothstep(0.74, 0.98, luma);
                mediump float vibGain = 1.0 + (0.26 * (1.0 - curSat) * skinProtect * hiProtect);
                col = clamp(vec3(luma) + (col - vec3(luma)) * vibGain, 0.0, 1.0);
            }

            col = clamp(col * uKelvinTint, 0.0, 1.0);
            return col;
        }

        mediump vec3 sampleGameSpatial(highp vec2 uv) {
            if (uBlurMode > 0.5) {
                // Single-pass 5-tap rotated Kawase blur (-44.4% texture reads vs 9-tap, 0 B extra VRAM)
                highp vec2 dA = uTexelStep * vec2(6.5, 3.5);
                highp vec2 dB = uTexelStep * vec2(-3.5, 6.5);
                mediump vec3 acc = TEX_FETCH(sTexture, uv).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv + dA).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv - dA).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv + dB).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv - dB).rgb * 0.20;
                return acc * 0.54;
            }

            if (uUpscaler < 0.5) {
                return TEX_FETCH(sTexture, uv).rgb;
            }

            // Precomputed uTexSize eliminates ~221M per-pixel vec2 divisions/sec at 1440p60
            highp vec2 coord = uv * uTexSize - 0.5;
            highp vec2 f = fract(coord);
            highp vec2 sf = f * f * (3.0 - 2.0 * f);
            highp vec2 smoothUv = (floor(coord) + sf + 0.5) * uTexelStep;

            if (uUpscaler < 1.5) {
                mediump vec3 c = TEX_FETCH(sTexture, smoothUv).rgb;
                mediump vec3 n = TEX_FETCH(sTexture, smoothUv + vec2(0.0, uTexelStep.y * 0.65)).rgb;
                mediump vec3 s = TEX_FETCH(sTexture, smoothUv - vec2(0.0, uTexelStep.y * 0.65)).rgb;
                mediump vec3 e = TEX_FETCH(sTexture, smoothUv + vec2(uTexelStep.x * 0.65, 0.0)).rgb;
                mediump vec3 w = TEX_FETCH(sTexture, smoothUv - vec2(uTexelStep.x * 0.65, 0.0)).rgb;
                mediump vec3 minB = min(c, min(min(n, s), min(e, w)));
                mediump vec3 maxB = max(c, max(max(n, s), max(e, w)));
                return clamp(c * 1.16 - 0.04 * (n + s + e + w), minB, maxB);
            }

            highp vec2 tmuDiag = uTexelStep * 1.2071;
            mediump vec3 c0 = TEX_FETCH(sTexture, smoothUv).rgb;
            mediump vec3 d1 = TEX_FETCH(sTexture, smoothUv + tmuDiag).rgb;
            mediump vec3 d2 = TEX_FETCH(sTexture, smoothUv - tmuDiag).rgb;
            mediump vec3 d3 = TEX_FETCH(sTexture, smoothUv + vec2(tmuDiag.x, -tmuDiag.y)).rgb;
            mediump vec3 d4 = TEX_FETCH(sTexture, smoothUv + vec2(-tmuDiag.x, tmuDiag.y)).rgb;
            mediump vec3 lo = min(c0, min(min(d1, d2), min(d3, d4)));
            mediump vec3 hi = max(c0, max(max(d1, d2), max(d3, d4)));
            mediump vec3 recon = c0 * 1.32 - 0.08 * (d1 + d2 + d3 + d4);
            return clamp(recon, lo, hi);
        }
    """

    private val OES_FS_ES30 = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        in highp vec2 vTexCoord;
        in highp vec2 vUvN;
        in highp vec2 vUvS;
        in highp vec2 vUvE;
        in highp vec2 vUvW;
        uniform samplerExternalOES sTexture;
        uniform sampler2D sLutTex;
        out mediump vec4 fragColor;
        ${OES_FS_BODY_CORE.replace("TEX_FETCH", "texture")}
        void main() {
            if (uFastPassthrough > 0.5) {
                fragColor = vec4(texture(sTexture, vTexCoord).rgb, 1.0);
                return;
            }
            mediump vec3 col = sampleGameSpatial(vTexCoord);
            if (uBlurMode < 0.5) {
                col = applyOrderedVisualFilters(col);
            }
            fragColor = vec4(col, 1.0);
        }
    """

    private const val OES_VS_ES20 = """
        precision highp float;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        uniform vec2 uTexelStep;
        attribute vec4 aPosition;
        attribute vec4 aTexCoord;
        varying vec2 vTexCoord;
        varying vec2 vUvN;
        varying vec2 vUvS;
        varying vec2 vUvE;
        varying vec2 vUvW;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vec2 uv = (uTexMatrix * aTexCoord).xy;
            vTexCoord = uv;
            vUvN = uv + vec2(0.0, uTexelStep.y);
            vUvS = uv - vec2(0.0, uTexelStep.y);
            vUvE = uv + vec2(uTexelStep.x, 0.0);
            vUvW = uv - vec2(uTexelStep.x, 0.0);
        }
    """

    private val OES_FS_ES20 = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying highp vec2 vTexCoord;
        varying highp vec2 vUvN;
        varying highp vec2 vUvS;
        varying highp vec2 vUvE;
        varying highp vec2 vUvW;
        uniform samplerExternalOES sTexture;
        uniform sampler2D sLutTex;
        ${OES_FS_BODY_CORE.replace("TEX_FETCH", "texture2D")}
        void main() {
            if (uFastPassthrough > 0.5) {
                gl_FragColor = vec4(texture2D(sTexture, vTexCoord).rgb, 1.0);
                return;
            }
            mediump vec3 col = sampleGameSpatial(vTexCoord);
            if (uBlurMode < 0.5) {
                col = applyOrderedVisualFilters(col);
            }
            gl_FragColor = vec4(col, 1.0);
        }
    """

    private const val RGBA_VS = """
        uniform mat4 uMVPMatrix;
        attribute vec4 aPosition;
        attribute vec4 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vTexCoord = aTexCoord.xy;
        }
    """

    private const val RGBA_FS = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D sRgbaTex;
        void main() {
            gl_FragColor = texture2D(sRgbaTex, vTexCoord);
        }
    """

    fun buildOesPipelineProgram(allowEs30Shader: Boolean): OesHandles {
        var prog = 0
        if (allowEs30Shader) {
            prog = tryLinkProgram(OES_VS_ES30, OES_FS_ES30)
        }
        if (prog == 0) {
            prog = tryLinkProgram(OES_VS_ES20, OES_FS_ES20)
        }
        if (prog == 0) {
            throw IllegalStateException("Failed to compile OpenGL OES video shader")
        }
        return OesHandles(
            programId = prog,
            aPosLoc = GLES20.glGetAttribLocation(prog, "aPosition"),
            aTexLoc = GLES20.glGetAttribLocation(prog, "aTexCoord"),
            uMvpLoc = GLES20.glGetUniformLocation(prog, "uMVPMatrix"),
            uTexMatLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix"),
            uTexSamplerLoc = GLES20.glGetUniformLocation(prog, "sTexture"),
            uLutSamplerLoc = GLES20.glGetUniformLocation(prog, "sLutTex"),
            uTexelStepLoc = GLES20.glGetUniformLocation(prog, "uTexelStep"),
            uTexSizeLoc = GLES20.glGetUniformLocation(prog, "uTexSize"),
            uFastPassthroughLoc = GLES20.glGetUniformLocation(prog, "uFastPassthrough"),
            uUpscalerLoc = GLES20.glGetUniformLocation(prog, "uUpscaler"),
            uBlurModeLoc = GLES20.glGetUniformLocation(prog, "uBlurMode"),
            uShadowBoostLoc = GLES20.glGetUniformLocation(prog, "uShadowBoost"),
            uGradeModeLoc = GLES20.glGetUniformLocation(prog, "uGradeMode"),
            uVividLoc = GLES20.glGetUniformLocation(prog, "uVivid"),
            uKelvinTintLoc = GLES20.glGetUniformLocation(prog, "uKelvinTint"),
            uSharpenLoc = GLES20.glGetUniformLocation(prog, "uSharpen")
        )
    }

    fun buildRgba2dProgram(): Rgba2dHandles {
        val prog = tryLinkProgram(RGBA_VS, RGBA_FS)
        if (prog == 0) {
            throw IllegalStateException("Failed to compile OpenGL RGBA overlay shader")
        }
        return Rgba2dHandles(
            programId = prog,
            aPosLoc = GLES20.glGetAttribLocation(prog, "aPosition"),
            aTexLoc = GLES20.glGetAttribLocation(prog, "aTexCoord"),
            uMvpLoc = GLES20.glGetUniformLocation(prog, "uMVPMatrix"),
            uSamplerLoc = GLES20.glGetUniformLocation(prog, "sRgbaTex")
        )
    }

    private fun tryLinkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileChecked(GLES20.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileChecked(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileChecked(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    fun uploadBitmapTexture2d(bitmap: Bitmap, nearestFilter: Boolean = false): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0
        val filter = if (nearestFilter) GLES20.GL_NEAREST else GLES20.GL_LINEAR
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        return texId
    }

    fun updateBitmapTexture2d(texId: Int, bitmap: Bitmap) {
        if (texId == 0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
    }

    fun deleteTexture2d(texId: Int) {
        if (texId != 0) {
            try { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) } catch (_: Exception) {}
        }
    }

    fun createFloatBuffer(coords: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(coords)
                position(0)
            }
}

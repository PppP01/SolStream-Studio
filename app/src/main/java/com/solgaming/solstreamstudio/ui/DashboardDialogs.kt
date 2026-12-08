/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.KeystoreVault
import com.solgaming.solstreamstudio.SolStreamService
import com.solgaming.solstreamstudio.SolVideoPipeline
import com.solgaming.solstreamstudio.StreamSettings
import com.solgaming.solstreamstudio.recorder.SolHudAndQrRenderer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Modular dashboard dialogs, visual user guide cards, YouTube Shorts 9:16 Safe-Zone Previewer,
 * Accessibility prominent disclosure, Session Reports / Saved Clips viewers,
 * and 5-Metric Network Analyzer.
 */
object DashboardDialogs {

    const val PRIVACY_POLICY_URL =
        "https://github.com/PppP01/SolStream-Studio-Releases/blob/main/PRIVACY_POLICY.md"

    private val netTestBusy = AtomicBoolean(false)

    val isNetworkTestRunning: Boolean
        get() = netTestBusy.get()

    internal fun buildPlayStoreListingUrls(packageName: String): Pair<String, String> {
        val cleanPkg = packageName.trim().ifBlank { "com.solgaming.solstreamstudio" }
        return "market://details?id=$cleanPkg" to "https://play.google.com/store/apps/details?id=$cleanPkg"
    }

    fun openPrivacyPolicyUrl(activity: Activity) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            copyPlainTextToClipboard(activity, "SolStream Privacy Policy", PRIVACY_POLICY_URL)
            Toast.makeText(
                activity,
                "No browser found — Privacy Policy URL copied to clipboard.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun copyPlainTextToClipboard(context: Context, label: String, text: String) {
        try {
            val appCtx = context.applicationContext ?: context
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
                    }
                } catch (_: Exception) {
                }
            }
            cm.setPrimaryClip(clip)
        } catch (_: Exception) {
        }
    }

    fun buildBrandAntiKillOneLiner(): String {
        val mfr = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        return when {
            mfr.contains("samsung") ->
                "Samsung Tip: Set Battery → Unrestricted, add SolStream & your game to Device Care → Memory → Excluded apps, and keep RAM Plus OFF."
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") ->
                "HyperOS/MIUI Tip: Set Battery → No restrictions, enable Autostart, and lock SolStream in Recents."
            mfr.contains("oneplus") || mfr.contains("oppo") || mfr.contains("realme") ->
                "ColorOS/OxygenOS Tip: Turn ON Allow Background Activity and lock SolStream in Recents."
            mfr.contains("vivo") || mfr.contains("iqoo") ->
                "Vivo/iQOO Tip: Allow High Background Power Consumption, lock in Recents, and keep Game Frame Interpolation OFF."
            mfr.contains("motorola") || mfr.contains("moto") ->
                "Motorola Tip: Set Battery → Unrestricted, disable RAM Boost / Adaptive Battery throttling, and lock SolStream in Recents."
            mfr.contains("nothing") || mfr.contains("cmf") ->
                "Nothing/CMF Tip: Set Battery → Unrestricted in App Info and keep RAM Booster OFF for smoother marathon streams."
            else ->
                "Android Tip: Set Battery → Unrestricted in App Info so Android never cuts long broadcasts."
        }
    }

    private fun readPhysicalPanelLongShort(activity: Activity): Pair<Int, Int> {
        return try {
            val wm = activity.windowManager
            val (rawW, rawH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
            val longSide = max(rawW, rawH).coerceAtLeast(1280).let { if (it % 2 == 0) it else it - 1 }
            val shortSide = min(rawW, rawH).coerceAtLeast(720).let { if (it % 2 == 0) it else it - 1 }
            longSide to shortSide
        } catch (_: Exception) {
            val dm = activity.resources.displayMetrics
            val longSide = max(dm.widthPixels, dm.heightPixels).coerceAtLeast(1280).let { if (it % 2 == 0) it else it - 1 }
            val shortSide = min(dm.widthPixels, dm.heightPixels).coerceAtLeast(720).let { if (it % 2 == 0) it else it - 1 }
            longSide to shortSide
        }
    }

    /**
     * In-App 9:16 YouTube Shorts Safe-Zone Visual Previewer (v1.6.5 SolShorts™ Studio).
     * Mirrors SolHudAndQrRenderer.computeShortsTopLayout() and SolVideoPipeline.kt's exact 3-tier
     * Capture Cooler (1600 / 1760 / 1920) & NDC math across phones AND Android tablets.
     */
    fun showShortsSafeZonePreviewDialog(
        activity: Activity,
        settings: StreamSettings
    ) {
        val (panelLong, panelShort) = readPhysicalPanelLongShort(activity)
        val srcAspect = (panelLong.toFloat() / panelShort.toFloat()).coerceIn(1.25f, 2.40f)
        val dstAspect = 9.0f / 16.0f

        val framing = settings.framingMode.uppercase(Locale.US)
        val zoomPct = settings.smartZoomPercent.coerceIn(100, 250)
        val targetShortSidePx = min(settings.width, settings.height).coerceAtLeast(360)
        val sideCropPct = when {
            framing == "FILL" -> (((1.0f - (dstAspect / srcAspect)) * 50.0f).coerceIn(0f, 45f))
            framing == "SMART" && zoomPct > 100 -> (((1.0f - (100.0f / zoomPct.toFloat())) * 50.0f).coerceIn(0f, 40f))
            else -> 0.0f
        }

        val mapSuppressed = SolVideoPipeline.isMinimapLoupeSuppressedByShield(
            settings.shortsMinimapLoupe,
            settings.minimapShieldEnabled,
            settings.minimapShieldCorner
        )
        val hasActiveLoupes = !settings.shortsScoreLoupe.equals("OFF", ignoreCase = true) ||
            (!settings.shortsMinimapLoupe.equals("OFF", ignoreCase = true) && !mapSuppressed)

        val (capW, capH) = SolVideoPipeline.scaleCaptureForShortsCooler(
            rawW = panelLong,
            rawH = panelShort,
            framingMode = framing,
            smartZoomPercent = zoomPct,
            coolerEnabled = settings.shortsCaptureCooler,
            outShortSidePx = targetShortSidePx,
            hasActiveLoupes = hasActiveLoupes
        )
        val rawPx = panelLong.toLong() * panelShort.toLong()
        val capPx = capW.toLong() * capH.toLong()
        val bandwidthSavedPct = if (rawPx > 0L && capPx < rawPx) {
            (((rawPx - capPx) * 100L) / rawPx).toInt()
        } else {
            0
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#050A14"))
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 10))
        }

        val previewView = ShortsPreviewCanvasView(activity, settings, srcAspect)
        container.addView(
            previewView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        )

        val coolerLine = when {
            !settings.shortsCaptureCooler ->
                "Capture Cooler: OFF (Full ${panelLong}×${panelShort} panel capture)"
            targetShortSidePx > 1080 ->
                "Capture Cooler: ON (Auto-Bypassed >1080p • Full ${panelLong}×${panelShort} capture)"
            bandwidthSavedPct > 0 ->
                "Capture Cooler: ON (${capW}×${capH} • -${bandwidthSavedPct}% capture bandwidth)"
            else ->
                "Capture Cooler: ON (${capW}×${capH} • Panel already within cooler cap)"
        }
        val loupeLine = "Loupes: Score(55%)=${settings.shortsScoreLoupe} • Minimap(38%)=" +
            if (mapSuppressed) "${settings.shortsMinimapLoupe} (Paused by Blur Shield)" else settings.shortsMinimapLoupe
        val headerLine = "Shorts Pro Header: " +
            if (settings.shortsHeaderLayout) "ON (Auto-stacked below 15% YT Top Bar)" else "OFF (Standard Corners)"

        val infoTv = TextView(activity).apply {
            text = buildString {
                append("Framing: $framing")
                if (framing == "SMART") append(" ($zoomPct% • ~${String.format(Locale.US, "%.0f%%", sideCropPct)} side crop)")
                append(" • Anchor: ${settings.shortsVerticalAnchor}\n")
                append("$loupeLine\n")
                append("$headerLine\n")
                append("$coolerLine\n")
                append("Red zones = YouTube Shorts LIVE header (15%), Live Chat (35%) & Right Like/Share buttons (18%).")
            }
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            setLineSpacing(dp(activity, 2).toFloat(), 1.0f)
        }
        container.addView(infoTv)

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(container)
        }
        AlertDialog.Builder(activity)
            .setTitle("👁️ 9:16 YouTube Shorts Safe-Zone Preview")
            .setView(scroll)
            .setPositiveButton("Got It", null)
            .show()
    }

    private class ShortsPreviewCanvasView(
        context: Context,
        private val settings: StreamSettings,
        private val srcAspect: Float
    ) : View(context) {
        private val dstAspect = 9.0f / 16.0f
        private val density = context.resources.displayMetrics.density

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val frameStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#38BDF8")
            strokeWidth = 2f * density
        }
        private val gameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#12304D")
        }
        private val gameStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#00E5FF")
            strokeWidth = 2f * density
        }
        private val loupeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0B2A3D")
        }
        private val loupeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#00E5FF")
            strokeWidth = 1.5f * density
        }
        private val deadZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(72, 255, 23, 68)
        }
        private val deadZoneStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(145, 255, 82, 82)
            strokeWidth = 1f * density
        }
        private val overlayChipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#4C1D95")
        }
        private val overlayChipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#A78BFA")
            strokeWidth = 1f * density
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F8FAFC")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = 10f * density
        }
        private val smallLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E0F2FE")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = 8.2f * density
        }
        private val deadLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FDA4AF")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = 8.5f * density
        }
        private val tmpRect = RectF()
        private val tmpMvp = FloatArray(16)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val screenH = context.resources.displayMetrics.heightPixels
            val screenW = context.resources.displayMetrics.widthPixels
            val maxH = min((400f * density).roundToInt(), (screenH * 0.48f).roundToInt()).coerceAtLeast((240f * density).roundToInt())
            val maxW = (screenW * 0.72f).roundToInt().coerceAtLeast((150f * density).roundToInt())
            var h = maxH
            var w = (h * dstAspect).roundToInt()
            if (w > maxW) {
                w = maxW
                h = (w / dstAspect).roundToInt()
            }
            setMeasuredDimension(w, h)
        }

        private fun ndcX(x: Float, w: Float): Float = (x + 1.0f) * 0.5f * w
        private fun ndcY(y: Float, h: Float): Float = (1.0f - y) * 0.5f * h

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 4f || h <= 4f) return

            // 1. Canvas Backdrop
            bgPaint.color = when (settings.shortsBackdropMode.uppercase(Locale.US)) {
                "DARK" -> Color.parseColor("#070B14")
                "POSTER" -> Color.parseColor("#1A1330")
                else -> Color.parseColor("#0F1A2E")
            }
            tmpRect.set(0f, 0f, w, h)
            canvas.drawRect(tmpRect, bgPaint)

            // 2. Gameplay Window (exact SolVideoPipeline NDC math)
            val framing = settings.framingMode.uppercase(Locale.US)
            val zoomPct = settings.smartZoomPercent.coerceIn(100, 250)
            val activeZoom = if (framing == "SMART") zoomPct / 100.0f else 1.0f
            val sharpScaleY = if (framing == "FILL") {
                1.0f
            } else {
                ((dstAspect / srcAspect) * activeZoom).coerceIn(0.10f, 1.50f)
            }
            val translateY = SolVideoPipeline.computeShortsVerticalOffsetNdc(
                isVerticalDst = true,
                isLandscapeSrc = true,
                framingMode = framing,
                sharpScaleY = sharpScaleY,
                anchorMode = settings.shortsVerticalAnchor
            )
            val topNdc = (translateY + sharpScaleY).coerceIn(-1.0f, 1.0f)
            val botNdc = (translateY - sharpScaleY).coerceIn(-1.0f, 1.0f)

            tmpRect.set(0f, ndcY(topNdc, h), w, ndcY(botNdc, h))
            canvas.drawRect(tmpRect, gameFillPaint)
            canvas.drawRect(tmpRect, gameStrokePaint)

            val gameCenterY = (tmpRect.top + tmpRect.bottom) * 0.5f
            val mainText = if (framing == "SMART") "GAMEPLAY ($framing $zoomPct%)" else "GAMEPLAY ($framing)"
            canvas.drawText(mainText, w * 0.5f, gameCenterY + (3.5f * density), labelPaint)

            // 3. Shared Shorts Top-Area Safe Stack (Row 1 Pro Overlays + Row 2 55%/38% Loupes)
            val scoreCrop = if (framing != "FILL") {
                SolVideoPipeline.resolveShortsLoupeSourceCrop(settings.shortsScoreLoupe, isMinimap = false)
            } else {
                null
            }
            val mapSuppressed = SolVideoPipeline.isMinimapLoupeSuppressedByShield(
                settings.shortsMinimapLoupe,
                settings.minimapShieldEnabled,
                settings.minimapShieldCorner
            )
            val mapCrop = if (framing != "FILL" && !mapSuppressed) {
                SolVideoPipeline.resolveShortsLoupeSourceCrop(settings.shortsMinimapLoupe, isMinimap = true)
            } else {
                null
            }
            val hasQr = settings.qrOverlayEnabled && settings.qrOverlayText.isNotBlank()

            val topLayout = SolHudAndQrRenderer.computeShortsTopLayout(
                dstW = 1080,
                dstH = 1920,
                gameTopNdc = topNdc,
                hasScoreLoupe = scoreCrop != null,
                hasMinimapLoupe = mapCrop != null,
                loupesPaused = false,
                shortsHeaderLayout = settings.shortsHeaderLayout,
                hudEnabled = settings.hudTelemetryEnabled,
                qrEnabled = hasQr,
                pngTuberEnabled = settings.pngTuberEnabled
            )

            // Draw Row 2 Tactical HUD Loupes
            if (topLayout.hasLoupeBand) {
                if (scoreCrop != null) {
                    val cropAspect = ((scoreCrop.x1 - scoreCrop.x0) * srcAspect) /
                        max(0.05f, scoreCrop.yBot - scoreCrop.yTop)
                    SolVideoPipeline.computeShortsLoupeDestNdc(
                        slotLeftNdc = topLayout.scoreSlotLeftNdc,
                        slotRightNdc = topLayout.scoreSlotRightNdc,
                        slotBottomNdc = topLayout.loupeBottomNdc,
                        slotTopNdc = topLayout.loupeTopNdc,
                        cropAspect = cropAspect,
                        dstAspect = dstAspect,
                        alignRight = false
                    )?.let { dest ->
                        tmpRect.set(ndcX(dest.left, w), ndcY(dest.top, h), ndcX(dest.right, w), ndcY(dest.bottom, h))
                        canvas.drawRect(tmpRect, loupeFillPaint)
                        canvas.drawRect(tmpRect, loupeStrokePaint)
                        val lbl = if (settings.shortsScoreLoupe == "TOP_LEFT_FEED") "SCORE+FEED" else "SCORE"
                        canvas.drawText(lbl, tmpRect.centerX(), tmpRect.centerY() + (3f * density), smallLabelPaint)
                    }
                }
                if (mapCrop != null) {
                    val cropAspect = ((mapCrop.x1 - mapCrop.x0) * srcAspect) /
                        max(0.05f, mapCrop.yBot - mapCrop.yTop)
                    SolVideoPipeline.computeShortsLoupeDestNdc(
                        slotLeftNdc = topLayout.minimapSlotLeftNdc,
                        slotRightNdc = topLayout.minimapSlotRightNdc,
                        slotBottomNdc = topLayout.loupeBottomNdc,
                        slotTopNdc = topLayout.loupeTopNdc,
                        cropAspect = cropAspect,
                        dstAspect = dstAspect,
                        alignRight = true
                    )?.let { dest ->
                        tmpRect.set(ndcX(dest.left, w), ndcY(dest.top, h), ndcX(dest.right, w), ndcY(dest.bottom, h))
                        canvas.drawRect(tmpRect, loupeFillPaint)
                        canvas.drawRect(tmpRect, loupeStrokePaint)
                        canvas.drawText("MINIMAP", tmpRect.centerX(), tmpRect.centerY() + (3f * density), smallLabelPaint)
                    }
                }
            }

            // 4. Active Pro Overlays (Exact Safe-Stack Rects when Shorts Pro Header ON; exact SolVideoPipeline corners when OFF)
            if (settings.shortsHeaderLayout) {
                topLayout.hudRect?.let { drawNdcOverlayBadge(canvas, w, h, it, "HUD") }
                topLayout.pngTuberRect?.let { drawNdcOverlayBadge(canvas, w, h, it, "AVATAR") }
                topLayout.qrRect?.let { drawNdcOverlayBadge(canvas, w, h, it, "QR") }
            } else {
                if (settings.hudTelemetryEnabled) {
                    SolHudAndQrRenderer.computeCornerQuadMvp(
                        tmpMvp,
                        SolHudAndQrRenderer.HUD_WIDTH_PX,
                        SolHudAndQrRenderer.HUD_HEIGHT_PX,
                        1080,
                        1920,
                        settings.hudTelemetryCorner,
                        0.042f,
                        0.52f
                    )
                    drawNdcOverlayBadge(canvas, w, h, mvpToNdcRect(tmpMvp), "HUD")
                }
                if (settings.pngTuberEnabled) {
                    val avSizeFrac = (settings.pngTuberSizePercent.coerceIn(12, 30) / 100.0f) * 0.78f
                    SolHudAndQrRenderer.computeCornerQuadMvp(
                        tmpMvp,
                        512,
                        512,
                        1080,
                        1920,
                        settings.pngTuberCorner,
                        avSizeFrac,
                        0.34f
                    )
                    drawNdcOverlayBadge(canvas, w, h, mvpToNdcRect(tmpMvp), "AVATAR")
                }
                if (hasQr) {
                    SolHudAndQrRenderer.computeCornerQuadMvp(
                        tmpMvp,
                        SolHudAndQrRenderer.QR_SIZE_PX,
                        SolHudAndQrRenderer.QR_SIZE_PX,
                        1080,
                        1920,
                        settings.qrOverlayCorner,
                        0.13f,
                        0.24f
                    )
                    drawNdcOverlayBadge(canvas, w, h, mvpToNdcRect(tmpMvp), "QR")
                }
            }

            // 5. YouTube Shorts UI Dead Zones (Top 15%, Bottom 35%, Right 18% action buttons)
            tmpRect.set(0f, 0f, w, h * 0.15f)
            canvas.drawRect(tmpRect, deadZonePaint)
            canvas.drawRect(tmpRect, deadZoneStrokePaint)
            canvas.drawText("YT TOP BAR (15%)", w * 0.5f, h * 0.085f, deadLabelPaint)

            tmpRect.set(w * 0.82f, h * 0.45f, w, h * 0.65f)
            canvas.drawRect(tmpRect, deadZonePaint)
            canvas.drawRect(tmpRect, deadZoneStrokePaint)
            canvas.drawText("LIKE", tmpRect.centerX(), tmpRect.centerY() + (3f * density), deadLabelPaint)

            tmpRect.set(0f, h * 0.65f, w, h)
            canvas.drawRect(tmpRect, deadZonePaint)
            canvas.drawRect(tmpRect, deadZoneStrokePaint)
            canvas.drawText("YT LIVE CHAT & CHANNEL (35%)", w * 0.5f, h * 0.83f, deadLabelPaint)

            // Outer 9:16 border
            tmpRect.set(1f, 1f, w - 1f, h - 1f)
            canvas.drawRect(tmpRect, frameStrokePaint)
        }

        private fun mvpToNdcRect(mvp: FloatArray): SolHudAndQrRenderer.NdcRect {
            val sx = mvp[0]
            val sy = mvp[5]
            val tx = mvp[12]
            val ty = mvp[13]
            return SolHudAndQrRenderer.NdcRect(
                left = tx - sx,
                bottom = ty - sy,
                right = tx + sx,
                top = ty + sy
            )
        }

        private fun drawNdcOverlayBadge(
            canvas: Canvas,
            w: Float,
            h: Float,
            rect: SolHudAndQrRenderer.NdcRect,
            text: String
        ) {
            tmpRect.set(ndcX(rect.left, w), ndcY(rect.top, h), ndcX(rect.right, w), ndcY(rect.bottom, h))
            canvas.drawRoundRect(tmpRect, 4f * density, 4f * density, overlayChipPaint)
            canvas.drawRoundRect(tmpRect, 4f * density, 4f * density, overlayChipStrokePaint)
            canvas.drawText(text, tmpRect.centerX(), tmpRect.centerY() + (2.8f * density), smallLabelPaint)
        }
    }

    fun showPlainEnglishGlossaryDialog(
        activity: Activity,
        appVersionName: String,
        onOpenBatteryUnrestricted: () -> Unit
    ) {
        val mfr = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        val detectedAntiKillBlock = when {
            mfr.contains("samsung") ->
                "★ YOUR DEVICE: SAMSUNG (${Build.MODEL})\n" +
                    "1. App Info → Battery → Unrestricted.\n" +
                    "2. Device Care → Memory → Excluded apps → add BOTH SolStream Studio and your game.\n" +
                    "3. Device Care → Memory → RAM Plus → OFF (prevents background disk-swap freezes on 8 GB phones).\n" +
                    "4. Game Booster → Plug in your 25W+ PPS charger BEFORE opening your game and enable 'Pause USB PD charging when gaming' for cooler sessions."
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") ->
                "★ YOUR DEVICE: XIAOMI / POCO / REDMI (${Build.MODEL})\n" +
                    "1. App Info → Battery Saver → No restrictions.\n" +
                    "2. Enable Autostart and Lock SolStream Studio in Recents."
            mfr.contains("vivo") || mfr.contains("iqoo") ->
                "★ YOUR DEVICE: VIVO / iQOO (${Build.MODEL})\n" +
                    "1. Enable High Background Power Consumption & lock SolStream in Recents.\n" +
                    "2. Ultra Game Mode: Keep 'Game Frame Interpolation' OFF (use Native 90/120 FPS) for smooth 60 FPS capture."
            mfr.contains("oneplus") || mfr.contains("oppo") || mfr.contains("realme") ->
                "★ YOUR DEVICE: ONEPLUS / OPPO / REALME (${Build.MODEL})\n" +
                    "1. App Info → Battery Usage → turn ON 'Allow background activity'.\n" +
                    "2. Lock SolStream Studio in Recents so memory cleaner skips it."
            mfr.contains("motorola") || mfr.contains("moto") ->
                "★ YOUR DEVICE: MOTOROLA (${Build.MODEL})\n" +
                    "1. App Info → Battery → Unrestricted.\n" +
                    "2. Disable RAM Boost / Adaptive Battery throttling and lock SolStream in Recents."
            mfr.contains("nothing") || mfr.contains("cmf") ->
                "★ YOUR DEVICE: NOTHING / CMF (${Build.MODEL})\n" +
                    "1. App Info → Battery → Unrestricted.\n" +
                    "2. Keep RAM Booster OFF so games & broadcast buffers stay in fast physical RAM."
            else ->
                "★ YOUR DEVICE: ${Build.MANUFACTURER.uppercase(Locale.US)} ${Build.MODEL}\n" +
                    "1. App Info → Battery → Unrestricted (keeps 3+ hour streams uninterrupted)."
        }

        val guideContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
            setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
        }

        guideContainer.addView(
            makeGuideCard(
                context = activity,
                badgeText = "CARD 1 • 3-STEP QUICK START",
                titleText = "Go Live in Under 60 Seconds",
                bodyContent = "1. Paste your YouTube, Twitch, or Kick Stream Key in Card 2 (AES-256 Hardware Keystore encrypted).\n" +
                    "2. Pick your Device Tier (Card 0), One-Tap Studio Profile (Card 2), and Gender Voice Profile (Card 4) — HPF, cinema grading, bitrate, and platform limits auto-sync.\n" +
                    "3. Tap GO LIVE. In YouTube Studio, keep 'Turn on manual settings' OFF so one key works for both 16:9 and 9:16 Shorts. (Internal game audio capture depends on each game permitting Android AudioPlaybackCapture.)",
                accentHex = "#00E5FF"
            )
        )

        guideContainer.addView(
            makeGuideCard(
                context = activity,
                badgeText = "CARD 2 • SOLLUXE™ 3.0 PURE AUDIO",
                titleText = "Voice Presets at a Glance",
                bodyContent = "• SOL_LUXE: Full 6-stage pure condenser chain — deep chest warmth, surgical mud cleanup, silky 4.5–5.1 kHz presence, clean 8.5/9.0 kHz air shelf & smooth VAD leveling.\n" +
                    "• RADIO STUDIO: Shifts presence to 2.9–3.5 kHz (+1.6 dB) with tighter 3.2:1 leveling to cut through intense gunfights.\n" +
                    "• VELVET: Warm natural tone with subtle low-band warmth and gentle 2.0:1 leveling.\n" +
                    "• CLEAN / NEURAL: Noise removal + HPF + smooth leveling with zero EQ coloration.\n" +
                    "• RAW: Dry uncolored mic bypass (retains Mute, Mic Boost & safety peak limiter).\n\n" +
                    "Bluetooth Earphones stay in HD Stereo (A2DP) for footsteps while SolStream captures your phone's 48 kHz studio mic.",
                accentHex = "#8B5CF6"
            )
        )

        val antiKillCard = makeGuideCard(
            context = activity,
            badgeText = "CARD 3 • PREVENT 3-HOUR STREAM CUTS",
            titleText = "Long-Stream Anti-Kill & Over-Game Reconnect",
            bodyContent = "$detectedAntiKillBlock\n\n" +
                "• Entire Screen vs. Single-App Capture: Choose 'Entire Screen' in Android's capture popup if you want your stream to survive a game crash or restart (Single-App mode stops capture whenever the game exits, though SolStream now pops a 2-tap Over-Game Reconnect banner!).\n" +
                "• Exact OS Kill Diagnostics (Android 11+) & Over-Game Reconnect: If Android unexpectedly closes SolStream, it logs the exact kernel kill reason (ApplicationExitInfo), archives your 60s checkpoint into Past History, and pops an over-game Reconnect prompt.\n" +
                "• Instant 0.3s Network Handover: Switching between Wi-Fi and 5G cancels any waiting retry backoff and reconnects straight to Primary ingest.",
            accentHex = "#10B981"
        )
        antiKillCard.addView(
            makeDialogButton(activity, "Open Battery / App Info Settings", "#0D3652") {
                onOpenBatteryUnrestricted()
            }
        )
        guideContainer.addView(antiKillCard)

        guideContainer.addView(
            makeGuideCard(
                context = activity,
                badgeText = "CARD 4 • SOLCLARITY™ ULTRA 2.0, CFR COOLING & SOLSHORTS™",
                titleText = "Crisp-RGSS, OLED Cinema, Zero-Flicker Cooling & Loupes",
                bodyContent = "• Zero-LUT SolClarity™ Ultra 2.0 (0% CPU, SDR & Full-Stack 10-Bit HLG10): 5-Tap Adaptive Crisp-RGSS keeps 1080p/Shorts HUD & edges razor sharp with zero grass shimmer. Stack Sol Cinema, RRR Blockbuster (Gold & Teal + Film Color Density), or Esports Clarity (dark-corner enemy boost for CODM & horror games) with Grade-Aware AMOLED Vivid 2.0, Luma-CAS (Y-only), Adaptive Dark-Corner Boost, and 5-Step Kelvin Temp.\n" +
                    "• Zero-Flicker CFR-Safe Cooling & SolTempGuard™: Cushions saturated bitrate early at QP 14–15 and keeps YouTube output locked at strict 60.00 FPS CFR during Cool Mode & BRB (using 30 Hz capture + zero-motion HEVC skip frames) so mobile viewers never see flicker!\n" +
                    "• SolShorts™ Studio & Pro Overlays: 3-Tier Capture Cooler (1600 / 1760 / 1920), 55% Score+Killfeed & 38% Minimap Loupes below YT's 15% bar (1-tap Lobby Pause), SolHUD™, offline QR, PNGTuber Avatar, and 1080p 📸 Shot thumbnails.\n" +
                    "• Safe Notification Shade: Exactly 3 quick actions (Mute Mic, Scene/BRB, ★ Clip) — Stop stays safely locked inside the app & Floating Pill with 2-tap confirm.",
                accentHex = "#38BDF8"
            )
        )

        val privacyCard = makeGuideCard(
            context = activity,
            badgeText = "CARD 5 • PRIVACY POLICY & OPEN-SOURCE LICENSES",
            titleText = "Data Safety, Accessibility & Credits",
            bodyContent = "• Zero Developer Data Collection: All video/audio processing runs locally on-device and streams solely to your configured RTMP/RTMPS ingest. Zero developer servers, zero analytics, zero ads. Voluntary Cloudflare speed tests send standard network request metadata (IP/HTTP headers) directly to Cloudflare; tapping Check Play Store Update opens the official Google Play Store listing.\n" +
                "• Hardware Keystore: Stream keys are encrypted via Android Keystore (AES-256-GCM) and auto-redacted ([REDACTED_KEY]) from logs.\n" +
                "• AccessibilityService Policy: Used optionally solely to display the assistive floating broadcast control dock over full-screen games (microphone capture uses Android's standard RECORD_AUDIO permission). Strictly sets isAccessibilityTool=\"false\", canRetrieveWindowContent=\"false\", canPerformGestures=\"false\", and subscribes to zero accessibility events — no information is ever accessed, collected, used, logged, stored, or shared off your device.\n\n" +
                "Open-Source Credits:\n" +
                "1. RootEncoder 2.8.2 (Pedro Sánchez / pedroSG94) — Apache-2.0\n" +
                "2. Xiph RNNoise v0.1.1 (Xiph.Org & Jean-Marc Valin) — BSD 3-Clause\n" +
                "3. AndroidX (Core, AppCompat, ExifInterface), Material & Kotlin Coroutines — Apache-2.0",
            accentHex = "#64748B"
        )
        privacyCard.addView(
            makeDialogButton(activity, "🔒 Open Full Privacy Policy", "#0D3652") {
                openPrivacyPolicyUrl(activity)
            }
        )
        guideContainer.addView(privacyCard)

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(guideContainer)
        }
        AlertDialog.Builder(activity)
            .setTitle("📖 SolStream Studio v$appVersionName Guide")
            .setView(scroll)
            .setPositiveButton("Got It", null)
            .show()
    }

    fun showAccessibilityDisclosureDialog(
        activity: Activity,
        allowSkipToStream: Boolean,
        onAcceptOpenSettings: () -> Unit,
        onOpenAppInfoRestricted: () -> Unit,
        onSkipToStream: () -> Unit
    ) {
        val msg = "SolStream Studio optionally uses the Android AccessibilityService API solely to display an assistive floating in-game broadcast control dock (TYPE_ACCESSIBILITY_OVERLAY) over full-screen games for one-tap microphone mute, privacy blur shield, scene switching, overlay toggles, clean thumbnail capture, and clip markers.\n\n" +
            "Microphone & Audio Note:\n" +
            "• Microphone audio is captured separately via Android's standard RECORD_AUDIO permission, and internal game audio uses Android's MediaProjection playback capture when permitted by the game.\n\n" +
            "Privacy & Security Guarantee:\n" +
            "• SolStream Studio declares isAccessibilityTool=\"false\", canRetrieveWindowContent=\"false\", and canPerformGestures=\"false\", and subscribes to zero accessibility events.\n" +
            "• It CANNOT inspect, read, or collect screen text, passwords, messages, or personal data, and CANNOT perform automated taps or gestures.\n" +
            "• No information from the AccessibilityService is ever accessed, collected, used, logged, stored, or shared off your device; all streams go directly to your own configured RTMP/RTMPS server.\n" +
            "• You may decline or disable this service at any time in Android Settings and continue streaming without the floating dock."

        val builder = AlertDialog.Builder(activity)
            .setTitle("Assistive Floating Broadcast Dock Disclosure")
            .setMessage(msg)
            .setPositiveButton("Accept & Open Settings") { _, _ ->
                onAcceptOpenSettings()
            }
            .setNeutralButton("App Info (Battery/Perms)") { _, _ ->
                onOpenAppInfoRestricted()
            }

        if (allowSkipToStream) {
            builder.setNegativeButton("No Thanks (Stream Without Overlay)") { _, _ ->
                onSkipToStream()
            }
        } else {
            builder.setNegativeButton("No Thanks (Continue Without Dock)", null)
        }
        builder.show()
    }

    fun showAllBrandSetupGuide(
        activity: Activity,
        onOpenBatteryUnrestricted: () -> Unit,
        onOpenAccessibilityDisclosure: () -> Unit
    ) {
        val mfr = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        val detectedBrandTip = when {
            mfr.contains("samsung") ->
                "★ DETECTED PHONE: SAMSUNG ONE UI (${Build.MODEL})\n" +
                    "• Memory Exclusion (Prevents 2–3h Kills): Settings → Device Care → Memory → Excluded apps → add BOTH SolStream Studio and your game.\n" +
                    "• RAM Plus: Keep Device Care → Memory → RAM Plus OFF on 8 GB phones to prevent background disk-swap freezes.\n" +
                    "• Game Booster: Plug in your 25W+ PPS charger BEFORE opening your game and enable 'Pause USB PD charging when gaming' for cooler sessions."
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") ->
                "★ DETECTED PHONE: XIAOMI / REDMI / POCO (HyperOS / MIUI)\n" +
                    "• Background Lock: Set Battery Saver to 'No restrictions', enable Autostart, and lock SolStream Studio in Recents."
            mfr.contains("vivo") || mfr.contains("iqoo") ->
                "★ DETECTED PHONE: VIVO / iQOO (FuntouchOS / OriginOS)\n" +
                    "• Q1/Q2 Chip Tip: In Ultra Game Mode, keep 'Game Frame Interpolation' OFF (use Native 90/120 FPS) while streaming.\n" +
                    "• Background Lock: Enable 'High Background Power Consumption' and lock SolStream in Recents."
            mfr.contains("oneplus") || mfr.contains("realme") || mfr.contains("oppo") ->
                "★ DETECTED PHONE: ONEPLUS / REALME / OPPO (OxygenOS / ColorOS / Realme UI)\n" +
                    "• Battery Lock: App Info → Battery Usage → turn ON 'Allow background activity' and lock SolStream in Recents.\n" +
                    "• HyperBoost: Keep Balanced thermal mode for 3+ hour streams."
            mfr.contains("motorola") || mfr.contains("moto") ->
                "★ DETECTED PHONE: MOTOROLA (${Build.MODEL})\n" +
                    "• Battery Lock: App Info → Battery → Unrestricted, disable RAM Boost / Adaptive Battery throttling, and lock SolStream in Recents."
            mfr.contains("nothing") || mfr.contains("cmf") ->
                "★ DETECTED PHONE: NOTHING / CMF (${Build.MODEL})\n" +
                    "• Battery Lock: App Info → Battery → Unrestricted and keep RAM Booster OFF for steady marathon broadcasts."
            else ->
                "★ DETECTED PHONE: ${Build.MANUFACTURER.uppercase(Locale.US)} ${Build.MODEL}\n" +
                    "• Set Battery to 'Unrestricted' in App Info so Android never pauses your background broadcast."
        }

        val msg = "$detectedBrandTip\n\n" +
            "1. LONG-STREAM BATTERY PROTECTION (Zero Extra Permissions):\n" +
            "• Tap 'Battery / App Info' below → Battery → select 'Unrestricted'.\n" +
            "• Capture Tip: Pick 'Entire Screen' in Android's capture dialog if you want your broadcast to survive game crashes/restarts.\n\n" +
            "2. ENABLE ASSISTIVE FLOATING BROADCAST DOCK:\n" +
            "• Tap 'Step 3: Accessibility' below → Accept disclosure → switch SolStream Studio ON in 1 tap to display the floating in-game control pill.\n\n" +
            "3. EARPHONES, WIRED & USB-C MICS (SolLuxe™ 3.0 Pure 4×3 Matrix):\n" +
            "• Bluetooth Earphones stay in 100% HD Stereo (A2DP) for footsteps while SolStream captures your phone's 48 kHz studio mic.\n" +
            "• Plugging in a Wired 3.5mm or USB-C mic auto-switches from Far-Field to Close-Talk tuning and forces hardware Speaker AEC OFF."

        AlertDialog.Builder(activity)
            .setTitle("🛡️ All-Brand Anti-Kill & Setup Guide")
            .setMessage(msg)
            .setPositiveButton("Battery / App Info") { _, _ ->
                onOpenBatteryUnrestricted()
            }
            .setNeutralButton("Step 3: Accessibility") { _, _ ->
                onOpenAccessibilityDisclosure()
            }
            .setNegativeButton("Got It", null)
            .show()
    }

    fun showSavedClipsDialog(
        activity: Activity,
        onClipsCleared: () -> Unit
    ) {
        val summary = DiagnosticsLogger.buildSavedClipsPlainEnglishSummary(activity)
        val clipCount = DiagnosticsLogger.getSavedClipsList(activity).size

        val tv = TextView(activity).apply {
            text = summary
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(tv)
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle("★ Saved Stream Clips & AI Highlights ($clipCount)")
            .setView(scroll)
            .setPositiveButton("Copy Clip Times") { _, _ ->
                copyPlainTextToClipboard(activity, "SolStream Saved Clips", summary)
                Toast.makeText(activity, "★ Saved Clip Timestamps copied to clipboard!", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Close", null)

        if (clipCount > 0) {
            builder.setNeutralButton("Clear Clips") { _, _ ->
                DiagnosticsLogger.clearSavedClips(activity)
                onClipsCleared()
                Toast.makeText(activity, "Saved clip list cleared.", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    fun showDiagnosticsDialog(
        activity: Activity,
        showingArchived: Boolean = false,
        onHistoryOrClipsChanged: () -> Unit
    ) {
        val archiveList = SolStreamService.loadLocalReportArchive(activity)
        val archivedCount = archiveList.size
        val reportText = if (showingArchived) {
            if (archiveList.isEmpty()) {
                "No past session reports archived yet. Complete a live stream or benchmark session first."
            } else {
                archiveList.mapIndexed { idx, (hdr, body) ->
                    "=== SAVED SESSION #${idx + 1}: $hdr ===\n$body"
                }.joinToString("\n\n--------------------------------------------\n\n")
            }
        } else {
            DiagnosticsLogger.buildShareableReport(activity)
        }
        val hasCheckpoint = !showingArchived &&
            !SolStreamService.isBroadcastLive &&
            DiagnosticsLogger.hasUnfinishedLiveCheckpoint(activity)
        val checkpointHint = if (hasCheckpoint) " • Recovered 60s" else ""
        val dialogTitle = if (showingArchived) {
            "Archived Past Reports ($archivedCount Saved)"
        } else {
            "Current Session Report (History: $archivedCount$checkpointHint)"
        }
        val clipCount = DiagnosticsLogger.getSavedClipsList(activity).size

        val tv = TextView(activity).apply {
            text = reportText
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(tv)
        }

        val negLabel = when {
            !showingArchived && archivedCount > 0 -> "Past History ($archivedCount)"
            showingArchived && archivedCount > 0 -> "Delete History"
            hasCheckpoint -> "Clear 60s"
            else -> "Close"
        }

        AlertDialog.Builder(activity)
            .setTitle(dialogTitle)
            .setView(scroll)
            .setPositiveButton("Copy Report") { _, _ ->
                copyPlainTextToClipboard(activity, "SolStream Report", reportText)
                Toast.makeText(activity, "Report copied! Safe to paste anywhere.", Toast.LENGTH_LONG).show()
            }
            .setNeutralButton(
                if (showingArchived) "Current Report" else "★ View Saved Clips ($clipCount)"
            ) { _, _ ->
                if (showingArchived) {
                    showDiagnosticsDialog(activity, showingArchived = false, onHistoryOrClipsChanged = onHistoryOrClipsChanged)
                } else {
                    showSavedClipsDialog(activity, onClipsCleared = onHistoryOrClipsChanged)
                }
            }
            .setNegativeButton(negLabel) { _, _ ->
                when {
                    !showingArchived && archivedCount > 0 -> {
                        showDiagnosticsDialog(activity, showingArchived = true, onHistoryOrClipsChanged = onHistoryOrClipsChanged)
                    }
                    showingArchived && archivedCount > 0 -> {
                        SolStreamService.clearLocalReportArchive(activity)
                        DiagnosticsLogger.clearLiveCheckpoint(activity)
                        onHistoryOrClipsChanged()
                        Toast.makeText(activity, "Archived session history deleted.", Toast.LENGTH_SHORT).show()
                    }
                    hasCheckpoint -> {
                        DiagnosticsLogger.clearLiveCheckpoint(activity)
                        onHistoryOrClipsChanged()
                        Toast.makeText(activity, "Recovered 60s checkpoint cleared.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    // === 5-METRIC PRO NETWORK ANALYZER (DESTINATION-AWARE) ===
    private fun parseIngestHostPort(rawUrl: String): Triple<Boolean, String, Int> {
        val clean = KeystoreVault.normalizeIngestUrl(rawUrl)
        return try {
            val uri = URI(clean)
            val scheme = (uri.scheme ?: "rtmps").lowercase(Locale.US)
            val isTls = scheme == "rtmps"
            val host = uri.host?.takeIf { it.isNotBlank() } ?: "a.rtmps.youtube.com"
            val port = if (uri.port > 0) uri.port else if (isTls) 443 else 1935
            Triple(isTls, host, port)
        } catch (_: Exception) {
            Triple(true, "a.rtmps.youtube.com", 443)
        }
    }

    private fun measureSingleTcpRttMs(addr: InetSocketAddress, timeoutMs: Int = 3000): Long {
        val sock = Socket()
        return try {
            sock.tcpNoDelay = true
            val t0 = System.nanoTime()
            sock.connect(addr, timeoutMs)
            max(1L, (System.nanoTime() - t0) / 1_000_000L)
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    fun runRtmpsNetworkCheck(
        activity: Activity,
        rawIngestUrl: String,
        settings: StreamSettings,
        onStateUpdate: (isRunning: Boolean, statusText: String) -> Unit
    ) {
        if (SolStreamService.isBroadcastLive) {
            Toast.makeText(
                activity,
                "Speed test is locked while streaming live so packets never compete with your stream!",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!netTestBusy.compareAndSet(false, true)) {
            Toast.makeText(activity, "Network analyzer already running...", Toast.LENGTH_SHORT).show()
            return
        }

        val (isTls, host, port) = parseIngestHostPort(rawIngestUrl.ifBlank { KeystoreVault.DEFAULT_YOUTUBE_RTMPS })
        val isTwitchLimited = KeystoreVault.isTwitchLimited(settings)
        val isKickLimited = KeystoreVault.isKickLimited(settings)
        onStateUpdate(true, "Step 1/4: Verifying DNS & ${if (isTls) "TLS" else "TCP"} handshake to $host:$port...")

        Thread({
            try {
                val dnsStartNs = System.nanoTime()
                val resolvedIp = InetAddress.getByName(host)
                val dnsMs = max(1L, (System.nanoTime() - dnsStartNs) / 1_000_000L)
                val targetAddr = InetSocketAddress(resolvedIp, port)

                var tlsInfo = "Plain RTMP"
                if (isTls) {
                    val rawSock = Socket()
                    var sslSock: SSLSocket? = null
                    try {
                        val t0 = System.nanoTime()
                        rawSock.connect(targetAddr, 3500)
                        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                        val createdSsl = factory.createSocket(rawSock, host, port, true) as SSLSocket
                        sslSock = createdSsl
                        val params = createdSsl.sslParameters
                        params.endpointIdentificationAlgorithm = "HTTPS"
                        createdSsl.sslParameters = params
                        createdSsl.soTimeout = 4500
                        createdSsl.startHandshake()
                        val hsMs = max(1L, (System.nanoTime() - t0) / 1_000_000L)
                        tlsInfo = "${createdSsl.session.protocol} (${hsMs}ms)"
                    } finally {
                        try { sslSock?.close() } catch (_: Exception) {}
                        try { rawSock.close() } catch (_: Exception) {}
                    }
                }

                val idleSamples = mutableListOf<Long>()
                repeat(4) {
                    idleSamples.add(measureSingleTcpRttMs(targetAddr, 3000))
                }
                val idleAvgMs = idleSamples.average().roundToInt().toLong().coerceAtLeast(1L)
                val idleJitterMs = (idleSamples.maxOrNull() ?: idleAvgMs) - (idleSamples.minOrNull() ?: idleAvgMs)

                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onStateUpdate(
                            true,
                            "Step 2/4: Ingest TCP Connect RTT ${idleAvgMs}ms (Jitter ${idleJitterMs}ms) — measuring Download Mbps..."
                        )
                    }
                }

                var downloadMbps = -1.0
                var downConn: HttpsURLConnection? = null
                try {
                    val downBytesTarget = 2_500_000
                    downConn = (URL("https://speed.cloudflare.com/__down?bytes=$downBytesTarget").openConnection() as HttpsURLConnection).apply {
                        requestMethod = "GET"
                        useCaches = false
                        connectTimeout = 4000
                        readTimeout = 7000
                    }
                    val downStartNs = System.nanoTime()
                    var totalRead = 0L
                    val buf = ByteArray(32 * 1024)
                    downConn.inputStream.use { ins ->
                        while (true) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            totalRead += r
                        }
                    }
                    val downSec = max(0.05, (System.nanoTime() - downStartNs) / 1_000_000_000.0)
                    if (totalRead > 100_000L) {
                        downloadMbps = (totalRead * 8.0) / (downSec * 1_000_000.0)
                    }
                } catch (_: Exception) {
                } finally {
                    try { downConn?.disconnect() } catch (_: Exception) {}
                }

                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        val dlTag = if (downloadMbps > 0) String.format(Locale.US, "%.1f Mbps", downloadMbps) else "N/A"
                        onStateUpdate(
                            true,
                            "Step 3/4: Download $dlTag — testing Sustained Upload Mbps & Router Bufferbloat..."
                        )
                    }
                }

                var uploadMbps = -1.0
                val loadedRttMs = AtomicLong(-1L)
                val probeDone = AtomicBoolean(false)

                val loadedPingThread = Thread({
                    val loadedList = mutableListOf<Long>()
                    try {
                        Thread.sleep(220)
                        while (!probeDone.get() && loadedList.size < 3) {
                            loadedList.add(measureSingleTcpRttMs(targetAddr, 2500))
                            Thread.sleep(200)
                        }
                    } catch (_: Exception) {
                    }
                    if (loadedList.isNotEmpty()) {
                        loadedRttMs.set(loadedList.average().roundToInt().toLong().coerceAtLeast(1L))
                    }
                }, "SolBloatPing")

                var upConn: HttpsURLConnection? = null
                try {
                    val totalBytes = 2 * 1024 * 1024
                    val chunk = ByteArray(16 * 1024) { 0x5A.toByte() }
                    upConn = (URL("https://speed.cloudflare.com/__up").openConnection() as HttpsURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        useCaches = false
                        connectTimeout = 4000
                        readTimeout = 8000
                        setRequestProperty("Content-Type", "application/octet-stream")
                        setFixedLengthStreamingMode(totalBytes)
                    }
                    loadedPingThread.start()
                    val upStartNs = System.nanoTime()
                    upConn.outputStream.use { os ->
                        var sent = 0
                        while (sent < totalBytes) {
                            val toWrite = if (totalBytes - sent < chunk.size) totalBytes - sent else chunk.size
                            os.write(chunk, 0, toWrite)
                            sent += toWrite
                        }
                        os.flush()
                    }
                    val code = upConn.responseCode
                    val upSec = max(0.05, (System.nanoTime() - upStartNs) / 1_000_000_000.0)
                    if (code in 200..299) {
                        uploadMbps = (totalBytes * 8.0) / (upSec * 1_000_000.0)
                    }
                } catch (_: Exception) {
                } finally {
                    probeDone.set(true)
                    try { loadedPingThread.join(1200) } catch (_: Exception) {}
                    try { upConn?.disconnect() } catch (_: Exception) {}
                }

                val measuredLoadedRttMs = loadedRttMs.get()
                val bloatDeltaMs = if (measuredLoadedRttMs > 0L) max(0L, measuredLoadedRttMs - idleAvgMs) else -1L
                val bloatGrade = when {
                    bloatDeltaMs < 0L -> "N/A"
                    bloatDeltaMs <= 15L -> "+${bloatDeltaMs}ms (Grade A+ Zero Bufferbloat)"
                    bloatDeltaMs <= 45L -> "+${bloatDeltaMs}ms (Grade B Mild)"
                    else -> "+${bloatDeltaMs}ms (⚠️ Router Bufferbloat — Keep ABR ON)"
                }

                val rawSafeMbps = if (uploadMbps > 0.0) (uploadMbps * 0.60).roundToInt().coerceIn(1, 50) else 16
                val platformCappedMbps = when {
                    isTwitchLimited -> min(rawSafeMbps, 6)
                    isKickLimited -> min(rawSafeMbps, 8)
                    else -> min(rawSafeMbps, 24)
                }

                val advice = when {
                    isTwitchLimited ->
                        "Twitch Limit Active: Safe up to $platformCappedMbps Mbps (1080p60 H.264 CBR • 6 Mbps Twitch Cap)."
                    isKickLimited ->
                        "Kick Limit Active: Safe up to $platformCappedMbps Mbps (1080p60 H.264 CBR • 8 Mbps Kick Cap)."
                    uploadMbps > 0.0 && uploadMbps < 6.0 ->
                        "Low Upload: Use 720p/480p HEVC @ ${platformCappedMbps} Mbps + Ping Guard ABR ON."
                    settings.isVertical && uploadMbps >= 14.0 ->
                        "Shorts 9:16 Sweet Spot: 8–10 Mbps HEVC (1080×1920@60) or up to $platformCappedMbps Mbps with ABR ON."
                    uploadMbps >= 24.0 && bloatDeltaMs in 0..35 ->
                        "Grade A+ Fiber! Safe for 18–24 Mbps 1440p60 HEVC (Single) or 16M + 8M (Dual Companion)."
                    else ->
                        "Recommended Safe Stream Bitrate: Up to $platformCappedMbps Mbps with Ping Guard ABR ON."
                }

                val summary = buildString {
                    val dlStr = if (downloadMbps > 0.0) String.format(Locale.US, "%.1f Mbps", downloadMbps) else "N/A"
                    val ulStr = if (uploadMbps > 0.0) String.format(Locale.US, "%.1f Mbps", uploadMbps) else "N/A"
                    append("Download: $dlStr | Upload: $ulStr | TCP Connect RTT: ${idleAvgMs}ms (Jitter ${idleJitterMs}ms)\n")
                    append("TLS: $tlsInfo (DNS ${dnsMs}ms) | Bufferbloat: $bloatGrade\n")
                    append("-> $advice")
                }

                DiagnosticsLogger.log("NET_CHECK", summary.replace('\n', ' '))
                netTestBusy.set(false)
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onStateUpdate(false, summary)
                    }
                }
            } catch (t: Throwable) {
                netTestBusy.set(false)
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onStateUpdate(
                            false,
                            "Ingest check failed (${t.javaClass.simpleName}: ${t.message ?: "check internet"}). Verify URL & 5GHz Wi-Fi."
                        )
                    }
                }
            }
        }, "SolNetProbe").start()
    }

    private fun makeGuideCard(
        context: Context,
        badgeText: String,
        titleText: String,
        bodyContent: String,
        accentHex: String
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(context, "#0B1324", accentHex)
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 10) }

            val badge = TextView(context).apply {
                text = badgeText
                setTextColor(Color.parseColor(accentHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
            }
            val title = TextView(context).apply {
                text = titleText
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(context, 2), 0, dp(context, 5))
            }
            val body = TextView(context).apply {
                text = bodyContent
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f)
                setLineSpacing(dp(context, 2).toFloat(), 1.0f)
                setTextIsSelectable(true)
            }
            addView(badge)
            addView(title)
            addView(body)
        }
    }

    private fun makeDialogButton(context: Context, label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            background = roundedDrawable(context, bgHex, "#00E5FF")
            setPadding(dp(context, 10), dp(context, 7), dp(context, 10), dp(context, 7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 8) }
            setOnClickListener { onClick() }
        }
    }

    private fun cardDrawable(context: Context, fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(context, 14).toFloat()
            setStroke(dp(context, 1), Color.parseColor(strokeHex))
        }

    private fun roundedDrawable(context: Context, fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(context, 9).toFloat()
            setStroke(dp(context, 1), Color.parseColor(strokeHex))
        }

    private fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}

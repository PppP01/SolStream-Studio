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
import android.content.ContentValues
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
import android.os.Environment
import android.os.PersistableBundle
import android.provider.MediaStore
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
import com.solgaming.solstreamstudio.CodecCapabilityProbe
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.KeystoreVault
import com.solgaming.solstreamstudio.SolStreamService
import com.solgaming.solstreamstudio.SolVideoPipeline
import com.solgaming.solstreamstudio.StreamSettings
import com.solgaming.solstreamstudio.diagnostics.SolSessionReportManager
import com.solgaming.solstreamstudio.recorder.SolHudAndQrRenderer
import com.solgaming.solstreamstudio.security.SolSecurityShield
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Modular dashboard dialogs (v1.7.1): visual user guide cards, YouTube Shorts 9:16 Safe-Zone Previewer,
 * Accessibility prominent disclosure, 20-Session Selectable Executive Report Viewer with zero-permission
 * MediaStore.Downloads .txt Export, SolShield™ Local Console, Saved Clips viewer, and 5-Metric Network Analyzer.
 */
object DashboardDialogs {

    const val PRIVACY_POLICY_URL =
        "https://pppp01.github.io/SolStream-Studio-Releases/PRIVACY_POLICY.html"

    // Safe ceiling below Android's 1 MB shared Binder IPC transaction limit (prevents TransactionTooLargeException)
    internal const val MAX_SAFE_CLIPBOARD_CHARS = 380_000
    // Gboard / Samsung Keyboard clipboard toolbar chips silently truncate pastes near ~20k characters
    internal const val KEYBOARD_CHIP_WARN_CHARS = 18_000

    private val netTestBusy = AtomicBoolean(false)

    val isNetworkTestRunning: Boolean
        get() = netTestBusy.get()

    internal fun buildPlayStoreListingUrls(packageName: String): Pair<String, String> {
        val cleanPkg = packageName.trim().ifBlank { "com.solgaming.solstreamstudio" }
        return "market://details?id=$cleanPkg" to "https://play.google.com/store/apps/details?id=$cleanPkg"
    }

    internal fun truncateForClipboardSafely(
        text: String,
        maxChars: Int = MAX_SAFE_CLIPBOARD_CHARS
    ): String {
        val safeMax = max(1024, maxChars)
        if (text.length <= safeMax) return text
        val footer = "\n\n... [Truncated to stay within Android clipboard IPC limit — use Export .txt for full archive]"
        val keepLen = max(256, safeMax - footer.length)
        return text.substring(0, keepLen) + footer
    }

    internal fun buildExportReportFileName(
        prefix: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone? = null
    ): String {
        val cleanPrefix = prefix.trim()
            .replace(Regex("[^A-Za-z0-9_-]+"), "_")
            .trim('_')
            .ifBlank { "SolStream_Report" }
            .take(40)
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            this.timeZone = timeZone ?: TimeZone.getDefault()
        }
        return "${cleanPrefix}_${fmt.format(Date(nowMs))}.txt"
    }

    /**
     * Exports complete session report text to Downloads/SolStream/ using zero-permission
     * MediaStore.Downloads (Android 10+ / API 29+) with atomic IS_PENDING commit.
     * Bypasses keyboard clipboard suggestion-bar truncation completely.
     */
    fun exportReportTextToDownloads(
        context: Context,
        filePrefix: String,
        content: String
    ): Result<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result.failure(UnsupportedOperationException("Downloads export requires Android 10+."))
        }
        val appCtx = context.applicationContext ?: context
        val resolver = appCtx.contentResolver
        val fileName = buildExportReportFileName(filePrefix)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SolStream")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        var insertedUri: Uri? = null
        return try {
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return Result.failure(IllegalStateException("Could not create file in Downloads/SolStream."))
            insertedUri = uri
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IllegalStateException("Could not open output stream for export.")

            val commitValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, commitValues, null, null)
            Result.success(fileName)
        } catch (t: Throwable) {
            insertedUri?.let { orphan ->
                try { resolver.delete(orphan, null, null) } catch (_: Exception) {}
            }
            Result.failure(t)
        }
    }

    private fun runExportReportAsync(
        activity: Activity,
        filePrefix: String,
        content: String
    ) {
        val appCtx = activity.applicationContext
        Thread({
            val res = exportReportTextToDownloads(appCtx, filePrefix, content)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    res.onSuccess { savedName ->
                        Toast.makeText(
                            activity,
                            "Saved full report to Downloads/SolStream/$savedName",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            activity,
                            "Export failed (${err.message ?: err.javaClass.simpleName}).",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }, "SolReportExportIo").apply {
            isDaemon = true
            start()
        }
    }

    internal fun formatStorageAwareSamsungTip(storageFreePercent: Int, storageFreeGb: Float): String {
        return if (storageFreePercent in 1 until CodecCapabilityProbe.LOW_STORAGE_WARN_PERCENT) {
            String.format(
                Locale.US,
                "Samsung Low-Storage Alert (%.1f GB / %d%% free): Storage >85%% full slows UFS flash & triggers One UI LMKD kills! Free space below 85%%, keep RAM Plus OFF, and add SolStream + game to Device Care → Memory → Excluded apps.",
                storageFreeGb,
                storageFreePercent
            )
        } else {
            "Samsung Tip: Set Battery → Unrestricted, add SolStream & your game to Device Care → Memory → Excluded apps, keep RAM Plus OFF, and keep internal storage <85% full."
        }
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
            val safeText = truncateForClipboardSafely(text)
            val appCtx = context.applicationContext ?: context
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(label, safeText)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
                    }
                } catch (_: Throwable) {
                }
            }
            cm.setPrimaryClip(clip)
        } catch (_: Throwable) {
        }
    }

    fun buildBrandAntiKillOneLiner(
        storageFreePercent: Int = 100,
        storageFreeGb: Float = -1f
    ): String {
        val mfr = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        val lowStorage = storageFreePercent in 1 until CodecCapabilityProbe.LOW_STORAGE_WARN_PERCENT
        if (mfr.contains("samsung")) {
            return formatStorageAwareSamsungTip(storageFreePercent, max(0f, storageFreeGb))
        }
        val storageSuffix = if (lowStorage) {
            " Also free internal storage (${storageFreePercent}% free — keep <85% used for smooth UFS & RAM)."
        } else {
            ""
        }
        return when {
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") ->
                "HyperOS/MIUI Tip: Set Battery → No restrictions, enable Autostart, and lock SolStream in Recents.$storageSuffix"
            mfr.contains("oneplus") || mfr.contains("oppo") || mfr.contains("realme") ->
                "ColorOS/OxygenOS Tip: Turn ON Allow Background Activity and lock SolStream in Recents.$storageSuffix"
            mfr.contains("vivo") || mfr.contains("iqoo") ->
                "Vivo/iQOO Tip: Allow High Background Power Consumption, lock in Recents, and keep Game Frame Interpolation OFF.$storageSuffix"
            mfr.contains("motorola") || mfr.contains("moto") ->
                "Motorola Tip: Set Battery → Unrestricted, disable RAM Boost / Adaptive Battery throttling, and lock SolStream in Recents.$storageSuffix"
            mfr.contains("nothing") || mfr.contains("cmf") ->
                "Nothing/CMF Tip: Set Battery → Unrestricted in App Info and keep RAM Booster OFF for smoother marathon streams.$storageSuffix"
            else ->
                "Android Tip: Set Battery → Unrestricted in App Info so Android never cuts long broadcasts.$storageSuffix"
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
     * In-App 9:16 YouTube Shorts Safe-Zone Visual Previewer (SolShorts™ Studio).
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

            bgPaint.color = when (settings.shortsBackdropMode.uppercase(Locale.US)) {
                "DARK" -> Color.parseColor("#070B14")
                "POSTER" -> Color.parseColor("#1A1330")
                else -> Color.parseColor("#0F1A2E")
            }
            tmpRect.set(0f, 0f, w, h)
            canvas.drawRect(tmpRect, bgPaint)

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

    /**
     * Local Step-by-Step SolShield™ Tactical Console Dialog:
     * Displays self-only integrity, TLS proxy, and concurrent mic telemetry with 1-tap Re-Scan & Copy.
     */
    fun showSolShieldConsoleDialog(activity: Activity) {
        val initialReport = SolSecurityShield.lastThreatReport
        val statusTv = TextView(activity).apply {
            text = initialReport.formatTacticalConsoleText()
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            setTextIsSelectable(true)
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(statusTv)
        }

        fun runAsyncScan() {
            statusTv.text = "Running SolShield™ self-integrity, /proc/self/maps, APK SHA-256 & proxy scan..."
            val appCtx = activity.applicationContext
            Thread({
                val fresh = SolSecurityShield.runSelfIntegrityCheck(appCtx)
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        statusTv.text = fresh.formatTacticalConsoleText()
                    }
                }
            }, "SolShieldUiScan").apply {
                isDaemon = true
                start()
            }
        }

        val btnRescan = makeDialogButton(activity, "🔍 Run Fresh Self-Integrity Scan", "#0D3652") {
            runAsyncScan()
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.setMargins(
                dp(activity, 14), dp(activity, 4), dp(activity, 14), dp(activity, 12)
            )
        }
        container.addView(btnRescan)

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(container)
        }

        AlertDialog.Builder(activity)
            .setTitle("🛡️ SolShield™ Tactical Integrity Console")
            .setView(scroll)
            .setPositiveButton("Copy Console") { _, _ ->
                copyPlainTextToClipboard(activity, "SolShield Console", statusTv.text.toString())
                Toast.makeText(activity, "SolShield™ status copied to clipboard.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()

        runAsyncScan()
    }

    fun showPlainEnglishGlossaryDialog(
        activity: Activity,
        appVersionName: String,
        onOpenBatteryUnrestricted: () -> Unit
    ) {
        val storage = CodecCapabilityProbe.readInternalStorageHealth(activity)
        val storageWarnLine = storage.warningBannerOrNull()?.let { "\n$it\n" } ?: ""
        val mfr = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        val detectedAntiKillBlock = when {
            mfr.contains("samsung") ->
                "★ YOUR DEVICE: SAMSUNG (${Build.MODEL})$storageWarnLine\n" +
                    "1. App Info → Battery → Unrestricted.\n" +
                    "2. Device Care → Memory → Excluded apps → add BOTH SolStream Studio and your game.\n" +
                    "3. Device Care → Memory → RAM Plus → OFF AND keep internal storage <85% full (>15% free prevents UFS write-stall & One UI LMKD kills on 8 GB phones).\n" +
                    "4. Game Booster → Plug in your 25W+ PPS charger BEFORE opening your game and enable 'Pause USB PD charging when gaming' for cooler sessions."
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") ->
                "★ YOUR DEVICE: XIAOMI / POCO / REDMI (${Build.MODEL})$storageWarnLine\n" +
                    "1. App Info → Battery Saver → No restrictions.\n" +
                    "2. Enable Autostart, lock SolStream Studio in Recents, and keep internal storage <85% full."
            mfr.contains("vivo") || mfr.contains("iqoo") ->
                "★ YOUR DEVICE: VIVO / iQOO (${Build.MODEL})$storageWarnLine\n" +
                    "1. Enable High Background Power Consumption & lock SolStream in Recents.\n" +
                    "2. Ultra Game Mode: Keep 'Game Frame Interpolation' OFF (use Native 90/120 FPS) for smooth 60 FPS capture."
            mfr.contains("oneplus") || mfr.contains("oppo") || mfr.contains("realme") ->
                "★ YOUR DEVICE: ONEPLUS / OPPO / REALME (${Build.MODEL})$storageWarnLine\n" +
                    "1. App Info → Battery Usage → turn ON 'Allow background activity'.\n" +
                    "2. Lock SolStream Studio in Recents so memory cleaner skips it."
            mfr.contains("motorola") || mfr.contains("moto") ->
                "★ YOUR DEVICE: MOTOROLA (${Build.MODEL})$storageWarnLine\n" +
                    "1. App Info → Battery → Unrestricted.\n" +
                    "2. Disable RAM Boost / Adaptive Battery throttling and lock SolStream in Recents."
            mfr.contains("nothing") || mfr.contains("cmf") ->
                "★ YOUR DEVICE: NOTHING / CMF (${Build.MODEL})$storageWarnLine\n" +
                    "1. App Info → Battery → Unrestricted.\n" +
                    "2. Keep RAM Booster OFF so games & broadcast buffers stay in fast physical RAM."
            else ->
                "★ YOUR DEVICE: ${Build.MANUFACTURER.uppercase(Locale.US)} ${Build.MODEL}$storageWarnLine\n" +
                    "1. App Info → Battery → Unrestricted and keep internal storage <85% full (keeps 3+ hour streams uninterrupted)."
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
                bodyContent = "1. Paste your YouTube, Twitch, or Kick Stream Key in Card 2 (AES-256 Hardware Keystore + optional Fingerprint/PIN Vault Lock + strict system-CA TLS).\n" +
                    "2. Pick your Device Tier (Card 0), One-Tap Studio Profile (Card 2), and Gender Voice Profile (Card 4) — HPF, cinema grading, bitrate, and platform limits auto-sync.\n" +
                    "3. Tap GO LIVE. In YouTube Studio, keep 'Turn on manual settings' OFF so one key works for both 16:9 and 9:16 Shorts. (Internal game audio capture depends on each game permitting Android AudioPlaybackCapture.)",
                accentHex = "#00E5FF"
            )
        )

        guideContainer.addView(
            makeGuideCard(
                context = activity,
                badgeText = "CARD 2 • SOLLUXE™ 3.2 PURE AUDIO + SOLSYNC™",
                titleText = "Studio Voice, SolPocket™ & -14 LUFS Master",
                bodyContent = "• SOL_LUXE 3.2: Full 6-stage 48 kHz float condenser chain — phase-aligned C RNNoise (with soft Lv3 anti-chop floor), Dual-Band Breath Suppressor, Auto 16 kHz Harmonic Air Restorer (hot-switches live in 0 ms when CODM locks mic HAL to 16 kHz), 4×3 EQ, level-synced De-Esser & smooth leveling.\n" +
                    "• Game & Master Mix: Center-locked Cinema 3D Wide + side-weighted Footstep Focus (keeps teammates & narrators natural), user-scaled SolPocket™ vocal ducking, silence-gated SolLUFS™ (-14.0 LUFS), and post-mix SolSync™ PLL (±1–12 ms sync across 4+ hour streams).\n" +
                    "• Bluetooth Earphones stay in HD Stereo (A2DP) for footsteps while SolStream captures your phone's 48 kHz studio mic.",
                accentHex = "#8B5CF6"
            )
        )

        val antiKillCard = makeGuideCard(
            context = activity,
            badgeText = "CARD 3 • PREVENT 3-HOUR STREAM CUTS & SOLBENCH™",
            titleText = "Anti-Kill, Over-Game Reconnect & 20-Session Reports",
            bodyContent = "$detectedAntiKillBlock\n\n" +
                "• Entire Screen vs. Single-App Capture: Choose 'Entire Screen' in Android's capture popup so your stream survives game crashes or restarts.\n" +
                "• Exact OS Kill Diagnostics (Android 11–18): Logs ApplicationExitInfo including Android 17/18 REASON_MEMORY_LIMITER and One UI <100 MB RSS LMKD detection, saves atomic 60s checkpoints, archives 20 selectable Executive Session Cards (with Avg/Peak GL & Audio DSP ms), and exports complete .txt reports straight to Downloads/SolStream/.\n" +
                "• SolBench™ & Ghost Touch-Through: Benchmark any app with optional 64×64 zero-GL FPS + 1% Low + Watts, or enable Ghost Touch-Through in the Floating Pill (restorable in 1 tap via notification) for 0% missed FPS taps.",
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
                badgeText = "CARD 4 • SOLCLARITY™ 3.0 (10-BIT 3D LUT), PID COOLING & SOLSHORTS™",
                titleText = "Zero-pow() L1 3D LUT, 6 Cinema Grades, SolPulse™ & SolEye™",
                bodyContent = "• SolClarity™ 3.0 (360p–4K • 30/60 FPS • 16:9 & 9:16 • SDR & 10-Bit HDR10): Bakes all active color filters ONCE on the CPU (~0.3 ms on filter tap) into a 16.0 KB 16×16×16 10-bit 3D LUT (GL_RGB10_A2 on ES 3.0; exact 256×16 strip on ES 2.0) — 1 single GPU cycle per pixel with ZERO runtime pow() calls in SDR.\n" +
                    "• 6 Custom Grades: Sol Cinema (IMAX/Dune), RRR Blockbuster (skin-protected gold & sapphire-teal), Anime Kanti (luminous glow + indigo shadows), Apsara Glow (clean portrait skin + silky highlights), Esports Clarity (dark-corner lift), plus stackable SolVivid™ 3.0, 5-Step Kelvin, Shadow+ & R2 Anti-Banding Dither.\n" +
                    "• Ultra-Cool Architecture: 1-tap Bilinear Loupes (-85.7% Loupe bandwidth), 10 Hz Cached Blur FBO, event-driven -2/+2 SolEye™ ROI, 4 Hz strided QP polling, and SolTempGuard™ 2.0 with a 43.8°C (30s) physical Cool Mode backstop.",
                accentHex = "#38BDF8"
            )
        )

        val privacyCard = makeGuideCard(
            context = activity,
            badgeText = "CARD 5 • SOLSHIELD™, PRIVACY POLICY & OPEN-SOURCE LICENSES",
            titleText = "Data Safety, Self-Integrity & Credits",
            bodyContent = "• Zero Developer Data Collection: All video/audio processing runs locally on-device and streams solely to your configured RTMP/RTMPS ingest. Zero developer servers, zero analytics, zero ads. Voluntary Cloudflare speed tests send standard network request metadata directly to Cloudflare; optional .txt report export saves locally to Downloads/SolStream/ via zero-permission MediaStore.Downloads.\n" +
                "• Hardware Keystore & SolShield™: Stream keys use Android Keystore AES-256-GCM with ephemeral ByteArray zeroing, optional on-device Biometric/PIN Vault Lock, HIDE_OVERLAY_WINDOWS tapjacking defense, strict system-CA TLS, and self-only process integrity checks (zero scanning of other apps). Saved reports are stored locally in internal storage (filesDir/sol_session_reports_v2.json).\n" +
                "• AccessibilityService Policy: Used optionally solely to display the assistive floating broadcast control dock over full-screen games (mic capture uses RECORD_AUDIO; call privacy mute [CALL_SHIELD] uses AudioManager mode). Strictly declares isAccessibilityTool=\"false\", canRetrieveWindowContent=\"false\", canPerformGestures=\"false\", and subscribes to zero accessibility events.\n\n" +
                "Open-Source Credits:\n" +
                "1. RootEncoder 2.8.2 (Pedro Sánchez / pedroSG94) — Apache-2.0\n" +
                "2. Xiph RNNoise v0.1.1 (Xiph.Org & Jean-Marc Valin) — BSD 3-Clause\n" +
                "3. AndroidX (Core, AppCompat, Biometric 1.4.0, ExifInterface), Material & Kotlin Coroutines — Apache-2.0",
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
        val msg = "SolStream Studio optionally uses the Android AccessibilityService API solely to display an assistive floating in-game broadcast control dock (TYPE_ACCESSIBILITY_OVERLAY) over full-screen games for one-tap microphone mute, Ghost Touch-Through, privacy blur shield, scene switching, overlay toggles, clean thumbnail capture, and clip markers.\n\n" +
            "Microphone, Call Shield & Audio Note:\n" +
            "• Microphone audio is captured separately via Android's standard RECORD_AUDIO permission, internal game audio uses MediaProjection playback capture when permitted by the game, and [CALL_SHIELD] auto-mute checks Android's standard AudioManager call mode (not Accessibility).\n\n" +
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
        val storage = CodecCapabilityProbe.readInternalStorageHealth(activity)
        val storageLine = storage.warningBannerOrNull()?.let { "\n• $it" } ?: ""
        val mfr = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        val detectedBrandTip = when {
            mfr.contains("samsung") ->
                "★ DETECTED PHONE: SAMSUNG ONE UI (${Build.MODEL})$storageLine\n" +
                    "• Memory Exclusion (Prevents 2–3h Kills): Settings → Device Care → Memory → Excluded apps → add BOTH SolStream Studio and your game.\n" +
                    "• RAM Plus & Storage: Keep Device Care → Memory → RAM Plus OFF AND keep internal storage <85% full (>15% free prevents background swap freezes & LMKD kills on 8 GB phones).\n" +
                    "• Game Booster: Plug in your 25W+ PPS charger BEFORE opening your game and enable 'Pause USB PD charging when gaming' for cooler sessions."
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") ->
                "★ DETECTED PHONE: XIAOMI / REDMI / POCO (HyperOS / MIUI)$storageLine\n" +
                    "• Background Lock: Set Battery Saver to 'No restrictions', enable Autostart, and lock SolStream Studio in Recents."
            mfr.contains("vivo") || mfr.contains("iqoo") ->
                "★ DETECTED PHONE: VIVO / iQOO (FuntouchOS / OriginOS)$storageLine\n" +
                    "• Q1/Q2 Chip Tip: In Ultra Game Mode, keep 'Game Frame Interpolation' OFF (use Native 90/120 FPS) while streaming.\n" +
                    "• Background Lock: Enable 'High Background Power Consumption' and lock SolStream in Recents."
            mfr.contains("oneplus") || mfr.contains("realme") || mfr.contains("oppo") ->
                "★ DETECTED PHONE: ONEPLUS / REALME / OPPO (OxygenOS / ColorOS / Realme UI)$storageLine\n" +
                    "• Battery Lock: App Info → Battery Usage → turn ON 'Allow background activity' and lock SolStream in Recents.\n" +
                    "• HyperBoost: Keep Balanced thermal mode for 3+ hour streams."
            mfr.contains("motorola") || mfr.contains("moto") ->
                "★ DETECTED PHONE: MOTOROLA (${Build.MODEL})$storageLine\n" +
                    "• Battery Lock: App Info → Battery → Unrestricted, disable RAM Boost / Adaptive Battery throttling, and lock SolStream in Recents."
            mfr.contains("nothing") || mfr.contains("cmf") ->
                "★ DETECTED PHONE: NOTHING / CMF (${Build.MODEL})$storageLine\n" +
                    "• Battery Lock: App Info → Battery → Unrestricted and keep RAM Booster OFF for steady marathon broadcasts."
            else ->
                "★ DETECTED PHONE: ${Build.MANUFACTURER.uppercase(Locale.US)} ${Build.MODEL}$storageLine\n" +
                    "• Set Battery to 'Unrestricted' in App Info so Android never pauses your background broadcast."
        }

        val msg = "$detectedBrandTip\n\n" +
            "1. LONG-STREAM BATTERY PROTECTION (Zero Extra Permissions):\n" +
            "• Tap 'Battery / App Info' below → Battery → select 'Unrestricted'.\n" +
            "• Capture Tip: Pick 'Entire Screen' in Android's capture dialog if you want your broadcast to survive game crashes/restarts.\n\n" +
            "2. ENABLE ASSISTIVE FLOATING BROADCAST DOCK:\n" +
            "• Tap 'Step 3: Accessibility' below → Accept disclosure → switch SolStream Studio ON in 1 tap to display the floating in-game control pill.\n\n" +
            "3. EARPHONES, WIRED & USB-C MICS (SolLuxe™ 3.2 Pure 4×3 Matrix):\n" +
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

    /**
     * 20-Session Selectable Executive Report Archive Picker
     * (Copy Single + Copy All 20 + 1-Tap Export .txt to Downloads/SolStream/ + Safe Confirm Delete).
     */
    fun showArchivedSessionPickerDialog(
        activity: Activity,
        onHistoryOrClipsChanged: () -> Unit
    ) {
        val reports = SolSessionReportManager.loadReports(activity)
        val count = reports.size
        if (count == 0) {
            AlertDialog.Builder(activity)
                .setTitle("Archived Session Reports (0 / ${SolSessionReportManager.MAX_ARCHIVED_REPORTS})")
                .setMessage("No past session reports archived yet. Complete a live stream or SolBench™ session first.")
                .setPositiveButton("Current Report") { _, _ ->
                    showDiagnosticsDialog(activity, showingArchived = false, onHistoryOrClipsChanged = onHistoryOrClipsChanged)
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
        }

        val hintTv = TextView(activity).apply {
            text = "Tap any session card to view/copy/export that single report, or export all $count complete reports as a .txt file (never truncated by Android keyboards)."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.6f)
            setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 6))
        }
        listContainer.addView(hintTv)

        val btnExportAll = makeDialogButton(
            activity,
            "💾 Export All ($count) to Downloads/SolStream (.txt)",
            "#0D3652"
        ) {
            val combined = SolSessionReportManager.formatAllReportsForCopy(reports)
            runExportReportAsync(activity, "SolStream_All_${count}_Sessions", combined)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.setMargins(0, 0, 0, dp(activity, 10))
        }
        listContainer.addView(btnExportAll)

        var pickerDialog: AlertDialog? = null
        for ((idx, item) in reports.withIndex()) {
            val previewLine = item.body.lineSequence()
                .firstOrNull {
                    it.startsWith("Health:", ignoreCase = true) ||
                        it.startsWith("Date & Time:", ignoreCase = true) ||
                        it.startsWith("OS Kill Verdict", ignoreCase = true)
                }
                ?.take(88)
                ?: "Tap to view full session report"

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = cardDrawable(activity, "#0B1324", if (idx == 0) "#00E5FF" else "#293B56")
                setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(activity, 8) }

                val title = TextView(activity).apply {
                    text = "#${idx + 1} • ${item.header}"
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val sub = TextView(activity).apply {
                    text = previewLine
                    setTextColor(Color.parseColor("#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.3f)
                    setPadding(0, dp(activity, 2), 0, 0)
                }
                addView(title)
                addView(sub)
                setOnClickListener {
                    pickerDialog?.dismiss()
                    showSingleArchivedReportDialog(activity, idx + 1, item, onHistoryOrClipsChanged)
                }
            }
            listContainer.addView(card)
        }

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(listContainer)
        }

        pickerDialog = AlertDialog.Builder(activity)
            .setTitle("Past Session Reports ($count / ${SolSessionReportManager.MAX_ARCHIVED_REPORTS})")
            .setView(scroll)
            .setPositiveButton("Copy All ($count)") { _, _ ->
                val combined = SolSessionReportManager.formatAllReportsForCopy(reports)
                copyPlainTextToClipboard(activity, "SolStream All $count Reports", combined)
                val toastMsg = if (combined.length > KEYBOARD_CHIP_WARN_CHARS) {
                    "All $count reports copied! Long-press → Paste (keyboard chip cuts >20k chars) or use Export .txt."
                } else {
                    "All $count session reports copied to clipboard!"
                }
                Toast.makeText(activity, toastMsg, Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("Current Report") { _, _ ->
                showDiagnosticsDialog(activity, showingArchived = false, onHistoryOrClipsChanged = onHistoryOrClipsChanged)
            }
            .setNegativeButton("Delete All") { _, _ ->
                AlertDialog.Builder(activity)
                    .setTitle("Delete All $count Archived Reports?")
                    .setMessage("This permanently removes all saved past session reports and clears any unfinished 60s checkpoint.")
                    .setPositiveButton("Delete All") { _, _ ->
                        SolStreamService.clearLocalReportArchive(activity)
                        DiagnosticsLogger.clearLiveCheckpoint(activity)
                        onHistoryOrClipsChanged()
                        Toast.makeText(activity, "Archived session history deleted.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .show()
    }

    private fun showSingleArchivedReportDialog(
        activity: Activity,
        displayNumber: Int,
        report: SolSessionReportManager.ArchivedReport,
        onHistoryOrClipsChanged: () -> Unit
    ) {
        val formatted = SolSessionReportManager.formatSingleReportForCopy(report)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
        }
        val btnExport = makeDialogButton(
            activity,
            "💾 Export Session #$displayNumber (.txt)",
            "#0D3652"
        ) {
            runExportReportAsync(activity, "SolStream_Session_$displayNumber", formatted)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.setMargins(
                dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 4)
            )
        }
        val tv = TextView(activity).apply {
            text = formatted
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 12))
            setTextIsSelectable(true)
        }
        container.addView(btnExport)
        container.addView(tv)

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(container)
        }
        AlertDialog.Builder(activity)
            .setTitle("Session #$displayNumber • ${report.header}")
            .setView(scroll)
            .setPositiveButton("Copy Single") { _, _ ->
                copyPlainTextToClipboard(activity, "SolStream Session #$displayNumber", formatted)
                Toast.makeText(activity, "Session #$displayNumber copied! Safe to paste anywhere.", Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("← All Sessions") { _, _ ->
                showArchivedSessionPickerDialog(activity, onHistoryOrClipsChanged)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    fun showDiagnosticsDialog(
        activity: Activity,
        showingArchived: Boolean = false,
        onHistoryOrClipsChanged: () -> Unit
    ) {
        if (showingArchived) {
            showArchivedSessionPickerDialog(activity, onHistoryOrClipsChanged)
            return
        }

        val archiveList = SolSessionReportManager.loadReports(activity)
        val archivedCount = archiveList.size
        val reportText = DiagnosticsLogger.buildShareableReport(activity)
        val hasCheckpoint = !SolStreamService.isBroadcastLive &&
            DiagnosticsLogger.hasUnfinishedLiveCheckpoint(activity)
        val checkpointHint = if (hasCheckpoint) " • Recovered 60s" else ""
        val dialogTitle = "Current Session Report (History: $archivedCount/${SolSessionReportManager.MAX_ARCHIVED_REPORTS}$checkpointHint)"
        val clipCount = DiagnosticsLogger.getSavedClipsList(activity).size

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
        }
        val btnExport = makeDialogButton(
            activity,
            "💾 Export Current Report to Downloads (.txt)",
            "#0D3652"
        ) {
            runExportReportAsync(activity, "SolStream_Current_Session", reportText)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.setMargins(
                dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 4)
            )
        }
        val tv = TextView(activity).apply {
            text = reportText
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 12))
            setTextIsSelectable(true)
        }
        container.addView(btnExport)
        container.addView(tv)

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(container)
        }

        val negLabel = when {
            archivedCount > 0 -> "Past History ($archivedCount)"
            hasCheckpoint -> "Clear 60s"
            else -> "Close"
        }

        AlertDialog.Builder(activity)
            .setTitle(dialogTitle)
            .setView(scroll)
            .setPositiveButton("Copy Report") { _, _ ->
                copyPlainTextToClipboard(activity, "SolStream Report", reportText)
                val toastMsg = if (reportText.length > KEYBOARD_CHIP_WARN_CHARS) {
                    "Report copied! Long-press → Paste (keyboard chip cuts >20k chars) or use Export .txt."
                } else {
                    "Report copied! Safe to paste anywhere."
                }
                Toast.makeText(activity, toastMsg, Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("★ Saved Clips ($clipCount)") { _, _ ->
                showSavedClipsDialog(activity, onClipsCleared = onHistoryOrClipsChanged)
            }
            .setNegativeButton(negLabel) { _, _ ->
                when {
                    archivedCount > 0 -> showArchivedSessionPickerDialog(activity, onHistoryOrClipsChanged)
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
                val idleAvgMs = if (idleSamples.isNotEmpty()) {
                    idleSamples.average().roundToInt().toLong().coerceAtLeast(1L)
                } else {
                    1L
                }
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
                        while (!activity.isDestroyed) {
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
                        while (sent < totalBytes && !activity.isDestroyed) {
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

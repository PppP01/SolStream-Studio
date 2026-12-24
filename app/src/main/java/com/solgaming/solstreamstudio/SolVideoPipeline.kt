/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.solgaming.solstreamstudio.recorder.SolHudAndQrRenderer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class SolVideoPipeline(private val context: Context) {

    data class ActiveVideoInfo(
        val codecKey: String,
        val encoderName: String,
        val outWidth: Int,
        val outHeight: Int,
        val fps: Int,
        val isVbr: Boolean,
        val isHdr10: Boolean = false,
        val glEngineLabel: String = "ES 3.0",
        val companionActive: Boolean = false
    )

    internal data class ScissorRect(val x: Int, val y: Int, val w: Int, val h: Int)
    internal data class CropUvRect(val x0: Float, val yTop: Float, val x1: Float, val yBot: Float)
    internal data class NdcRect(val left: Float, val bottom: Float, val right: Float, val top: Float)
    internal data class RoiRegion(val left: Int, val top: Int, val right: Int, val bottom: Int, val qpOffset: Int)
    internal data class RationalPtsState(
        val anchorRelNs: Long = -1L,
        val rationalIndex: Long = 0L,
        val lastPtsNs: Long = 0L
    )

    private data class ConfiguredEncoder(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val actualIsVbr: Boolean,
        val actualIsHdr10: Boolean
    )

    private data class EglInitResult(
        val primaryReady: Boolean,
        val companionReady: Boolean,
        val actualGlMajor: Int,
        val actualIs10Bit: Boolean,
        val engineSummary: String
    )

    @Volatile var isRunning = false
        private set

    @Volatile var activeSceneMode: String = "LIVE"
    @Volatile var securityAlertHeadline: String = "DEVICE INTEGRITY ALERT"
    @Volatile var securityAlertSubtitle: String = "RUNNING COUNTERMEASURES • AUTO-SAFETY INITIATING • VIEWERS PLEASE STAND BY"

    // Live-adjustable visual & filter states (0-ms hot-swap inside OpenGL render loop)
    @Volatile var liveFramingMode = "FIT"          // "FIT", "STRETCH", "SMART", "FILL"
    @Volatile var liveSmartZoomPercent = 108      // 100..250% (Landscape & 9:16 Shorts Center Zoom)
    @Volatile var liveLandscapeFlip = 0
    @Volatile var liveUpscalerMode = "BICUBIC"    // "BILINEAR", "BICUBIC" (Auto Crisp-RGSS), "LANCZOS" (Auto Crisp-RGSS)
    @Volatile var liveCinemaGradeMode = "OFF"     // "OFF", "SOL_CINEMA", "BLOCKBUSTER", "ESPORTS"
    @Volatile var liveCinematicFilmic = false
    @Volatile var liveAmoledVivid = false
    @Volatile var liveShadowBoost = false
    @Volatile var liveColorTempFilter = "NEUTRAL" // "ICY", "COOL", "NEUTRAL", "GOLDEN", "WARM"
    @Volatile var liveGpuSharpen = false
    @Volatile var liveShortsBackdropMode = "BLUR"
    @Volatile var liveOverlayImageEnabled = false
    @Volatile var liveOverlayPosition = "FULL"     // "FULL", "TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT"
    @Volatile var liveBannerEnabled = false
    @Volatile var liveBannerText = ""
    @Volatile var liveBannerPosition = "TOP"
    @Volatile var liveMinimapShieldEnabled = false
    @Volatile var liveMinimapShieldCorner = "TOP_RIGHT"
    @Volatile var liveRoiMode = "AUTO"

    // Pro Broadcast Overlays (strictly opt-in, 0 MB VRAM when OFF)
    @Volatile var liveHudTelemetryEnabled = false
    @Volatile var liveHudTelemetryCorner = "TOP_LEFT"
    @Volatile var liveHudTempC = 0f
    @Volatile var liveQrOverlayEnabled = false
    @Volatile var liveQrOverlayText = ""
    @Volatile var liveQrOverlayCorner = "BOTTOM_RIGHT"
    @Volatile var livePngTuberEnabled = false
    @Volatile var livePngTuberCorner = "BOTTOM_LEFT"
    @Volatile var livePngTuberSizePercent = 18
    @Volatile var liveVoiceGenderProfile = "NEUTRAL"
    @Volatile var liveVoiceSpeaking = false

    // SolShorts™ Studio Controls (all freely toggleable live with 0-ms GPU latency)
    @Volatile var liveShortsVerticalAnchor = "CENTER"   // "CENTER" or "ABOVE_CHAT"
    @Volatile var liveShortsMinimapLoupe = "OFF"        // "OFF", "TOP_RIGHT", "TOP_LEFT"
    @Volatile var liveShortsScoreLoupe = "OFF"          // "OFF", "TOP_LEFT_FEED", "TOP_LEFT", "TOP_CENTER"
    @Volatile var liveShortsHeaderLayout = false
    @Volatile var liveShortsCaptureCooler = true
    @Volatile var liveShortsLoupesPaused = false

    /**
     * Independent Dual-Layer Keyboard Privacy Blur:
     * Blurs the bottom half of the stream when the keyboard opens (or when manually toggled in the
     * Floating Pill) without disabling or interfering with the user's Minimap Blur Shield.
     */
    @Volatile var keyboardBlurActive: Boolean = false

    /**
     * CFR-Safe Thermal Cool Mode:
     * Keeps output strictly locked at constant 60.00 FPS CFR (zero YouTube mobile flicker!) while
     * dropping capture & texture pulls to 30 Hz (bit-identical zero-motion HEVC SKIP blocks on odd frames)
     * and switching scaler consistently to 1-tap BILINEAR with Sharpen OFF.
     */
    @Volatile var thermalThrottle30Fps = false

    /** Pauses secondary companion rendering first if Critical/Emergency warmth occurs. */
    @Volatile var companionPausedByThermal = false

    @Volatile var currentBitrateBps = 20_000_000
        private set
    @Volatile var companionBitrateBps = 8_000_000
        private set

    @Volatile var actualEncodedFps = 0
        private set
    @Volatile var actualEncodedBitrateBps = 0
        private set
    @Volatile var actualFreshCaptureFps = 0
        private set
    @Volatile var lastSentVideoPtsUs: Long = -1L
        private set
    @Volatile var activeGlEngineSummary: String = "OpenGL ES 3.0 SolClarity™ Ultra 2.2"
        private set

    // Live hardware Avg QP fed from MediaCodec drain loop into SolPulse™ shader uniform
    @Volatile private var liveAvgQp: Int = -1

    @Volatile var onFatalPipelineError: ((String) -> Unit)? = null
    @Volatile var onCompanionPipelineStopped: ((String) -> Unit)? = null

    private val pendingCaptureResize = AtomicReference<Pair<Int, Int>?>(null)
    @Volatile private var capturedContentVisible = true

    val isCapturedContentVisible: Boolean
        get() = capturedContentVisible

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val frameSync = Object()

    // Async 1-Tap Clean Screenshot guard (3-second cooldown, max 1 in-flight offscreen FBO capture)
    private val screenshotInFlight = AtomicBoolean(false)
    private val pendingScreenshotCallback = AtomicReference<((Result<String>) -> Unit)?>(null)
    @Volatile private var lastScreenshotAcceptedMs = 0L

    private val codecReleaseLock = Any()
    private val projectionCallbackLock = Any()
    private var maxHardwareBitrateBps = 100_000_000
    private var maxCompanionBitrateBps = 20_000_000
    private var primarySupportsRoi = false
    private var primaryEncoderName = ""
    private var primaryOutW = 1920
    private var primaryOutH = 1080
    private var configuredKeyframeSec = 2

    @Volatile private var videoCodecInstance: MediaCodec? = null
    @Volatile private var companionCodecInstance: MediaCodec? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var renderThread: Thread? = null
    @Volatile private var drainThread: Thread? = null
    @Volatile private var companionDrainThread: Thread? = null
    private var callbackHandlerThread: HandlerThread? = null
    private var projectionRef: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null

    fun setSceneMode(mode: String) {
        val norm = when (mode.uppercase(Locale.US)) {
            "STARTING_SOON" -> "STARTING_SOON"
            "BRB" -> "BRB"
            "SECURITY_ALERT" -> "SECURITY_ALERT"
            else -> "LIVE"
        }
        activeSceneMode = norm
    }

    /**
     * 1-Tap Lobby Loupe Pause: temporarily hides both Score+Killfeed and Minimap Loupes
     * while preserving the user's exact selected crop modes for instant re-enable when a match starts.
     */
    fun setLoupesPaused(paused: Boolean) {
        liveShortsLoupesPaused = paused
    }

    fun applyLiveVisualSettings(s: StreamSettings) {
        liveFramingMode = s.framingMode.uppercase(Locale.US)
        liveSmartZoomPercent = s.smartZoomPercent.coerceIn(100, 250)
        liveLandscapeFlip = if (s.landscapeFlip == 180) 180 else 0
        liveUpscalerMode = s.upscalerMode.uppercase(Locale.US)

        val normGrade = KeystoreVault.sanitizeCinemaGradeMode(s.cinemaGradeMode)
        liveCinemaGradeMode = if (normGrade == "OFF" && s.cinematicFilmic) "SOL_CINEMA" else normGrade
        liveCinematicFilmic = (liveCinemaGradeMode != "OFF")

        liveAmoledVivid = s.amoledVivid
        liveShadowBoost = s.shadowBoost
        liveColorTempFilter = KeystoreVault.sanitizeColorTempFilter(s.colorTempFilter)
        liveGpuSharpen = s.gpuSharpen
        liveShortsBackdropMode = s.shortsBackdropMode.uppercase(Locale.US)
        liveOverlayImageEnabled = s.overlayImageEnabled
        liveOverlayPosition = s.overlayPosition.uppercase(Locale.US)
        liveBannerEnabled = s.liveBannerEnabled
        liveBannerText = s.liveBannerText
        liveBannerPosition = s.liveBannerPosition.uppercase(Locale.US)
        liveMinimapShieldEnabled = s.minimapShieldEnabled
        liveMinimapShieldCorner = s.minimapShieldCorner.uppercase(Locale.US)
        liveRoiMode = s.roiMode.uppercase(Locale.US)

        // Pro Broadcast Overlays
        liveHudTelemetryEnabled = s.hudTelemetryEnabled
        liveHudTelemetryCorner = KeystoreVault.sanitizeOverlayCorner(s.hudTelemetryCorner, "TOP_LEFT")
        liveQrOverlayEnabled = s.qrOverlayEnabled
        liveQrOverlayText = s.qrOverlayText.trim().take(KeystoreVault.MAX_QR_OVERLAY_CHARS)
        liveQrOverlayCorner = KeystoreVault.sanitizeOverlayCorner(s.qrOverlayCorner, "BOTTOM_RIGHT")
        livePngTuberEnabled = s.pngTuberEnabled
        livePngTuberCorner = KeystoreVault.sanitizeOverlayCorner(s.pngTuberCorner, "BOTTOM_LEFT")
        livePngTuberSizePercent = s.pngTuberSizePercent.coerceIn(12, 30)
        liveVoiceGenderProfile = s.voiceGenderProfile.uppercase(Locale.US)

        // SolShorts™ Studio Controls (any live step-up resize is debounced & performed strictly on GL thread)
        liveShortsVerticalAnchor = KeystoreVault.sanitizeShortsVerticalAnchor(s.shortsVerticalAnchor)
        liveShortsMinimapLoupe = KeystoreVault.sanitizeShortsMinimapLoupe(s.shortsMinimapLoupe)
        liveShortsScoreLoupe = KeystoreVault.sanitizeShortsScoreLoupe(s.shortsScoreLoupe)
        liveShortsHeaderLayout = s.shortsHeaderLayout
        liveShortsCaptureCooler = s.shortsCaptureCooler
    }

    /**
     * Triggers an async 1-Tap Clean Screenshot (pill-free YouTube thumbnail <=1080p) using a
     * temporary offscreen RGBA8 SDR OpenGL FBO so MediaCodec's write-only encoder surface never returns black.
     * Enforces a 3-second cooldown and max 1 in-flight capture to keep RAM flat.
     */
    fun requestCleanScreenshot(onComplete: (Result<String>) -> Unit): Boolean {
        if (!isRunning) {
            onComplete(Result.failure(IllegalStateException("Stream is not active.")))
            return false
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastScreenshotAcceptedMs < SCREENSHOT_COOLDOWN_MS) {
            return false
        }
        if (!screenshotInFlight.compareAndSet(false, true)) {
            return false
        }
        lastScreenshotAcceptedMs = nowMs
        pendingScreenshotCallback.set(onComplete)
        return true
    }

    fun setBitrateOnFly(newBitrateBps: Int) {
        val clamped = newBitrateBps.coerceIn(400_000, maxHardwareBitrateBps)
        currentBitrateBps = clamped
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            videoCodecInstance?.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun setCompanionBitrateOnFly(newBitrateBps: Int) {
        val clamped = newBitrateBps.coerceIn(800_000, maxCompanionBitrateBps)
        companionBitrateBps = clamped
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            companionCodecInstance?.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun requestSyncFrame() {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        try { videoCodecInstance?.setParameters(params) } catch (_: Exception) {}
        try { companionCodecInstance?.setParameters(params) } catch (_: Exception) {}
    }

    /**
     * Immediately marks the video pipeline stopped, wakes any parked/waiting render thread, and
     * unregisters the MediaProjection callback before async teardown begins so no false [CAPTURE_STOP] fires.
     */
    fun prepareForImmediateStop() {
        isRunning = false
        pendingCaptureResize.set(null)
        synchronized(frameSync) {
            frameSync.notifyAll()
        }
        renderThread?.let { LockSupport.unpark(it) }
        pendingScreenshotCallback.getAndSet(null)?.let { cb ->
            screenshotInFlight.set(false)
            try { cb(Result.failure(IllegalStateException("Stream stopped before screenshot completed."))) } catch (_: Exception) {}
        }
        unregisterProjectionCallbackImmediately()
    }

    private fun unregisterProjectionCallbackImmediately() {
        synchronized(projectionCallbackLock) {
            val cb = projectionCallback
            val proj = projectionRef
            projectionCallback = null
            projectionRef = null
            if (cb != null && proj != null) {
                try { proj.unregisterCallback(cb) } catch (_: Exception) {}
            }
            try { callbackHandlerThread?.quitSafely() } catch (_: Exception) {}
            callbackHandlerThread = null
        }
    }

    /**
     * SolEye™ Psychovisual Hardware ROI Driver:
     * Uses official API 35+ MediaFormat.QpOffsetRect / PARAMETER_KEY_QP_OFFSET_RECTS (with API 30-34
     * standard & Qualcomm QTI fallback), dedicated 16:9 vs 9:16 gameplay-strip + Loupe coordinates,
     * and sends a single neutral reset rect when switched to "OFF" so old QP offsets never stick.
     */
    private fun pushSolEyeRoiRegions(codec: MediaCodec, regions: List<RoiRegion>) {
        if (!primarySupportsRoi || Build.VERSION.SDK_INT < Build.VERSION_CODES.R || regions.isEmpty()) return
        try {
            val formattedSpec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                val apiRects = regions.map { r ->
                    MediaFormat.QpOffsetRect(Rect(r.left, r.top, r.right, r.bottom), r.qpOffset)
                }
                MediaFormat.QpOffsetRect.flattenToString(apiRects)
            } else {
                formatLegacyRoiRectSpec(regions)
            }
            val encLower = primaryEncoderName.lowercase(Locale.US)
            val b = Bundle().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    putString(MediaCodec.PARAMETER_KEY_QP_OFFSET_RECTS, formattedSpec)
                } else {
                    putString("qp-offset-rects", formattedSpec)
                }
                if (encLower.contains("qti") || encLower.contains("qcom")) {
                    putString("vendor.qti-ext-enc-roiinfo.rect-payload", formattedSpec)
                }
            }
            codec.setParameters(b)
        } catch (_: Exception) {
        }
    }

    private fun hasAnyConfiguredLoupe(): Boolean {
        return !liveShortsScoreLoupe.equals("OFF", ignoreCase = true) ||
            (!liveShortsMinimapLoupe.equals("OFF", ignoreCase = true) &&
                !isMinimapLoupeSuppressedByShield(
                    liveShortsMinimapLoupe,
                    liveMinimapShieldEnabled,
                    liveMinimapShieldCorner
                ))
    }

    private fun buildCurrentRoiSignature(
        outW: Int,
        outH: Int,
        srcW: Int,
        srcH: Int
    ): String {
        val normMode = liveRoiMode.uppercase(Locale.US)
        if (normMode == "OFF") return "OFF:$outW:$outH"
        val isVert = outH > outW
        val activeLoupes = isVert && !liveShortsLoupesPaused && hasAnyConfiguredLoupe()
        return "$normMode:$outW:$outH:$srcW:$srcH:$liveFramingMode:$liveSmartZoomPercent:$liveShortsVerticalAnchor:$activeLoupes"
    }

    private fun computeCurrentSolEyeRegions(
        outW: Int,
        outH: Int,
        srcW: Int,
        srcH: Int
    ): List<RoiRegion> {
        val isVert = outH > outW
        val srcIsLand = srcW > srcH
        val framing = liveFramingMode
        val srcAspect = max(1, srcW).toFloat() / max(1, srcH).toFloat()
        val dstAspect = max(1, outW).toFloat() / max(1, outH).toFloat()
        val activeZoom = if (framing == "SMART") (liveSmartZoomPercent.coerceIn(100, 250) / 100.0f) else 1.0f
        val sharpScaleY = if (isVert && srcIsLand && framing != "FILL") {
            ((dstAspect / srcAspect) * activeZoom).coerceIn(0.10f, 1.50f)
        } else {
            1.0f
        }
        val shortsTranslateY = computeShortsVerticalOffsetNdc(
            isVerticalDst = isVert,
            isLandscapeSrc = srcIsLand,
            framingMode = framing,
            sharpScaleY = sharpScaleY,
            anchorMode = liveShortsVerticalAnchor
        )
        val hasLoupesNow = isVert && srcIsLand && framing != "FILL" && !liveShortsLoupesPaused && hasAnyConfiguredLoupe()
        return buildSolEyeRoiRegions(
            width = outW,
            height = outH,
            mode = liveRoiMode,
            isVerticalShorts = isVert && srcIsLand && framing != "FILL",
            shortsSharpScaleY = sharpScaleY,
            shortsTranslateY = shortsTranslateY,
            hasActiveLoupes = hasLoupesNow
        )
    }

    fun startPipeline(
        settings: StreamSettings,
        mediaProjection: MediaProjection,
        originTimeNs: Long,
        onProjectionStoppedBySystem: () -> Unit,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit,
        onEncodedVideo: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
        enableDualCompanion: Boolean = false,
        onCompanionConfig: ((sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit)? = null,
        onCompanionVideo: ((ByteBuffer, MediaCodec.BufferInfo) -> Unit)? = null,
        companionIsLandscapeH264: Boolean = false
    ): ActiveVideoInfo? {
        if (isRunning) return null
        val (safeSettings, destWasClamped) = KeystoreVault.enforcePlatformLimits(settings)
        if (destWasClamped) {
            DiagnosticsLogger.log(
                "PLATFORM_GUARD",
                "Adjusted encoder settings to comply with ${safeSettings.platformPreset} streaming limits (${safeSettings.codec} ${safeSettings.width}x${safeSettings.height}@${safeSettings.fps}fps <= ${safeSettings.targetBitrateKbps / 1000} Mbps CBR)."
            )
        }

        applyLiveVisualSettings(safeSettings)
        liveShortsLoupesPaused = false
        thermalThrottle30Fps = false
        companionPausedByThermal = false
        capturedContentVisible = true
        liveVoiceSpeaking = false
        liveAvgQp = -1
        screenshotInFlight.set(false)
        pendingScreenshotCallback.set(null)
        pendingCaptureResize.set(null)
        lastSentVideoPtsUs = -1L
        actualEncodedFps = 0
        actualEncodedBitrateBps = 0
        actualFreshCaptureFps = 0
        configuredKeyframeSec = safeSettings.keyframeIntervalSec.coerceIn(1, 4)

        val scan = CodecCapabilityProbe.getBestAvailableScanNonBlocking(context)
        val strictH264Lock = KeystoreVault.isStrictH264Destination(safeSettings)
        val strictCbrLock = KeystoreVault.isStrictCbrDestination(safeSettings)
        val destinationMaxBitrateBps = KeystoreVault.maxVideoBitrateKbpsForDestination(safeSettings) * 1000

        val preferEs30 = when (safeSettings.glEngineMode.uppercase(Locale.US)) {
            "ES20" -> false
            "ES30" -> true
            else -> scan.supportsGlEs30
        }
        val canRecord10BitEgl = safeSettings.hdr10Enabled &&
            preferEs30 &&
            !strictH264Lock &&
            canCreateRecordable10BitEglConfig()

        // YouTube HDR10 requires HEVC Main10 (AV1 HDR is unsupported by YouTube Live ingest)
        val preferHevcForHdr = canRecord10BitEgl &&
            safeSettings.codec.equals("AV1", ignoreCase = true) &&
            scan.hevcHardware?.supports10BitHdr == true
        val effectiveCodecReq = when {
            strictH264Lock -> "H264"
            preferHevcForHdr -> "HEVC"
            else -> safeSettings.codec
        }
        if (preferHevcForHdr) {
            DiagnosticsLogger.log(
                "HDR_GUARD",
                "Switched requested AV1 + 10-Bit HDR10 to Hardware HEVC Main10 (YouTube Live HDR requires HEVC)."
            )
        }

        val candidateReports = resolveCandidateHardwareEncoders(
            scan = scan,
            requestedCodec = effectiveCodecReq,
            strictCodecOnly = strictH264Lock
        )
        if (candidateReports.isEmpty()) {
            DiagnosticsLogger.log(
                "VIDEO_ERR",
                "No hardware video encoder matched $effectiveCodecReq. Software fallback is blocked to protect game FPS.",
                "requested=$effectiveCodecReq strictH264=$strictH264Lock"
            )
            return null
        }

        val requestedFps = if (safeSettings.fps <= 30) 30 else 60

        var chosenReport: HardwareEncoderReport? = null
        var configured: ConfiguredEncoder? = null
        var outWidth = 1920
        var outHeight = 1080
        var targetFps = requestedFps
        var startBps = 12_000_000

        // Live Hardware Encoder & Resolution Fallback Ladder
        outerLoop@ for ((reportIdx, candidate) in candidateReports.withIndex()) {
            if (strictCbrLock && !candidate.supportsCbr) {
                DiagnosticsLogger.log(
                    "VIDEO_SKIP",
                    "Skipped ${candidate.encoderName} because destination requires strict CBR and encoder does not advertise CBR."
                )
                continue
            }

            val (initialLong, initialShort, initialFps) = resolveSupportedResolutionAndFps(
                report = candidate,
                reqWidth = safeSettings.width,
                reqHeight = safeSettings.height,
                reqFps = requestedFps
            )
            val ladder = buildResolutionFallbackLadder(
                report = candidate,
                startLong = initialLong,
                startShort = initialShort,
                startFps = initialFps
            )
            val candidateMaxBps = min(
                candidate.maxBitrateMbps.coerceIn(4, 100) * 1_000_000,
                destinationMaxBitrateBps
            )
            // Strict YouTube HDR10 guard: HEVC Main10 only (never AV1/H.264 HDR)
            val wantHdr10 = canRecord10BitEgl &&
                candidate.codecKey == "HEVC" &&
                candidate.supports10BitHdr

            for ((tierIdx, tier) in ladder.withIndex()) {
                val (tierLong, tierShort, tierFps) = tier
                val rawW = if (safeSettings.isVertical) tierShort else tierLong
                val rawH = if (safeSettings.isVertical) tierLong else tierShort
                val (alignedW, alignedH) = candidate.alignDimensions(rawW, rawH)

                val scaledKbps = if (tierIdx == 0) {
                    safeSettings.targetBitrateKbps.coerceIn(500, 100_000)
                } else {
                    when {
                        tierLong >= 2560 -> min(safeSettings.targetBitrateKbps, 18_000)
                        tierLong >= 1920 -> min(safeSettings.targetBitrateKbps, 12_000)
                        tierLong >= 1280 -> min(safeSettings.targetBitrateKbps, 6_000)
                        else -> min(safeSettings.targetBitrateKbps, 2_500)
                    }.coerceAtLeast(500)
                }
                val tierBps = (scaledKbps * 1000L).coerceIn(500_000L, candidateMaxBps.toLong()).toInt()

                val attemptCfg = configureHardwareSurfaceEncoder(
                    report = candidate,
                    width = alignedW,
                    height = alignedH,
                    fps = tierFps,
                    bitrateBps = tierBps,
                    wantVbr = safeSettings.useVbr && !strictCbrLock,
                    requireStrictCbr = strictCbrLock,
                    wantHdr10 = wantHdr10 && tierIdx == 0,
                    settings = safeSettings
                )
                if (attemptCfg != null) {
                    chosenReport = candidate
                    configured = attemptCfg
                    outWidth = alignedW
                    outHeight = alignedH
                    targetFps = tierFps
                    maxHardwareBitrateBps = candidateMaxBps
                    startBps = tierBps
                    if (reportIdx > 0 || tierIdx > 0) {
                        DiagnosticsLogger.log(
                            "VIDEO_FALLBACK",
                            "Hardware encoder automatically stepped to ${candidate.codecKey} (${candidate.encoderName}) ${alignedW}x${alignedH}@${tierFps}fps.",
                            "req=${safeSettings.width}x${safeSettings.height}@$requestedFps"
                        )
                    }
                    break@outerLoop
                }
            }
        }

        val finalReport = chosenReport ?: return null
        val finalConfigured = configured ?: return null

        primaryOutW = outWidth
        primaryOutH = outHeight
        primarySupportsRoi = finalReport.supportsRoi
        primaryEncoderName = finalReport.encoderName
        currentBitrateBps = startBps

        val codec = finalConfigured.codec
        val encoderInputSurface = finalConfigured.inputSurface
        videoCodecInstance = codec

        // Secondary Hardware Encoder setup (only codecs verified for simultaneous 1080p instances)
        var compConfigured: ConfiguredEncoder? = null
        var selectedCompReport: HardwareEncoderReport? = null
        var compAlignedW = if (companionIsLandscapeH264) 1920 else 1080
        var compAlignedH = if (companionIsLandscapeH264) 1080 else 1920
        var compFps = min(targetFps, 60)

        if (enableDualCompanion &&
            (!safeSettings.isVertical || companionIsLandscapeH264) &&
            !finalConfigured.actualIsHdr10 &&
            onCompanionConfig != null &&
            onCompanionVideo != null
        ) {
            val eligibleCompReports = scan.eligibleCompanionEncoders(
                primaryCodec = finalReport.codecKey,
                requireH264Only = companionIsLandscapeH264
            )
            if (eligibleCompReports.isEmpty()) {
                DiagnosticsLogger.log(
                    "DUAL_SKIP",
                    "Companion encoder skipped: hardware reported no codec supporting simultaneous 1080p instances.",
                    "primary=${finalReport.codecKey} requireH264=$companionIsLandscapeH264"
                )
            } else {
                val rawCompW = if (companionIsLandscapeH264) 1920 else 1080
                val rawCompH = if (companionIsLandscapeH264) 1080 else 1920
                val compCapBps = if (companionIsLandscapeH264) {
                    if (safeSettings.simulcastTwitchEnabled) 6_000_000 else 8_000_000
                } else {
                    20_000_000
                }
                val compStartBps = if (companionIsLandscapeH264) {
                    compCapBps
                } else {
                    (safeSettings.dualFormatBitrateKbps.coerceIn(1500, 20000) * 1000).coerceAtMost(compCapBps)
                }
                val compRequireStrictCbr = companionIsLandscapeH264
                for (candidateComp in eligibleCompReports) {
                    if (compRequireStrictCbr && !candidateComp.supportsCbr) continue
                    val (w, h) = candidateComp.alignDimensions(rawCompW, rawCompH)
                    val fps = if (candidateComp.supports1080p60 && targetFps >= 60) 60 else 30
                    val attempt = configureHardwareSurfaceEncoder(
                        report = candidateComp,
                        width = w,
                        height = h,
                        fps = fps,
                        bitrateBps = compStartBps,
                        wantVbr = false,
                        requireStrictCbr = compRequireStrictCbr,
                        wantHdr10 = false,
                        settings = safeSettings.copy(
                            isVertical = !companionIsLandscapeH264,
                            keyframeIntervalSec = 2,
                            maxBFrames = 0
                        )
                    )
                    if (attempt != null) {
                        compConfigured = attempt
                        selectedCompReport = candidateComp
                        compAlignedW = w
                        compAlignedH = h
                        compFps = fps
                        maxCompanionBitrateBps = compCapBps
                        companionBitrateBps = compStartBps
                        companionCodecInstance = attempt.codec
                        break
                    }
                }
                if (compConfigured == null) {
                    DiagnosticsLogger.log(
                        "DUAL_SKIP",
                        "Companion encoder could not configure any eligible concurrent codec; continuing primary stream only.",
                        "tried=${eligibleCompReports.joinToString(",") { it.codecKey }}"
                    )
                }
            }
        }

        val (rawScreenW, rawScreenH, densityDpi) = readPhysicalDisplayMetrics()
        val panelLong = evenDimension(max(rawScreenW, rawScreenH).coerceAtLeast(1280))
        val panelShort = evenDimension(min(rawScreenW, rawScreenH).coerceAtLeast(720))

        // 3-Tier SolShorts™ Capture Cooler (1600 / 1760 / 1920; auto-bypassed >1080p vertical)
        val primaryShortSidePx = min(outWidth, outHeight)
        val (capWidth, capHeight) = if (safeSettings.isVertical && safeSettings.shortsCaptureCooler) {
            scaleCaptureForShortsCooler(
                rawW = panelLong,
                rawH = panelShort,
                framingMode = safeSettings.framingMode,
                smartZoomPercent = safeSettings.smartZoomPercent,
                coolerEnabled = true,
                outShortSidePx = primaryShortSidePx,
                hasActiveLoupes = hasAnyConfiguredLoupe()
            )
        } else {
            val w = if (safeSettings.isVertical && !isDisplayCurrentlyLandscape()) panelShort else panelLong
            val h = if (w == panelShort) panelLong else panelShort
            w to h
        }

        // Android 14+ strict invariant: register MediaProjection.Callback BEFORE createVirtualDisplay()
        synchronized(projectionCallbackLock) {
            val cbThread = HandlerThread("SolProjectionCb").apply { start() }
            callbackHandlerThread = cbThread
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (isRunning) {
                        val isScreenOn = try {
                            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
                        } catch (_: Exception) {
                            true
                        }
                        val stopReasonMsg = when {
                            !isScreenOn ->
                                "Screen was locked/turned off (Android revokes screen capture on lock). Re-approval needed to resume."
                            !capturedContentVisible ->
                                "Captured game closed or crashed in Single-App Capture mode (Android ends single-app MediaProjection when the target app exits — use 'Entire Screen' mode to survive game restarts)."
                            else ->
                                "Android system or status-bar Cast chip stopped screen capture. Re-approval needed to resume."
                        }
                        DiagnosticsLogger.log(
                            "CAPTURE_STOP",
                            stopReasonMsg,
                            "MediaProjection.Callback.onStop interactive=$isScreenOn visible=$capturedContentVisible"
                        )
                        onProjectionStoppedBySystem()
                    }
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    val safeW = evenDimension(width)
                    val safeH = evenDimension(height)
                    if (!isRunning) return

                    if (!shouldAcceptCaptureResize(
                            isVerticalPrimary = safeSettings.isVertical,
                            reqW = safeW,
                            reqH = safeH,
                            isVisible = capturedContentVisible,
                            currentCapW = 0,
                            currentCapH = 0
                        )
                    ) {
                        return
                    }
                    pendingCaptureResize.set(safeW to safeH)
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    if (isVisible == capturedContentVisible) return
                    capturedContentVisible = isVisible
                    if (!isVisible) {
                        pendingCaptureResize.set(null)
                    }
                    if (!isRunning) return
                    if (!isVisible) {
                        DiagnosticsLogger.log(
                            "CAPTURE_VIS",
                            "Single-app capture target moved to background; holding steady broadcast cadence.",
                            "visible=false"
                        )
                    } else {
                        DiagnosticsLogger.log(
                            "CAPTURE_VIS",
                            "Single-app capture target returned to foreground.",
                            "visible=true"
                        )
                    }
                }
            }
            projectionRef = mediaProjection
            projectionCallback = cb
            mediaProjection.registerCallback(cb, Handler(cbThread.looper))
        }

        isRunning = true

        drainThread = Thread({
            runEncoderDrainLoop(
                codec = codec,
                codecKey = finalReport.codecKey,
                originTimeUs = originTimeNs / 1000L,
                isPrimaryStream = true,
                onVideoConfig = onVideoConfig,
                onEncodedVideo = onEncodedVideo
            )
        }, "SolVideoDrain").apply { start() }

        val eglLatch = CountDownLatch(1)
        val eglInitRef = AtomicReference(
            EglInitResult(
                primaryReady = false,
                companionReady = false,
                actualGlMajor = if (preferEs30) 3 else 2,
                actualIs10Bit = false,
                engineSummary = "Initializing"
            )
        )

        val compSurf = compConfigured?.inputSurface
        val preferGlEs30 = preferEs30
        renderThread = Thread({
            runGlRenderLoop(
                mediaProjection = mediaProjection,
                encoderInputSurface = encoderInputSurface,
                companionInputSurface = compSurf,
                companionWidth = compAlignedW,
                companionHeight = compAlignedH,
                preferGlEs30 = preferGlEs30,
                use10BitEgl = finalConfigured.actualIsHdr10,
                initialCapWidth = capWidth,
                initialCapHeight = capHeight,
                panelLong = panelLong,
                panelShort = panelShort,
                densityDpi = densityDpi,
                outWidth = outWidth,
                outHeight = outHeight,
                isVerticalPrimary = safeSettings.isVertical,
                targetFps = targetFps,
                originTimeNs = originTimeNs,
                onEglInitialized = { res ->
                    eglInitRef.set(res)
                    eglLatch.countDown()
                }
            )
        }, "SolGlFramePacer").apply { start() }

        val latchCompleted = try {
            eglLatch.await(3000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
        val eglInitResult = eglInitRef.get()

        if (!latchCompleted || !eglInitResult.primaryReady) {
            DiagnosticsLogger.log(
                "GL_ERR",
                "Video capture/EGL initialization did not complete cleanly (latch=$latchCompleted ready=${eglInitResult.primaryReady})."
            )
            stopPipeline()
            return null
        }

        val activeCompCfg = compConfigured
        val activeCompReport = selectedCompReport
        val verifiedCompanionActive = if (activeCompCfg != null &&
            activeCompReport != null &&
            eglInitResult.companionReady &&
            onCompanionConfig != null &&
            onCompanionVideo != null
        ) {
            val modeDesc = if (companionIsLandscapeH264) "Split-Encode 16:9 H.264 Simulcast" else "Dual-Format 9:16 Shorts Companion"
            DiagnosticsLogger.log(
                "DUAL_ENC",
                "$modeDesc hardware encoder & EGL surface active (${compAlignedW}x${compAlignedH}@${compFps}fps).",
                "encoder=${activeCompReport.encoderName} codec=${activeCompReport.codecKey}"
            )
            companionDrainThread = Thread({
                runEncoderDrainLoop(
                    codec = activeCompCfg.codec,
                    codecKey = activeCompReport.codecKey,
                    originTimeUs = originTimeNs / 1000L,
                    isPrimaryStream = false,
                    onVideoConfig = onCompanionConfig,
                    onEncodedVideo = onCompanionVideo
                )
            }, "SolCompanionDrain").apply { start() }
            true
        } else {
            if (activeCompCfg != null) {
                releaseCompanionCodecSafely()
            }
            false
        }

        val finalHdrActive = finalConfigured.actualIsHdr10 && eglInitResult.actualIs10Bit
        return ActiveVideoInfo(
            codecKey = finalReport.codecKey,
            encoderName = finalReport.encoderName,
            outWidth = outWidth,
            outHeight = outHeight,
            fps = targetFps,
            isVbr = finalConfigured.actualIsVbr,
            isHdr10 = finalHdrActive,
            glEngineLabel = eglInitResult.engineSummary,
            companionActive = verifiedCompanionActive
        )
    }

    private fun releasePrimaryCodecSafely() {
        synchronized(codecReleaseLock) {
            val c = videoCodecInstance ?: return
            videoCodecInstance = null
            try { c.stop() } catch (_: Exception) {}
            try { c.release() } catch (_: Exception) {}
        }
    }

    private fun releaseCompanionCodecSafely() {
        synchronized(codecReleaseLock) {
            val c = companionCodecInstance ?: return
            companionCodecInstance = null
            try { c.stop() } catch (_: Exception) {}
            try { c.release() } catch (_: Exception) {}
        }
    }

    private fun releaseVirtualDisplaySafely() {
        synchronized(codecReleaseLock) {
            val vd = virtualDisplay ?: return
            virtualDisplay = null
            try { vd.release() } catch (_: Exception) {}
        }
    }

    /**
     * Thread-safe pipeline shutdown: unregisters MediaProjection callback and unparks the render
     * thread first, then joins/interrupts worker threads and releases codecs/VirtualDisplay safely.
     */
    fun stopPipeline() {
        prepareForImmediateStop()
        val rt = renderThread
        val dt = drainThread
        val cdt = companionDrainThread

        rt?.let { LockSupport.unpark(it) }
        try { rt?.join(1500) } catch (_: Exception) {}
        if (rt?.isAlive == true) {
            try { rt.interrupt() } catch (_: Exception) {}
            LockSupport.unpark(rt)
            try { rt.join(600) } catch (_: Exception) {}
        }
        if (rt?.isAlive != true) {
            renderThread = null
            releaseVirtualDisplaySafely()
        }

        synchronized(codecReleaseLock) {
            try { videoCodecInstance?.signalEndOfInputStream() } catch (_: Exception) {}
            try { companionCodecInstance?.signalEndOfInputStream() } catch (_: Exception) {}
        }

        try { dt?.join(1500) } catch (_: Exception) {}
        if (dt?.isAlive == true) {
            try { dt.interrupt() } catch (_: Exception) {}
            try { dt.join(600) } catch (_: Exception) {}
        }
        if (dt?.isAlive != true) {
            drainThread = null
            releasePrimaryCodecSafely()
        }

        try { cdt?.join(1200) } catch (_: Exception) {}
        if (cdt?.isAlive == true) {
            try { cdt.interrupt() } catch (_: Exception) {}
            try { cdt.join(500) } catch (_: Exception) {}
        }
        if (cdt?.isAlive != true) {
            companionDrainThread = null
            releaseCompanionCodecSafely()
        }

        actualEncodedFps = 0
        actualEncodedBitrateBps = 0
        actualFreshCaptureFps = 0
        liveAvgQp = -1
    }

    private fun evenDimension(value: Int): Int {
        val v = max(2, value)
        return if (v % 2 == 0) v else v - 1
    }

    private fun isDisplayCurrentlyLandscape(): Boolean {
        return try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            val rot = display?.rotation ?: Surface.ROTATION_0
            rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        } catch (_: Exception) {
            false
        }
    }

    private fun readPhysicalDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), densityDpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi.coerceAtLeast(160))
        }
    }

    /**
     * When strictCodecOnly is true (Single-Encode Twitch/Kick Simulcast or Twitch/Kick Primary Preset),
     * strictly returns ONLY H.264 hardware encoders and never falls back to HEVC/AV1.
     */
    private fun resolveCandidateHardwareEncoders(
        scan: DeviceScanSummary,
        requestedCodec: String,
        strictCodecOnly: Boolean = false
    ): List<HardwareEncoderReport> {
        val rawCandidates = buildList {
            scan.findReport(requestedCodec)?.let { add(it) }
            if (!strictCodecOnly) {
                if (requestedCodec != "H264") {
                    scan.hevcHardware?.let { add(it) }
                }
                scan.h264Hardware?.let { add(it) }
                scan.hevcHardware?.let { add(it) }
            }
        }.distinctBy { it.encoderName }

        val realVerified = rawCandidates.filter { it.verifiedRealEncode }
        val surfaceVerified = rawCandidates.filter { !it.verifiedRealEncode && it.verifiedSurfaceConfigure }
        val metadataAdvertised = rawCandidates.filter {
            !it.verifiedRealEncode && !it.verifiedSurfaceConfigure && it.advertisedByMetadata
        }
        return realVerified + surfaceVerified + metadataAdvertised
    }

    private fun selectSupportedProfileLevel(
        codec: MediaCodec,
        mimeType: String,
        codecKey: String,
        width: Int,
        height: Int,
        wantHdr10: Boolean
    ): Pair<Int, Int>? {
        return try {
            val caps = codec.codecInfo.getCapabilitiesForType(mimeType)
            val levels = caps.profileLevels ?: return null
            val maxDim = max(width, height)

            when (codecKey) {
                "H264" -> {
                    val targetProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                    val minLevel = when {
                        maxDim >= 3840 -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
                        maxDim >= 2560 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
                        maxDim >= 1920 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                        else -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                    }
                    val match = levels
                        .filter { it.profile == targetProfile && it.level >= minLevel }
                        .minByOrNull { it.level }
                        ?: levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }
                    match?.let { it.profile to it.level }
                }
                "HEVC" -> {
                    val targetProfile = if (wantHdr10) {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    } else {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                    }
                    val minLevel = when {
                        maxDim >= 3840 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                        maxDim >= 2560 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
                        maxDim >= 1920 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                        else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31
                    }
                    val match = levels
                        .filter { it.profile == targetProfile && it.level >= minLevel }
                        .minByOrNull { it.level }
                        ?: levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }
                    match?.let { it.profile to it.level }
                }
                "AV1" -> {
                    // YouTube Live only supports 8-bit SDR AV1 (HDR10 is strictly HEVC Main10)
                    val targetProfile = MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8
                    val match = levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }
                    match?.let { it.profile to it.level }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun configureHardwareSurfaceEncoder(
        report: HardwareEncoderReport,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        wantVbr: Boolean,
        requireStrictCbr: Boolean,
        wantHdr10: Boolean,
        settings: StreamSettings
    ): ConfiguredEncoder? {
        if (requireStrictCbr && !report.supportsCbr) {
            return null
        }

        for (attempt in 1..3) {
            var codec: MediaCodec? = null
            var inputSurface: Surface? = null
            try {
                val created = MediaCodec.createByCodecName(report.encoderName)
                codec = created
                val tryHdrThisAttempt = wantHdr10 && report.codecKey == "HEVC" && attempt == 1
                val requestedMode = when {
                    requireStrictCbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    wantVbr && report.supportsVbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    report.supportsCbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    else -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                }

                val keyframeSec = settings.keyframeIntervalSec.coerceIn(1, 4)

                val format = MediaFormat.createVideoFormat(report.mimeType, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, requestedMode)
                    // Enforced across ALL 3 attempts (including minimal MediaTek/OEM fallback #3)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)

                    if (attempt <= 2) {
                        if (tryHdrThisAttempt) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                        } else {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        }
                    }

                    if (attempt <= 2) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                        setInteger(MediaFormat.KEY_PRIORITY, 1)

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && settings.lowLatencyCodecHint) {
                            setInteger(MediaFormat.KEY_LATENCY, 1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
                            val qpMin = 14
                            setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, qpMin)
                            setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, qpMin)
                            setInteger(MediaFormat.KEY_VIDEO_QP_B_MIN, qpMin)
                            if (settings.qpMaxCap in 24..51 && attempt == 1) {
                                val qpCap = settings.qpMaxCap
                                setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, qpCap)
                                setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, qpCap)
                                setInteger(MediaFormat.KEY_VIDEO_QP_B_MAX, qpCap)
                            }
                            val encLower = report.encoderName.lowercase(Locale.US)
                            if (encLower.contains("exynos") || encLower.contains("sec")) {
                                setInteger("vendor.sec-ext-enc-qp-range.I-minQP", qpMin)
                                setInteger("vendor.sec-ext-enc-qp-range.P-minQP", qpMin)
                            }
                        } else {
                            setInteger("allow-frame-drop", 0)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            setInteger(
                                MediaFormat.KEY_VIDEO_ENCODING_STATISTICS_LEVEL,
                                MediaFormat.VIDEO_ENCODING_STATISTICS_LEVEL_1
                            )
                        }
                        if (report.supportsRoi && settings.roiMode.uppercase(Locale.US) != "OFF" && attempt == 1) {
                            try {
                                setFeatureEnabled("region-of-interest", true)
                            } catch (_: Exception) {
                            }
                        }
                        // YouTube 4K AV1 live ingest requires >= 2 tile columns (attempt-1 only for OEM safety)
                        if (attempt == 1 && report.codecKey == "AV1" && max(width, height) >= 3840) {
                            try {
                                setInteger("tile-columns", 2)
                            } catch (_: Exception) {
                            }
                        }
                        if (report.complexityMax > report.complexityMin) {
                            val midHigh = (report.complexityMin + report.complexityMax + 1) / 2
                            setInteger(MediaFormat.KEY_COMPLEXITY, midHigh)
                        }
                    }

                    if (attempt == 1) {
                        selectSupportedProfileLevel(
                            codec = created,
                            mimeType = report.mimeType,
                            codecKey = report.codecKey,
                            width = width,
                            height = height,
                            wantHdr10 = tryHdrThisAttempt
                        )?.let { (prof, lvl) ->
                            setInteger(MediaFormat.KEY_PROFILE, prof)
                            setInteger(MediaFormat.KEY_LEVEL, lvl)
                        }
                    }
                }

                created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surf = created.createInputSurface()
                inputSurface = surf
                created.start()

                val outFmt = try { created.outputFormat } catch (_: Exception) { null }
                val actualMode = try {
                    if (outFmt != null && outFmt.containsKey(MediaFormat.KEY_BITRATE_MODE)) {
                        outFmt.getInteger(MediaFormat.KEY_BITRATE_MODE)
                    } else {
                        requestedMode
                    }
                } catch (_: Exception) {
                    requestedMode
                }
                val isActualVbr = actualMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                if (requireStrictCbr && isActualVbr) {
                    try { surf.release() } catch (_: Exception) {}
                    try { created.stop() } catch (_: Exception) {}
                    try { created.release() } catch (_: Exception) {}
                    DiagnosticsLogger.log(
                        "VIDEO_ERR",
                        "Hardware encoder ${report.encoderName} fell back to VBR on a strict CBR destination; rejecting attempt #$attempt."
                    )
                    continue
                }

                val verifiedHdrOutput = if (tryHdrThisAttempt && outFmt != null) {
                    try {
                        val hasHdrTransfer = outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER) && (
                            outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_HLG ||
                                outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_ST2084
                            )
                        val has10BitProfile = outFmt.containsKey(MediaFormat.KEY_PROFILE) && (
                            outFmt.getInteger(MediaFormat.KEY_PROFILE) == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                outFmt.getInteger(MediaFormat.KEY_PROFILE) == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                            )
                        hasHdrTransfer || has10BitProfile
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    false
                }

                if (attempt > 1) {
                    DiagnosticsLogger.log(
                        "VIDEO_CFG",
                        "Hardware encoder ${report.encoderName} configured cleanly on attempt #$attempt.",
                        "${width}x${height}@${fps} mode=${if (isActualVbr) "VBR" else "CBR"}"
                    )
                }
                return ConfiguredEncoder(
                    codec = created,
                    inputSurface = surf,
                    actualIsVbr = isActualVbr,
                    actualIsHdr10 = verifiedHdrOutput
                )
            } catch (e: Exception) {
                try { inputSurface?.release() } catch (_: Exception) {}
                try { codec?.release() } catch (_: Exception) {}
                if (attempt == 3) {
                    DiagnosticsLogger.log(
                        "VIDEO_ERR",
                        "Hardware encoder ${report.encoderName} rejected ${width}x${height}@${fps} configuration.",
                        "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }
        }
        return null
    }

    /**
     * Ensures EGL14.eglTerminate(dpy) is always called in finally when probing 10-bit recordable EGLConfig support.
     */
    private fun canCreateRecordable10BitEglConfig(): Boolean {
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

    private fun chooseEncoderEglConfig(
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
                val verified10Bit = tenBit && actualRed[0] >= 10
                return Triple(cfg, clientVer, verified10Bit)
            }
        }
        return null
    }

    private fun buildSecurityAlertSlateBitmap(isVertical: Boolean): Bitmap {
        val w = if (isVertical) 720 else 1280
        val h = if (isVertical) 1280 else 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(
                    Color.parseColor("#08040B"),
                    Color.parseColor("#1D0914"),
                    Color.parseColor("#060A14")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val marginX = w * 0.08f
        val cardH = if (isVertical) h * 0.30f else h * 0.48f
        val cardTop = (h - cardH) * 0.5f
        val cardRect = RectF(marginX, cardTop, w - marginX, cardTop + cardH)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6100914")
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(cardRect, 28f, 28f, fillPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.0f
            shader = LinearGradient(
                cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
                Color.parseColor("#F59E0B"),
                Color.parseColor("#FF1744"),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(cardRect, 28f, 28f, borderPaint)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F59E0B")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = if (isVertical) 22f else 24f
            letterSpacing = 0.14f
        }
        canvas.drawText(
            "SOLSHIELD™ ACTIVE SELF-DEFENSE",
            w * 0.5f,
            cardRect.top + cardH * 0.26f,
            badgePaint
        )

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = if (isVertical) 38f else 52f
        }
        val headline = securityAlertHeadline.trim().ifBlank { "DEVICE INTEGRITY ALERT" }.take(34)
        canvas.drawText(headline, w * 0.5f, cardRect.top + cardH * 0.52f, titlePaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FDE68A")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = if (isVertical) 17f else 21f
        }
        val sub = securityAlertSubtitle.trim().ifBlank {
            "RUNNING COUNTERMEASURES • AUTO-SAFETY INITIATING • STAND BY"
        }.take(76)
        canvas.drawText(sub, w * 0.5f, cardRect.top + cardH * 0.72f, subPaint)

        // Clean safety progress bar graphic (zero sensitive local details exposed to viewers)
        val barMargin = w * 0.14f
        val barTop = cardRect.top + cardH * 0.82f
        val barH = 12f
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A1B2E") }
        canvas.drawRoundRect(RectF(barMargin, barTop, w - barMargin, barTop + barH), 6f, 6f, trackPaint)
        val progPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(barMargin, barTop, w - barMargin, barTop, Color.parseColor("#F59E0B"), Color.parseColor("#00E5FF"), Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(
            RectF(barMargin, barTop, barMargin + (w - 2f * barMargin) * 0.72f, barTop + barH),
            6f,
            6f,
            progPaint
        )
        return bmp
    }

    private fun runGlRenderLoop(
        mediaProjection: MediaProjection,
        encoderInputSurface: Surface,
        companionInputSurface: Surface?,
        companionWidth: Int,
        companionHeight: Int,
        preferGlEs30: Boolean,
        use10BitEgl: Boolean,
        initialCapWidth: Int,
        initialCapHeight: Int,
        panelLong: Int,
        panelShort: Int,
        densityDpi: Int,
        outWidth: Int,
        outHeight: Int,
        isVerticalPrimary: Boolean,
        targetFps: Int,
        originTimeNs: Long,
        onEglInitialized: (EglInitResult) -> Unit
    ) {
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var companionEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var captureSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var oesTexId = 0
        var oesProg = 0
        var rgbaProg = 0
        var glClientVer = 2
        var initNotified = false
        var adpfSession: PerformanceHintManager.Session? = null
        var lastAdpfPowerEff = false

        var sceneTexId = 0
        var loadedSceneSlotKey = ""
        var overlayTexId = 0
        var overlayBitmapW = 1920
        var overlayBitmapH = 1080
        var overlayLoadAttemptedRev = -1
        var posterTexId = 0
        var posterLoadAttemptedRev = -1
        var bannerTexId = 0
        var loadedBannerSig = ""
        var seenAssetRevision = -1

        // 15 Hz Cached Low-Res 9:16 Blur FBO (270x480 = 0.5 MB VRAM, strictly SDR BLUR mode only; 0 B in DARK/POSTER/16:9)
        var blurFboId = 0
        var blurFboTexId = 0
        var lastBlurFboUpdateMs = 0L
        var blurFboLastFlip = -1
        var blurFboLastSrcW = 0
        var blurFboLastSrcH = 0

        // Pro opt-in GPU overlays (0 MB VRAM when OFF)
        var hudTexId = 0
        var hudScratchBitmap: Bitmap? = null
        var lastHudUpdateMs = 0L
        var lastHudRenderSig = ""
        var hudSmoothedMbps = 0f

        var qrTexId = 0
        var loadedQrSig = ""

        var pngTuberIdleTexId = 0
        var pngTuberTalkTexId = 0
        var pngTuberBmpW = 512
        var pngTuberBmpH = 512
        var loadedPngTuberGender = ""
        var lastVoiceActiveMs = 0L
        var pngTuberBounceFrac = 0f

        val primaryShortSidePx = min(outWidth, outHeight)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val phm = context.getSystemService(PerformanceHintManager::class.java)
                    adpfSession = phm?.createHintSession(
                        intArrayOf(Process.myTid()),
                        1_000_000_000L / max(30, targetFps).toLong()
                    )
                } catch (_: Throwable) {
                }
            }

            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw IllegalStateException("EGL_DEFAULT_DISPLAY unavailable")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }

            val chosenCfgTriple = chooseEncoderEglConfig(eglDisplay, preferGlEs30, use10BitEgl)
                ?: throw IllegalStateException("No recordable EGLConfig available")
            var eglConfig = chosenCfgTriple.first
            glClientVer = chosenCfgTriple.second
            var actual10BitEgl = chosenCfgTriple.third

            var ctx = EGL14.eglCreateContext(
                eglDisplay,
                eglConfig,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, glClientVer, EGL14.EGL_NONE),
                0
            )
            if (ctx == EGL14.EGL_NO_CONTEXT && glClientVer == 3) {
                val fallback20 = chooseEncoderEglConfig(eglDisplay, wantEs30 = false, want10Bit = false)
                    ?: throw IllegalStateException("OpenGL ES 2.0 fallback failed")
                eglConfig = fallback20.first
                glClientVer = 2
                actual10BitEgl = false
                ctx = EGL14.eglCreateContext(
                    eglDisplay,
                    eglConfig,
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                    0
                )
            }
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                throw IllegalStateException("eglCreateContext failed")
            }
            eglContext = ctx

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderInputSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("Primary eglCreateWindowSurface failed")
            }

            if (companionInputSurface != null) {
                try {
                    val compCfg = if (actual10BitEgl) {
                        chooseEncoderEglConfig(eglDisplay, glClientVer >= 3, want10Bit = false)?.first ?: eglConfig
                    } else {
                        eglConfig
                    }
                    companionEglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay,
                        compCfg,
                        companionInputSurface,
                        surfAttribs,
                        0
                    )
                } catch (_: Exception) {
                    companionEglSurface = EGL14.EGL_NO_SURFACE
                }
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("Initial eglMakeCurrent failed")
            }

            val oesHandles = GlShaderBank.buildOesPipelineProgram(allowEs30Shader = (glClientVer >= 3))
            oesProg = oesHandles.programId
            val rgbaHandles = GlShaderBank.buildRgba2dProgram()
            rgbaProg = rgbaHandles.programId

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTexId = texIds[0]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            var activeCapW = initialCapWidth
            var activeCapH = initialCapHeight
            var hasFirstFrame = false
            var frameAvailable = false

            // SolPhaseLock™ arrival phase trackers (System.nanoTime() anchored — 100% OEM clock-safe)
            var lastFrameArrivalNs = 0L
            var smoothedGamePeriodNs = 0L
            var arrivalJitterNs = 0L

            val st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(activeCapW, activeCapH)
                setOnFrameAvailableListener {
                    val arrivalNowNs = System.nanoTime()
                    synchronized(frameSync) {
                        val wasFirst = !hasFirstFrame
                        if (lastFrameArrivalNs > 0L) {
                            val deltaNs = arrivalNowNs - lastFrameArrivalNs
                            if (deltaNs in 5_500_000L..36_000_000L) {
                                if (smoothedGamePeriodNs == 0L) {
                                    smoothedGamePeriodNs = deltaNs
                                    arrivalJitterNs = 0L
                                } else {
                                    val diff = abs(deltaNs - smoothedGamePeriodNs)
                                    arrivalJitterNs = (arrivalJitterNs * 7L + diff) / 8L
                                    smoothedGamePeriodNs = (smoothedGamePeriodNs * 7L + deltaNs) / 8L
                                }
                            } else if (deltaNs > 80_000_000L) {
                                smoothedGamePeriodNs = 0L
                                arrivalJitterNs = 0L
                            }
                        }
                        lastFrameArrivalNs = arrivalNowNs
                        frameAvailable = true
                        hasFirstFrame = true
                        // Notify ONLY on frame #1 so 120 Hz gameplay never causes 60 extra wakeups/sec
                        if (wasFirst) {
                            frameSync.notifyAll()
                        }
                    }
                }
            }
            surfaceTexture = st
            val capSurf = Surface(st)
            captureSurface = capSurf

            var lastAppliedSurfaceFps = targetFps
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    capSurf.setFrameRate(
                        targetFps.toFloat(),
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                    )
                } catch (_: Throwable) {
                }
            }

            val createdVd = mediaProjection.createVirtualDisplay(
                "SolStreamCapture",
                activeCapW,
                activeCapH,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                capSurf,
                null,
                null
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            synchronized(codecReleaseLock) {
                virtualDisplay = createdVd
            }

            val summary = "OpenGL ES $glClientVer.0 SolClarity™ Ultra 2.2" + (if (actual10BitEgl) " (10-Bit HLG10)" else "")
            activeGlEngineSummary = summary
            initNotified = true
            onEglInitialized(
                EglInitResult(
                    primaryReady = true,
                    companionReady = (companionEglSurface != EGL14.EGL_NO_SURFACE),
                    actualGlMajor = glClientVer,
                    actualIs10Bit = actual10BitEgl,
                    engineSummary = summary
                )
            )
            DiagnosticsLogger.log(
                "GL_INIT",
                "Initialized $activeGlEngineSummary + SolPhaseLock™ 2.0 render pipeline (capture=${activeCapW}x${activeCapH} -> stream=${outWidth}x${outHeight})."
            )

            val fullQuadVerts = GlShaderBank.createFloatBuffer(
                floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            )
            val oesTexCoords = GlShaderBank.createFloatBuffer(
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
            )
            val bitmapTexCoords = GlShaderBank.createFloatBuffer(
                floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
            )
            val bannerTopVerts = GlShaderBank.createFloatBuffer(
                floatArrayOf(-0.92f, 0.78f, 0.92f, 0.78f, -0.92f, 0.95f, 0.92f, 0.95f)
            )
            val bannerBottomVerts = GlShaderBank.createFloatBuffer(
                floatArrayOf(-0.92f, -0.95f, 0.92f, -0.95f, -0.92f, -0.78f, 0.92f, -0.78f)
            )
            // Zero-allocation reusable vertex/UV buffers for SolShorts™ Tactical HUD Loupes
            val loupeQuadVerts = GlShaderBank.createFloatBuffer(FloatArray(8))
            val loupeTexCoords = GlShaderBank.createFloatBuffer(FloatArray(8))

            val stMatrix = FloatArray(16)
            val mvpMatrix = FloatArray(16)
            val overlayMvpMatrix = FloatArray(16)
            val identityMvp = FloatArray(16)
            Matrix.setIdentityM(stMatrix, 0)
            Matrix.setIdentityM(identityMvp, 0)

            // CFR-Safe Output Cadence (ALWAYS locked to targetFps: 60 or 30 CFR — zero VFR YouTube flicker!)
            val outputFps = resolveCfrOutputFps(targetFps)
            val frameIntervalNs = 1_000_000_000L / outputFps.toLong()
            var nextRenderNs = System.nanoTime()
            var cfrFrameCounter = 0L
            var rationalPtsState = RationalPtsState()
            var lastSurfaceTsNs = -1L
            var freshWindowStartMs = SystemClock.elapsedRealtime()
            var lastRoiPushMs = 0L
            var lastRoiSig = ""
            var lastWallKeyframePushMs = SystemClock.elapsedRealtime()
            var pendingCoolerStepUpStartMs = 0L
            var freshFramesInWindow = 0
            var repeatedFramesTotal = 0L
            var prevSceneMode = "LIVE"
            var consecutivePrimaryEglErrors = 0

            while (isRunning) {
                val sceneNow = activeSceneMode
                val coolModeNow = thermalThrottle30Fps
                val desiredCaptureFps = resolveCfrCaptureFps(targetFps, sceneNow, coolModeNow)

                if (desiredCaptureFps != lastAppliedSurfaceFps && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    lastAppliedSurfaceFps = desiredCaptureFps
                    try {
                        capSurf.setFrameRate(
                            desiredCaptureFps.toFloat(),
                            Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                        )
                    } catch (_: Throwable) {
                    }
                }

                // API 35+ ADPF Power Efficiency Hint: park GL thread on efficiency cores in Cool Mode / static scenes
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && adpfSession != null) {
                    val wantPowerEff = coolModeNow || (sceneNow != "LIVE")
                    if (wantPowerEff != lastAdpfPowerEff) {
                        lastAdpfPowerEff = wantPowerEff
                        try {
                            adpfSession.setPreferPowerEfficiency(wantPowerEff)
                        } catch (_: Throwable) {
                        }
                    }
                }

                val nowNs = System.nanoTime()
                val waitNs = nextRenderNs - nowNs
                if (waitNs > 400_000L) {
                    if (!hasFirstFrame) {
                        synchronized(frameSync) {
                            if (!hasFirstFrame && isRunning) {
                                frameSync.wait(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                            }
                        }
                    } else {
                        // Zero-wakeup LockSupport.parkNanos (-50% thread wakeups vs monitor wait on 120 Hz displays)
                        LockSupport.parkNanos(waitNs - 200_000L)
                    }
                    if (!isRunning) break
                    continue
                }

                val workStartNs = System.nanoTime()
                val monoMs = SystemClock.elapsedRealtime()
                val frameIdx = cfrFrameCounter++

                // Bind primary EGL context at TOP of frame (before updateTexImage, asset uploads & blur FBO)
                // so companion surface failure/pause can never leave GL calls running without a current context.
                val primaryCurrentOk = EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                if (!primaryCurrentOk) {
                    consecutivePrimaryEglErrors++
                    if (consecutivePrimaryEglErrors >= 3) {
                        throw IllegalStateException("Primary eglMakeCurrent failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                    }
                    nextRenderNs = workStartNs + frameIntervalNs
                    continue
                }

                // Under CFR-Safe Cool Mode (60 FPS output, 30 Hz capture), pull new textures strictly on even frames
                // so odd frames render bit-for-bit identical pixels (zero-motion ~200 B HEVC SKIP frames!).
                val allowTexturePullThisFrame = (sceneNow == "LIVE") &&
                    !(coolModeNow && targetFps > 30 && (frameIdx and 1L) != 0L)

                var pullNewTexture = false
                var capturedArrivalNs = 0L
                var capturedPeriodNs = 0L
                var capturedJitterNs = 0L
                synchronized(frameSync) {
                    if (allowTexturePullThisFrame && frameAvailable) {
                        frameAvailable = false
                        pullNewTexture = true
                    }
                    capturedArrivalNs = lastFrameArrivalNs
                    capturedPeriodNs = smoothedGamePeriodNs
                    capturedJitterNs = arrivalJitterNs
                }

                // SolPhaseLock™ 2.0: bounded <= ±0.25 ms VSYNC nudge + strict single-interval catch-up guard (zero double bursts)
                val phaseNudgeNs = if (sceneNow == "LIVE" && hasFirstFrame && !coolModeNow) {
                    computePhaseLockNudgeNs(
                        wakeNs = workStartNs,
                        lastArrivalNs = capturedArrivalNs,
                        smoothedGamePeriodNs = capturedPeriodNs,
                        arrivalJitterNs = capturedJitterNs,
                        frameIntervalNs = frameIntervalNs
                    )
                } else {
                    0L
                }
                nextRenderNs += frameIntervalNs + phaseNudgeNs
                if (workStartNs - nextRenderNs > frameIntervalNs || nextRenderNs < workStartNs) {
                    nextRenderNs = workStartNs + frameIntervalNs
                }

                // 1.8s Debounced Step-Up-Only Live Shorts Capture Cooler Check (strictly on GL thread)
                if (isVerticalPrimary &&
                    liveShortsCaptureCooler &&
                    primaryShortSidePx <= 1080 &&
                    capturedContentVisible &&
                    activeCapW > activeCapH
                ) {
                    val (desiredCapW, _) = scaleCaptureForShortsCooler(
                        rawW = panelLong,
                        rawH = panelShort,
                        framingMode = liveFramingMode,
                        smartZoomPercent = liveSmartZoomPercent,
                        coolerEnabled = true,
                        outShortSidePx = primaryShortSidePx,
                        hasActiveLoupes = hasAnyConfiguredLoupe()
                    )
                    if (desiredCapW > activeCapW) {
                        if (pendingCoolerStepUpStartMs == 0L) {
                            pendingCoolerStepUpStartMs = monoMs
                        } else if (monoMs - pendingCoolerStepUpStartMs >= SHORTS_COOLER_STEPUP_DEBOUNCE_MS) {
                            pendingCoolerStepUpStartMs = 0L
                            pendingCaptureResize.compareAndSet(null, panelLong to panelShort)
                        }
                    } else {
                        pendingCoolerStepUpStartMs = 0L
                    }
                } else {
                    pendingCoolerStepUpStartMs = 0L
                }

                val pendingSize = pendingCaptureResize.getAndSet(null)
                if (pendingSize != null) {
                    val (rawReqW, rawReqH) = pendingSize
                    val (reqW, reqH) = if (isVerticalPrimary && liveShortsCaptureCooler) {
                        scaleCaptureForShortsCooler(
                            rawW = rawReqW,
                            rawH = rawReqH,
                            framingMode = liveFramingMode,
                            smartZoomPercent = liveSmartZoomPercent,
                            coolerEnabled = true,
                            outShortSidePx = primaryShortSidePx,
                            hasActiveLoupes = hasAnyConfiguredLoupe()
                        )
                    } else {
                        rawReqW to rawReqH
                    }
                    if (shouldAcceptCaptureResize(
                            isVerticalPrimary = isVerticalPrimary,
                            reqW = reqW,
                            reqH = reqH,
                            isVisible = capturedContentVisible,
                            currentCapW = activeCapW,
                            currentCapH = activeCapH
                        )
                    ) {
                        activeCapW = reqW
                        activeCapH = reqH
                        try {
                            st.setDefaultBufferSize(activeCapW, activeCapH)
                            synchronized(codecReleaseLock) {
                                virtualDisplay?.resize(activeCapW, activeCapH, densityDpi)
                            }
                            DiagnosticsLogger.log(
                                "CAPTURE_RESIZE",
                                "Adapted incoming game capture size seamlessly without interrupting stream.",
                                "capture=${activeCapW}x${activeCapH} -> stream=${outWidth}x${outHeight}"
                            )
                        } catch (_: Exception) {
                        }
                    }
                }

                if (pullNewTexture) {
                    st.updateTexImage()
                    st.getTransformMatrix(stMatrix)
                    val curTs = st.timestamp
                    if (curTs != lastSurfaceTsNs) {
                        lastSurfaceTsNs = curTs
                        freshFramesInWindow++
                    } else {
                        repeatedFramesTotal++
                    }
                } else if (sceneNow == "LIVE" && hasFirstFrame) {
                    repeatedFramesTotal++
                }

                val elapsedMs = monoMs - freshWindowStartMs
                if (elapsedMs >= 1000L) {
                    actualFreshCaptureFps = ((freshFramesInWindow * 1000L) / elapsedMs).toInt()
                    DiagnosticsLogger.freshCaptureFps = actualFreshCaptureFps
                    DiagnosticsLogger.repeatedFramesCount = repeatedFramesTotal
                    freshWindowStartMs = monoMs
                    freshFramesInWindow = 0

                    if (isVerticalPrimary &&
                        capturedContentVisible &&
                        activeCapW < activeCapH &&
                        isDisplayCurrentlyLandscape()
                    ) {
                        pendingCaptureResize.compareAndSet(null, panelLong to panelShort)
                    }
                }

                // SolEye™ Psychovisual Hardware ROI: immediate update on anchor/loupe/mode change + clean OFF reset
                if (primarySupportsRoi) {
                    val curRoiSig = buildCurrentRoiSignature(primaryOutW, primaryOutH, activeCapW, activeCapH)
                    val isOff = curRoiSig.startsWith("OFF:")
                    val sigChanged = (curRoiSig != lastRoiSig)
                    val periodicRefresh = !isOff && (monoMs - lastRoiPushMs > 4000L)
                    if (sigChanged || periodicRefresh) {
                        val wasPreviouslyActive = lastRoiSig.isNotEmpty() && !lastRoiSig.startsWith("OFF:")
                        lastRoiSig = curRoiSig
                        lastRoiPushMs = monoMs
                        videoCodecInstance?.let { activeCodec ->
                            if (isOff) {
                                if (wasPreviouslyActive) {
                                    pushSolEyeRoiRegions(
                                        activeCodec,
                                        listOf(RoiRegion(0, 0, primaryOutW, primaryOutH, 0))
                                    )
                                }
                            } else {
                                val regions = computeCurrentSolEyeRegions(primaryOutW, primaryOutH, activeCapW, activeCapH)
                                pushSolEyeRoiRegions(activeCodec, regions)
                            }
                        }
                    }
                }

                // Instant IDR sync on LIVE <-> BRB/STARTING_SOON/SECURITY_ALERT transitions (output remains strict CFR!)
                val sceneChanged = (sceneNow != prevSceneMode)
                if (sceneChanged) prevSceneMode = sceneNow
                if (shouldRequestPacingSyncFrame(
                        sceneChanged = sceneChanged,
                        fpsChanged = false,
                        effectiveFps = outputFps,
                        targetFps = targetFps,
                        elapsedSinceLastSyncMs = monoMs - lastWallKeyframePushMs,
                        keyframeIntervalSec = configuredKeyframeSec
                    )
                ) {
                    lastWallKeyframePushMs = monoMs
                    requestSyncFrame()
                }

                val curRev = SolSceneAssetStore.currentRevision()
                val assetDirty = (curRev != seenAssetRevision)
                if (assetDirty) {
                    seenAssetRevision = curRev
                    loadedSceneSlotKey = ""
                    overlayLoadAttemptedRev = -1
                    posterLoadAttemptedRev = -1
                    if (overlayTexId != 0) {
                        GlShaderBank.deleteTexture2d(overlayTexId)
                        overlayTexId = 0
                    }
                    if (posterTexId != 0) {
                        GlShaderBank.deleteTexture2d(posterTexId)
                        posterTexId = 0
                    }
                    if (pngTuberIdleTexId != 0) {
                        GlShaderBank.deleteTexture2d(pngTuberIdleTexId)
                        pngTuberIdleTexId = 0
                    }
                    if (pngTuberTalkTexId != 0) {
                        GlShaderBank.deleteTexture2d(pngTuberTalkTexId)
                        pngTuberTalkTexId = 0
                    }
                    loadedPngTuberGender = ""
                }

                // Release scene texture immediately when returning to LIVE
                if (sceneNow != "LIVE") {
                    val wantKey = if (sceneNow == "SECURITY_ALERT") {
                        "SECURITY_ALERT:$isVerticalPrimary:$securityAlertHeadline:$securityAlertSubtitle"
                    } else {
                        "$sceneNow:$isVerticalPrimary:${liveBannerText.trim()}"
                    }
                    if (sceneTexId == 0 || loadedSceneSlotKey != wantKey) {
                        if (sceneTexId != 0) GlShaderBank.deleteTexture2d(sceneTexId)
                        val bmp = if (sceneNow == "SECURITY_ALERT") {
                            buildSecurityAlertSlateBitmap(isVerticalPrimary)
                        } else {
                            val slot = if (sceneNow == "STARTING_SOON") {
                                SolSceneAssetStore.AssetSlot.STARTING_SOON
                            } else {
                                SolSceneAssetStore.AssetSlot.BRB_SCENE
                            }
                            SolSceneAssetStore.loadOrGenerateSceneBitmap(
                                context = context,
                                slot = slot,
                                isVertical = isVerticalPrimary,
                                customSubtitle = liveBannerText
                            )
                        }
                        sceneTexId = GlShaderBank.uploadBitmapTexture2d(bmp)
                        bmp.recycle()
                        loadedSceneSlotKey = wantKey
                    }
                } else if (sceneTexId != 0 || loadedSceneSlotKey.isNotEmpty()) {
                    GlShaderBank.deleteTexture2d(sceneTexId)
                    sceneTexId = 0
                    loadedSceneSlotKey = ""
                }

                if (liveOverlayImageEnabled) {
                    if (overlayTexId == 0 && overlayLoadAttemptedRev != curRev) {
                        overlayLoadAttemptedRev = curRev
                        SolSceneAssetStore.loadSavedBitmapForGl(context, SolSceneAssetStore.AssetSlot.OVERLAY_PNG)?.let { bmp ->
                            overlayBitmapW = max(1, bmp.width)
                            overlayBitmapH = max(1, bmp.height)
                            overlayTexId = GlShaderBank.uploadBitmapTexture2d(bmp)
                            bmp.recycle()
                        }
                    }
                } else {
                    if (overlayTexId != 0) {
                        GlShaderBank.deleteTexture2d(overlayTexId)
                        overlayTexId = 0
                    }
                    overlayLoadAttemptedRev = -1
                }

                val needPoster = (isVerticalPrimary || companionEglSurface != EGL14.EGL_NO_SURFACE) &&
                    liveShortsBackdropMode == "POSTER"
                if (needPoster) {
                    if (posterTexId == 0 && posterLoadAttemptedRev != curRev) {
                        posterLoadAttemptedRev = curRev
                        SolSceneAssetStore.loadSavedBitmapForGl(context, SolSceneAssetStore.AssetSlot.SHORTS_POSTER)?.let { bmp ->
                            posterTexId = GlShaderBank.uploadBitmapTexture2d(bmp)
                            bmp.recycle()
                        }
                    }
                } else {
                    if (posterTexId != 0) {
                        GlShaderBank.deleteTexture2d(posterTexId)
                        posterTexId = 0
                    }
                    posterLoadAttemptedRev = -1
                }

                // === 15 Hz Cached Low-Res 9:16 Blur FBO (Strictly SDR BLUR mode; updated BEFORE renderCompositePass) ===
                val hasVerticalTarget = isVerticalPrimary ||
                    (companionEglSurface != EGL14.EGL_NO_SURFACE && companionHeight > companionWidth && !companionPausedByThermal)
                val wantsBlurBackdrop = liveShortsBackdropMode == "BLUR" ||
                    (liveShortsBackdropMode == "POSTER" && posterTexId == 0)
                val needCachedBlurFbo = !actual10BitEgl &&
                    sceneNow == "LIVE" &&
                    hasFirstFrame &&
                    hasVerticalTarget &&
                    activeCapW > activeCapH &&
                    liveFramingMode != "FILL" &&
                    wantsBlurBackdrop

                if (needCachedBlurFbo) {
                    if (blurFboId == 0 || blurFboTexId == 0) {
                        val createdFbo = createLowResBlurFbo(BLUR_FBO_WIDTH, BLUR_FBO_HEIGHT)
                        blurFboId = createdFbo.first
                        blurFboTexId = createdFbo.second
                        lastBlurFboUpdateMs = 0L
                    }
                    val blurNeedsRefresh = blurFboId != 0 && blurFboTexId != 0 && (
                        lastBlurFboUpdateMs == 0L ||
                            monoMs - lastBlurFboUpdateMs >= BLUR_FBO_REFRESH_INTERVAL_MS ||
                            blurFboLastFlip != liveLandscapeFlip ||
                            blurFboLastSrcW != activeCapW ||
                            blurFboLastSrcH != activeCapH
                        )
                    if (blurNeedsRefresh) {
                        lastBlurFboUpdateMs = monoMs
                        blurFboLastFlip = liveLandscapeFlip
                        blurFboLastSrcW = activeCapW
                        blurFboLastSrcH = activeCapH
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFboId)
                        GLES20.glViewport(0, 0, BLUR_FBO_WIDTH, BLUR_FBO_HEIGHT)
                        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        computeFramingMatrixAndScaleRatio(
                            mvpMatrix,
                            activeCapW,
                            activeCapH,
                            BLUR_FBO_WIDTH,
                            BLUR_FBO_HEIGHT,
                            "FILL",
                            100,
                            liveLandscapeFlip,
                            0.0f
                        )
                        drawOesGameplayQuad(
                            h = oesHandles,
                            oesTexId = oesTexId,
                            mvp = mvpMatrix,
                            texMatrix = stMatrix,
                            verts = fullQuadVerts,
                            texCoords = oesTexCoords,
                            srcW = activeCapW,
                            srcH = activeCapH,
                            dstW = BLUR_FBO_WIDTH,
                            dstH = BLUR_FBO_HEIGHT,
                            scaleRatio = 1.0f,
                            isBlurPass = true,
                            coolModeActive = coolModeNow,
                            isHdr10 = false
                        )
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    }
                } else if (blurFboId != 0 || blurFboTexId != 0) {
                    releaseBlurFbo(blurFboId, blurFboTexId)
                    blurFboId = 0
                    blurFboTexId = 0
                    lastBlurFboUpdateMs = 0L
                }

                val wantBanner = liveBannerEnabled && liveBannerText.isNotBlank()
                val curBannerSig = if (wantBanner) "${liveBannerPosition}:${liveBannerText.trim()}" else ""
                if (wantBanner) {
                    if (curBannerSig != loadedBannerSig) {
                        if (bannerTexId != 0) GlShaderBank.deleteTexture2d(bannerTexId)
                        val bBmp = SolSceneAssetStore.buildLiveBannerBitmap(liveBannerText.trim())
                        bannerTexId = if (bBmp != null) {
                            val id = GlShaderBank.uploadBitmapTexture2d(bBmp)
                            bBmp.recycle()
                            id
                        } else 0
                        loadedBannerSig = curBannerSig
                    }
                } else if (bannerTexId != 0 || loadedBannerSig.isNotEmpty()) {
                    GlShaderBank.deleteTexture2d(bannerTexId)
                    bannerTexId = 0
                    loadedBannerSig = ""
                }

                // === Zero-Allocation SolHUD™ Texture (Dirty-String Upload Skip) ===
                if (liveHudTelemetryEnabled) {
                    if (hudTexId == 0 || monoMs - lastHudUpdateMs >= HUD_REFRESH_INTERVAL_MS) {
                        lastHudUpdateMs = monoMs
                        val shownFps = if (actualEncodedFps > 0) actualEncodedFps else outputFps
                        val rawMbps = if (actualEncodedBitrateBps > 0) {
                            actualEncodedBitrateBps / 1_000_000f
                        } else {
                            currentBitrateBps / 1_000_000f
                        }
                        hudSmoothedMbps = SolHudAndQrRenderer.smoothHudBitrateMbps(
                            previousMbps = hudSmoothedMbps,
                            currentMbps = rawMbps
                        )
                        val hudSig = buildHudDirtySignature(
                            fps = shownFps,
                            tempC = liveHudTempC,
                            mbps = hudSmoothedMbps,
                            isCoolMode = coolModeNow
                        )
                        if (hudTexId == 0 || hudSig != lastHudRenderSig) {
                            lastHudRenderSig = hudSig
                            val scratch = hudScratchBitmap ?: SolHudAndQrRenderer.createHudScratchBitmap().also {
                                hudScratchBitmap = it
                            }
                            SolHudAndQrRenderer.renderHudIntoBitmap(
                                target = scratch,
                                fps = shownFps,
                                tempC = liveHudTempC,
                                bitrateMbps = hudSmoothedMbps,
                                isCoolMode = coolModeNow
                            )
                            if (hudTexId == 0) {
                                hudTexId = GlShaderBank.uploadBitmapTexture2d(scratch)
                            } else {
                                GlShaderBank.updateBitmapTexture2d(hudTexId, scratch)
                            }
                        }
                    }
                } else {
                    if (hudTexId != 0) {
                        GlShaderBank.deleteTexture2d(hudTexId)
                        hudTexId = 0
                    }
                    hudScratchBitmap?.let { bmp ->
                        if (!bmp.isRecycled) bmp.recycle()
                        hudScratchBitmap = null
                    }
                    lastHudUpdateMs = 0L
                    lastHudRenderSig = ""
                    hudSmoothedMbps = 0f
                }

                // === Corner QR Code Overlay (GL_NEAREST for razor-sharp camera scanning) ===
                val wantQr = liveQrOverlayEnabled && liveQrOverlayText.isNotBlank()
                val curQrSig = if (wantQr) liveQrOverlayText.trim() else ""
                if (wantQr) {
                    if (curQrSig != loadedQrSig) {
                        if (qrTexId != 0) GlShaderBank.deleteTexture2d(qrTexId)
                        val qrBmp = SolHudAndQrRenderer.generateQrOverlayBitmap(curQrSig)
                        qrTexId = if (qrBmp != null) {
                            val id = GlShaderBank.uploadBitmapTexture2d(qrBmp, nearestFilter = true)
                            qrBmp.recycle()
                            id
                        } else 0
                        loadedQrSig = curQrSig
                    }
                } else if (qrTexId != 0 || loadedQrSig.isNotEmpty()) {
                    GlShaderBank.deleteTexture2d(qrTexId)
                    qrTexId = 0
                    loadedQrSig = ""
                }

                // === Zero-Camera 2-PNG PNGTuber Avatar (140ms hangover + smooth talk-hop) ===
                if (livePngTuberEnabled) {
                    val genderNow = liveVoiceGenderProfile
                    if (pngTuberIdleTexId == 0 || loadedPngTuberGender != genderNow) {
                        if (pngTuberIdleTexId != 0) {
                            GlShaderBank.deleteTexture2d(pngTuberIdleTexId)
                            pngTuberIdleTexId = 0
                        }
                        if (pngTuberTalkTexId != 0) {
                            GlShaderBank.deleteTexture2d(pngTuberTalkTexId)
                            pngTuberTalkTexId = 0
                        }
                        val (idleBmp, talkBmp) = SolSceneAssetStore.loadPngTuberPairForGl(context, genderNow)
                        pngTuberBmpW = max(1, idleBmp.width)
                        pngTuberBmpH = max(1, idleBmp.height)
                        pngTuberIdleTexId = GlShaderBank.uploadBitmapTexture2d(idleBmp)
                        idleBmp.recycle()
                        if (talkBmp != null) {
                            pngTuberTalkTexId = GlShaderBank.uploadBitmapTexture2d(talkBmp)
                            talkBmp.recycle()
                        }
                        loadedPngTuberGender = genderNow
                    }
                    if (liveVoiceSpeaking) {
                        lastVoiceActiveMs = monoMs
                    }
                    val talkingNow = liveVoiceSpeaking || (monoMs - lastVoiceActiveMs < PNGTUBER_TALK_HOLD_MS)
                    val targetBounce = if (talkingNow) 1.0f else 0.0f
                    pngTuberBounceFrac += (targetBounce - pngTuberBounceFrac) * 0.35f
                } else {
                    if (pngTuberIdleTexId != 0) {
                        GlShaderBank.deleteTexture2d(pngTuberIdleTexId)
                        pngTuberIdleTexId = 0
                    }
                    if (pngTuberTalkTexId != 0) {
                        GlShaderBank.deleteTexture2d(pngTuberTalkTexId)
                        pngTuberTalkTexId = 0
                    }
                    loadedPngTuberGender = ""
                    pngTuberBounceFrac = 0f
                }

                val activePngTuberTexId = if (!livePngTuberEnabled || pngTuberIdleTexId == 0) {
                    0
                } else if ((liveVoiceSpeaking || (monoMs - lastVoiceActiveMs < PNGTUBER_TALK_HOLD_MS)) && pngTuberTalkTexId != 0) {
                    pngTuberTalkTexId
                } else {
                    pngTuberIdleTexId
                }

                // SolPhaseLock™ 2.0 Rational PTS: exact 60.000/30.000 FPS cadence with >65ms stall snap
                val nowRelNs = max(1_000L, System.nanoTime() - originTimeNs)
                val (ptsNs, nextRationalState) = computeRationalPtsNs(
                    state = rationalPtsState,
                    nowRelNs = nowRelNs,
                    outputFps = outputFps
                )
                rationalPtsState = nextRationalState

                renderCompositePass(
                    oesHandles = oesHandles,
                    rgbaHandles = rgbaHandles,
                    oesTexId = oesTexId,
                    sceneNow = sceneNow,
                    sceneTexId = sceneTexId,
                    posterTexId = posterTexId,
                    cachedBlurTexId = blurFboTexId,
                    overlayTexId = overlayTexId,
                    overlayBmpW = overlayBitmapW,
                    overlayBmpH = overlayBitmapH,
                    hudTexId = hudTexId,
                    qrTexId = qrTexId,
                    pngTuberTexId = activePngTuberTexId,
                    pngTuberBmpW = pngTuberBmpW,
                    pngTuberBmpH = pngTuberBmpH,
                    pngTuberBounceFrac = pngTuberBounceFrac,
                    bannerTexId = bannerTexId,
                    hasFirstFrame = hasFirstFrame,
                    coolModeActive = coolModeNow,
                    srcW = activeCapW,
                    srcH = activeCapH,
                    dstW = outWidth,
                    dstH = outHeight,
                    isHdr10Surface = actual10BitEgl,
                    fullQuadVerts = fullQuadVerts,
                    bannerTopVerts = bannerTopVerts,
                    bannerBottomVerts = bannerBottomVerts,
                    loupeQuadVerts = loupeQuadVerts,
                    loupeTexCoords = loupeTexCoords,
                    oesTexCoords = oesTexCoords,
                    bitmapTexCoords = bitmapTexCoords,
                    stMatrix = stMatrix,
                    mvpMatrix = mvpMatrix,
                    overlayMvpMatrix = overlayMvpMatrix,
                    identityMvp = identityMvp
                )
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
                val primarySwapOk = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                if (!primarySwapOk) {
                    consecutivePrimaryEglErrors++
                    if (consecutivePrimaryEglErrors >= 3) {
                        throw IllegalStateException("Primary eglSwapBuffers failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                    }
                } else {
                    consecutivePrimaryEglErrors = 0
                }

                // Async 1-Tap Clean Screenshot (runs AFTER eglSwapBuffers via temporary offscreen RGBA8 SDR FBO)
                val shotCallback = pendingScreenshotCallback.getAndSet(null)
                if (shotCallback != null) {
                    captureCleanFboScreenshot(
                        oesHandles = oesHandles,
                        rgbaHandles = rgbaHandles,
                        oesTexId = oesTexId,
                        sceneNow = sceneNow,
                        sceneTexId = sceneTexId,
                        posterTexId = posterTexId,
                        cachedBlurTexId = blurFboTexId,
                        overlayTexId = overlayTexId,
                        overlayBmpW = overlayBitmapW,
                        overlayBmpH = overlayBitmapH,
                        hudTexId = hudTexId,
                        qrTexId = qrTexId,
                        pngTuberTexId = activePngTuberTexId,
                        pngTuberBmpW = pngTuberBmpW,
                        pngTuberBmpH = pngTuberBmpH,
                        pngTuberBounceFrac = pngTuberBounceFrac,
                        bannerTexId = bannerTexId,
                        hasFirstFrame = hasFirstFrame,
                        srcW = activeCapW,
                        srcH = activeCapH,
                        primaryW = outWidth,
                        primaryH = outHeight,
                        glClientVer = glClientVer,
                        fullQuadVerts = fullQuadVerts,
                        bannerTopVerts = bannerTopVerts,
                        bannerBottomVerts = bannerBottomVerts,
                        loupeQuadVerts = loupeQuadVerts,
                        loupeTexCoords = loupeTexCoords,
                        oesTexCoords = oesTexCoords,
                        bitmapTexCoords = bitmapTexCoords,
                        stMatrix = stMatrix,
                        mvpMatrix = mvpMatrix,
                        overlayMvpMatrix = overlayMvpMatrix,
                        identityMvp = identityMvp,
                        onComplete = shotCallback
                    )
                }

                if (companionEglSurface != EGL14.EGL_NO_SURFACE && !companionPausedByThermal) {
                    val compCurrentOk = EGL14.eglMakeCurrent(eglDisplay, companionEglSurface, companionEglSurface, eglContext)
                    if (!compCurrentOk) {
                        DiagnosticsLogger.log("DUAL_ERR", "Companion EGL makeCurrent failed; stopping secondary companion target.")
                        try { EGL14.eglDestroySurface(eglDisplay, companionEglSurface) } catch (_: Exception) {}
                        companionEglSurface = EGL14.EGL_NO_SURFACE
                        onCompanionPipelineStopped?.invoke("Companion EGL makeCurrent failed")
                    } else {
                        renderCompositePass(
                            oesHandles = oesHandles,
                            rgbaHandles = rgbaHandles,
                            oesTexId = oesTexId,
                            sceneNow = sceneNow,
                            sceneTexId = sceneTexId,
                            posterTexId = posterTexId,
                            cachedBlurTexId = blurFboTexId,
                            overlayTexId = overlayTexId,
                            overlayBmpW = overlayBitmapW,
                            overlayBmpH = overlayBitmapH,
                            hudTexId = hudTexId,
                            qrTexId = qrTexId,
                            pngTuberTexId = activePngTuberTexId,
                            pngTuberBmpW = pngTuberBmpW,
                            pngTuberBmpH = pngTuberBmpH,
                            pngTuberBounceFrac = pngTuberBounceFrac,
                            bannerTexId = bannerTexId,
                            hasFirstFrame = hasFirstFrame,
                            coolModeActive = coolModeNow,
                            srcW = activeCapW,
                            srcH = activeCapH,
                            dstW = companionWidth,
                            dstH = companionHeight,
                            isHdr10Surface = false,
                            fullQuadVerts = fullQuadVerts,
                            bannerTopVerts = bannerTopVerts,
                            bannerBottomVerts = bannerBottomVerts,
                            loupeQuadVerts = loupeQuadVerts,
                            loupeTexCoords = loupeTexCoords,
                            oesTexCoords = oesTexCoords,
                            bitmapTexCoords = bitmapTexCoords,
                            stMatrix = stMatrix,
                            mvpMatrix = mvpMatrix,
                            overlayMvpMatrix = overlayMvpMatrix,
                            identityMvp = identityMvp
                        )
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, companionEglSurface, ptsNs)
                        val compSwapOk = EGL14.eglSwapBuffers(eglDisplay, companionEglSurface)
                        if (!compSwapOk) {
                            DiagnosticsLogger.log("DUAL_ERR", "Companion EGL swapBuffers failed; stopping secondary companion target.")
                            try { EGL14.eglDestroySurface(eglDisplay, companionEglSurface) } catch (_: Exception) {}
                            companionEglSurface = EGL14.EGL_NO_SURFACE
                            onCompanionPipelineStopped?.invoke("Companion EGL swapBuffers failed")
                        }
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && adpfSession != null) {
                    try {
                        adpfSession.reportActualWorkDuration(System.nanoTime() - workStartNs)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (e: Exception) {
            if (!initNotified) {
                initNotified = true
                onEglInitialized(
                    EglInitResult(
                        primaryReady = false,
                        companionReady = false,
                        actualGlMajor = 2,
                        actualIs10Bit = false,
                        engineSummary = "EGL Error"
                    )
                )
            }
            if (isRunning) {
                val msg = "Video OpenGL render loop interrupted (${e.javaClass.simpleName}: ${e.message ?: "unknown"})."
                DiagnosticsLogger.log("GL_ERR", msg, e.javaClass.name)
                onFatalPipelineError?.invoke(msg)
            }
        } finally {
            renderThread = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { adpfSession?.close() } catch (_: Throwable) {}
            }
            releaseVirtualDisplaySafely()
            try { captureSurface?.release() } catch (_: Exception) {}
            try { surfaceTexture?.release() } catch (_: Exception) {}

            releaseBlurFbo(blurFboId, blurFboTexId)
            GlShaderBank.deleteTexture2d(sceneTexId)
            GlShaderBank.deleteTexture2d(overlayTexId)
            GlShaderBank.deleteTexture2d(posterTexId)
            GlShaderBank.deleteTexture2d(bannerTexId)
            GlShaderBank.deleteTexture2d(hudTexId)
            GlShaderBank.deleteTexture2d(qrTexId)
            GlShaderBank.deleteTexture2d(pngTuberIdleTexId)
            GlShaderBank.deleteTexture2d(pngTuberTalkTexId)
            hudScratchBitmap?.let { bmp ->
                try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
            }
            if (oesTexId != 0) {
                try { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) } catch (_: Exception) {}
            }
            if (oesProg != 0) {
                try { GLES20.glDeleteProgram(oesProg) } catch (_: Exception) {}
            }
            if (rgbaProg != 0) {
                try { GLES20.glDeleteProgram(rgbaProg) } catch (_: Exception) {}
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (companionEglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, companionEglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            try { encoderInputSurface.release() } catch (_: Exception) {}
            try { companionInputSurface?.release() } catch (_: Exception) {}
        }
    }

    private fun createLowResBlurFbo(w: Int, h: Int): Pair<Int, Int> {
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
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                w,
                h,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                texId,
                0
            )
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

    private fun releaseBlurFbo(fboId: Int, texId: Int) {
        if (fboId != 0) {
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D,
                    0,
                    0
                )
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            } catch (_: Exception) {
            }
        }
        if (texId != 0) {
            GlShaderBank.deleteTexture2d(texId)
        }
    }

    /**
     * Renders a clean, pill-free RGBA8 SDR frame into a temporary offscreen FBO (clamped <=1080p,
     * max 7.91 MiB), reads back pixels, invalidates TBDR attachments (GLES 3.0), detaches + destroys
     * the FBO and flushes driver pages immediately (0 MB retained VRAM), then saves JPEG off-thread.
     */
    private fun captureCleanFboScreenshot(
        oesHandles: GlShaderBank.OesHandles,
        rgbaHandles: GlShaderBank.Rgba2dHandles,
        oesTexId: Int,
        sceneNow: String,
        sceneTexId: Int,
        posterTexId: Int,
        cachedBlurTexId: Int,
        overlayTexId: Int,
        overlayBmpW: Int,
        overlayBmpH: Int,
        hudTexId: Int,
        qrTexId: Int,
        pngTuberTexId: Int,
        pngTuberBmpW: Int,
        pngTuberBmpH: Int,
        pngTuberBounceFrac: Float,
        bannerTexId: Int,
        hasFirstFrame: Boolean,
        srcW: Int,
        srcH: Int,
        primaryW: Int,
        primaryH: Int,
        glClientVer: Int,
        fullQuadVerts: FloatBuffer,
        bannerTopVerts: FloatBuffer,
        bannerBottomVerts: FloatBuffer,
        loupeQuadVerts: FloatBuffer,
        loupeTexCoords: FloatBuffer,
        oesTexCoords: FloatBuffer,
        bitmapTexCoords: FloatBuffer,
        stMatrix: FloatArray,
        mvpMatrix: FloatArray,
        overlayMvpMatrix: FloatArray,
        identityMvp: FloatArray,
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
            if (fboId == 0 || texId == 0) {
                throw IllegalStateException("Could not allocate screenshot FBO.")
            }

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                shotW,
                shotH,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
            )

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                texId,
                0
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Screenshot FBO incomplete (status=0x${Integer.toHexString(status)})")
            }

            renderCompositePass(
                oesHandles = oesHandles,
                rgbaHandles = rgbaHandles,
                oesTexId = oesTexId,
                sceneNow = sceneNow,
                sceneTexId = sceneTexId,
                posterTexId = posterTexId,
                cachedBlurTexId = cachedBlurTexId,
                overlayTexId = overlayTexId,
                overlayBmpW = overlayBmpW,
                overlayBmpH = overlayBmpH,
                hudTexId = hudTexId,
                qrTexId = qrTexId,
                pngTuberTexId = pngTuberTexId,
                pngTuberBmpW = pngTuberBmpW,
                pngTuberBmpH = pngTuberBmpH,
                pngTuberBounceFrac = pngTuberBounceFrac,
                bannerTexId = bannerTexId,
                hasFirstFrame = hasFirstFrame,
                coolModeActive = false,
                srcW = srcW,
                srcH = srcH,
                dstW = shotW,
                dstH = shotH,
                isHdr10Surface = false,
                fullQuadVerts = fullQuadVerts,
                bannerTopVerts = bannerTopVerts,
                bannerBottomVerts = bannerBottomVerts,
                loupeQuadVerts = loupeQuadVerts,
                loupeTexCoords = loupeTexCoords,
                oesTexCoords = oesTexCoords,
                bitmapTexCoords = bitmapTexCoords,
                stMatrix = stMatrix,
                mvpMatrix = mvpMatrix,
                overlayMvpMatrix = overlayMvpMatrix,
                identityMvp = identityMvp
            )

            val readBuf = ByteBuffer.allocateDirect(shotW * shotH * 4).order(ByteOrder.nativeOrder())
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4)
            GLES20.glReadPixels(0, 0, shotW, shotH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuf)
            readBuf.rewind()
            val bytes = ByteArray(shotW * shotH * 4)
            readBuf.get(bytes)
            rgbaBytes = bytes

            if (glClientVer >= 3) {
                try {
                    GLES30.glInvalidateFramebuffer(
                        GLES30.GL_FRAMEBUFFER,
                        1,
                        intArrayOf(GLES30.GL_COLOR_ATTACHMENT0),
                        0
                    )
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            captureError = t
        } finally {
            if (fboIds[0] != 0) {
                try {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                    GLES20.glFramebufferTexture2D(
                        GLES20.GL_FRAMEBUFFER,
                        GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D,
                        0,
                        0
                    )
                } catch (_: Exception) {}
            }
            try { GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0) } catch (_: Exception) {}
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Exception) {}
            try { GLES20.glViewport(0, 0, primaryW, primaryH) } catch (_: Exception) {}
            if (texIds[0] != 0) {
                try { GLES20.glDeleteTextures(1, texIds, 0) } catch (_: Exception) {}
            }
            if (fboIds[0] != 0) {
                try { GLES20.glDeleteFramebuffers(1, fboIds, 0) } catch (_: Exception) {}
            }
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

        val appCtx = context.applicationContext
        Thread({
            val res = try {
                SolHudAndQrRenderer.saveRgbaScreenshotToMediaStore(appCtx, capturedBytes, shotW, shotH)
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

    private fun renderCompositePass(
        oesHandles: GlShaderBank.OesHandles,
        rgbaHandles: GlShaderBank.Rgba2dHandles,
        oesTexId: Int,
        sceneNow: String,
        sceneTexId: Int,
        posterTexId: Int,
        cachedBlurTexId: Int,
        overlayTexId: Int,
        overlayBmpW: Int,
        overlayBmpH: Int,
        hudTexId: Int,
        qrTexId: Int,
        pngTuberTexId: Int,
        pngTuberBmpW: Int,
        pngTuberBmpH: Int,
        pngTuberBounceFrac: Float,
        bannerTexId: Int,
        hasFirstFrame: Boolean,
        coolModeActive: Boolean,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        isHdr10Surface: Boolean,
        fullQuadVerts: FloatBuffer,
        bannerTopVerts: FloatBuffer,
        bannerBottomVerts: FloatBuffer,
        loupeQuadVerts: FloatBuffer,
        loupeTexCoords: FloatBuffer,
        oesTexCoords: FloatBuffer,
        bitmapTexCoords: FloatBuffer,
        stMatrix: FloatArray,
        mvpMatrix: FloatArray,
        overlayMvpMatrix: FloatArray,
        identityMvp: FloatArray
    ) {
        GLES20.glViewport(0, 0, dstW, dstH)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glClearColor(0.02f, 0.03f, 0.05f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (sceneNow != "LIVE") {
            if (sceneTexId != 0) {
                drawRgbaQuad(
                    h = rgbaHandles,
                    texId = sceneTexId,
                    mvp = identityMvp,
                    verts = fullQuadVerts,
                    texCoords = bitmapTexCoords,
                    enableBlend = false,
                    isHdr10 = isHdr10Surface
                )
            }
            return
        }

        if (!hasFirstFrame) return

        val dstIsVertical = dstH > dstW
        val srcIsLandscape = srcW > srcH
        val framing = liveFramingMode
        val zoomPct = liveSmartZoomPercent
        val srcAspect = max(1, srcW).toFloat() / max(1, srcH).toFloat()
        val dstAspect = max(1, dstW).toFloat() / max(1, dstH).toFloat()

        val activeZoom = if (framing == "SMART") (zoomPct.coerceIn(100, 250) / 100.0f) else 1.0f
        val sharpScaleY = if (dstIsVertical && srcIsLandscape && framing != "FILL") {
            ((dstAspect / srcAspect) * activeZoom).coerceIn(0.10f, 1.50f)
        } else {
            1.0f
        }
        val shortsTranslateY = computeShortsVerticalOffsetNdc(
            isVerticalDst = dstIsVertical,
            isLandscapeSrc = srcIsLandscape,
            framingMode = framing,
            sharpScaleY = sharpScaleY,
            anchorMode = liveShortsVerticalAnchor
        )

        if (dstIsVertical && srcIsLandscape && framing != "FILL") {
            val needBlurBackdrop = liveShortsBackdropMode == "BLUR" ||
                (liveShortsBackdropMode == "POSTER" && posterTexId == 0)

            if (liveShortsBackdropMode == "POSTER" && posterTexId != 0) {
                drawRgbaQuad(
                    h = rgbaHandles,
                    texId = posterTexId,
                    mvp = identityMvp,
                    verts = fullQuadVerts,
                    texCoords = bitmapTexCoords,
                    enableBlend = false,
                    isHdr10 = isHdr10Surface
                )
            } else if (needBlurBackdrop && sharpScaleY < 0.998f) {
                val bottomNdc = (shortsTranslateY - sharpScaleY).coerceIn(-1.0f, 1.0f)
                val topNdc = (shortsTranslateY + sharpScaleY).coerceIn(-1.0f, 1.0f)
                val bottomEdgePx = (((bottomNdc + 1.0f) * 0.5f * dstH).roundToInt() + 4).coerceIn(0, dstH)
                val topStartPx = (((topNdc + 1.0f) * 0.5f * dstH).roundToInt() - 4).coerceIn(0, dstH)
                val topBarH = (dstH - topStartPx).coerceIn(0, dstH)

                val useCachedBlurBlit = !isHdr10Surface && cachedBlurTexId != 0
                if (!useCachedBlurBlit) {
                    computeFramingMatrixAndScaleRatio(mvpMatrix, srcW, srcH, dstW, dstH, "FILL", 100, liveLandscapeFlip, 0.0f)
                }

                GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
                if (bottomEdgePx > 0) {
                    GLES20.glScissor(0, 0, dstW, bottomEdgePx)
                    if (useCachedBlurBlit) {
                        // Upright FBO coordinates (oesTexCoords, NOT inverted bitmapTexCoords)
                        drawRgbaQuad(
                            h = rgbaHandles,
                            texId = cachedBlurTexId,
                            mvp = identityMvp,
                            verts = fullQuadVerts,
                            texCoords = oesTexCoords,
                            enableBlend = false,
                            isHdr10 = false
                        )
                    } else {
                        drawOesGameplayQuad(
                            h = oesHandles,
                            oesTexId = oesTexId,
                            mvp = mvpMatrix,
                            texMatrix = stMatrix,
                            verts = fullQuadVerts,
                            texCoords = oesTexCoords,
                            srcW = srcW,
                            srcH = srcH,
                            dstW = dstW,
                            dstH = dstH,
                            scaleRatio = 1.0f,
                            isBlurPass = true,
                            coolModeActive = coolModeActive,
                            isHdr10 = isHdr10Surface
                        )
                    }
                }
                if (topBarH > 0) {
                    GLES20.glScissor(0, topStartPx, dstW, topBarH)
                    if (useCachedBlurBlit) {
                        drawRgbaQuad(
                            h = rgbaHandles,
                            texId = cachedBlurTexId,
                            mvp = identityMvp,
                            verts = fullQuadVerts,
                            texCoords = oesTexCoords,
                            enableBlend = false,
                            isHdr10 = false
                        )
                    } else {
                        drawOesGameplayQuad(
                            h = oesHandles,
                            oesTexId = oesTexId,
                            mvp = mvpMatrix,
                            texMatrix = stMatrix,
                            verts = fullQuadVerts,
                            texCoords = oesTexCoords,
                            srcW = srcW,
                            srcH = srcH,
                            dstW = dstW,
                            dstH = dstH,
                            scaleRatio = 1.0f,
                            isBlurPass = true,
                            coolModeActive = coolModeActive,
                            isHdr10 = isHdr10Surface
                        )
                    }
                }
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            }
        }

        // 1. Game Frame + SolClarity™ Ultra 2.2 (FP16 OKLab Vivid 3.0 + AgX + SolPulse™ + R2 Dither + HLG10)
        val mainScaleRatio = computeFramingMatrixAndScaleRatio(
            mvp = mvpMatrix,
            srcW = srcW,
            srcH = srcH,
            dstW = dstW,
            dstH = dstH,
            mode = framing,
            smartZoomPct = zoomPct,
            flipDeg = liveLandscapeFlip,
            translateNdcY = shortsTranslateY
        )
        drawOesGameplayQuad(
            h = oesHandles,
            oesTexId = oesTexId,
            mvp = mvpMatrix,
            texMatrix = stMatrix,
            verts = fullQuadVerts,
            texCoords = oesTexCoords,
            srcW = srcW,
            srcH = srcH,
            dstW = dstW,
            dstH = dstH,
            scaleRatio = mainScaleRatio,
            isBlurPass = false,
            coolModeActive = coolModeActive,
            isHdr10 = isHdr10Surface
        )

        // Shared 9:16 Top-Area Safe-Stack Calculation (Row 1 Pro Overlays + Row 2 55%/38% Loupes)
        val allowLoupes = dstIsVertical && srcIsLandscape && framing != "FILL"
        val scoreCrop = if (allowLoupes) {
            resolveShortsLoupeSourceCrop(liveShortsScoreLoupe, isMinimap = false)
        } else {
            null
        }
        val minimapSuppressed = isMinimapLoupeSuppressedByShield(
            minimapLoupe = liveShortsMinimapLoupe,
            shieldEnabled = liveMinimapShieldEnabled,
            shieldCorner = liveMinimapShieldCorner
        )
        val minimapCrop = if (allowLoupes && !minimapSuppressed) {
            resolveShortsLoupeSourceCrop(liveShortsMinimapLoupe, isMinimap = true)
        } else {
            null
        }
        val gameTopNdc = if (allowLoupes) {
            (shortsTranslateY + sharpScaleY).coerceIn(-0.60f, 0.92f)
        } else {
            1.0f
        }
        val shortsTopLayout = if (dstIsVertical) {
            SolHudAndQrRenderer.computeShortsTopLayout(
                dstW = dstW,
                dstH = dstH,
                gameTopNdc = gameTopNdc,
                hasScoreLoupe = scoreCrop != null,
                hasMinimapLoupe = minimapCrop != null,
                loupesPaused = liveShortsLoupesPaused,
                shortsHeaderLayout = liveShortsHeaderLayout,
                hudEnabled = hudTexId != 0,
                qrEnabled = qrTexId != 0,
                pngTuberEnabled = pngTuberTexId != 0,
                pngTuberAspect = max(1, pngTuberBmpW).toFloat() / max(1, pngTuberBmpH).toFloat(),
                pngTuberBounceNdc = pngTuberBounceFrac * 0.014f
            )
        } else {
            null
        }

        // 1b. SolShorts™ Zero-Copy Tactical HUD Loupes (55% Left Score+Feed + 38% Right Minimap)
        if (shortsTopLayout != null && shortsTopLayout.hasLoupeBand) {
            if (scoreCrop != null) {
                val cropAspect = ((scoreCrop.x1 - scoreCrop.x0) * srcW) /
                    max(1f, (scoreCrop.yBot - scoreCrop.yTop) * srcH)
                val destRect = computeShortsLoupeDestNdc(
                    slotLeftNdc = shortsTopLayout.scoreSlotLeftNdc,
                    slotRightNdc = shortsTopLayout.scoreSlotRightNdc,
                    slotBottomNdc = shortsTopLayout.loupeBottomNdc,
                    slotTopNdc = shortsTopLayout.loupeTopNdc,
                    cropAspect = cropAspect,
                    dstAspect = dstAspect,
                    alignRight = false
                )
                if (destRect != null) {
                    drawTacticalLoupe(
                        oesHandles = oesHandles,
                        oesTexId = oesTexId,
                        stMatrix = stMatrix,
                        identityMvp = identityMvp,
                        loupeQuadVerts = loupeQuadVerts,
                        loupeTexCoords = loupeTexCoords,
                        crop = scoreCrop,
                        dest = destRect,
                        flipDeg = liveLandscapeFlip,
                        srcW = srcW,
                        srcH = srcH,
                        dstW = dstW,
                        dstH = dstH,
                        coolModeActive = coolModeActive,
                        isHdr10 = isHdr10Surface
                    )
                }
            }
            if (minimapCrop != null) {
                val cropAspect = ((minimapCrop.x1 - minimapCrop.x0) * srcW) /
                    max(1f, (minimapCrop.yBot - minimapCrop.yTop) * srcH)
                val destRect = computeShortsLoupeDestNdc(
                    slotLeftNdc = shortsTopLayout.minimapSlotLeftNdc,
                    slotRightNdc = shortsTopLayout.minimapSlotRightNdc,
                    slotBottomNdc = shortsTopLayout.loupeBottomNdc,
                    slotTopNdc = shortsTopLayout.loupeTopNdc,
                    cropAspect = cropAspect,
                    dstAspect = dstAspect,
                    alignRight = true
                )
                if (destRect != null) {
                    drawTacticalLoupe(
                        oesHandles = oesHandles,
                        oesTexId = oesTexId,
                        stMatrix = stMatrix,
                        identityMvp = identityMvp,
                        loupeQuadVerts = loupeQuadVerts,
                        loupeTexCoords = loupeTexCoords,
                        crop = minimapCrop,
                        dest = destRect,
                        flipDeg = liveLandscapeFlip,
                        srcW = srcW,
                        srcH = srcH,
                        dstW = dstW,
                        dstH = dstH,
                        coolModeActive = coolModeActive,
                        isHdr10 = isHdr10Surface
                    )
                }
            }
        }

        // 2. Privacy Blur (5-Tap Rotated Kawase Blur — Minimap Shield + Independent Keyboard Blur)
        if (liveMinimapShieldEnabled) {
            val (scX, scY, boxW, boxH) = resolvePrivacyBlurRect(dstW, dstH, liveMinimapShieldCorner)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(scX, scY, boxW, boxH)
            drawOesGameplayQuad(
                h = oesHandles,
                oesTexId = oesTexId,
                mvp = mvpMatrix,
                texMatrix = stMatrix,
                verts = fullQuadVerts,
                texCoords = oesTexCoords,
                srcW = srcW,
                srcH = srcH,
                dstW = dstW,
                dstH = dstH,
                scaleRatio = 1.0f,
                isBlurPass = true,
                coolModeActive = coolModeActive,
                isHdr10 = isHdr10Surface
            )
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }

        if (keyboardBlurActive && !(liveMinimapShieldEnabled && liveMinimapShieldCorner == "KEYBOARD")) {
            val kbH = (dstH * 0.54f).roundToInt().coerceIn(64, dstH)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(0, 0, dstW, kbH)
            drawOesGameplayQuad(
                h = oesHandles,
                oesTexId = oesTexId,
                mvp = mvpMatrix,
                texMatrix = stMatrix,
                verts = fullQuadVerts,
                texCoords = oesTexCoords,
                srcW = srcW,
                srcH = srcH,
                dstW = dstW,
                dstH = dstH,
                scaleRatio = 1.0f,
                isBlurPass = true,
                coolModeActive = coolModeActive,
                isHdr10 = isHdr10Surface
            )
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }

        // 3. .PNG Stream Frame / Logo Overlay
        if (overlayTexId != 0) {
            val posMode = liveOverlayPosition
            if (posMode == "FULL") {
                drawRgbaQuad(
                    h = rgbaHandles,
                    texId = overlayTexId,
                    mvp = identityMvp,
                    verts = fullQuadVerts,
                    texCoords = bitmapTexCoords,
                    enableBlend = true,
                    isHdr10 = isHdr10Surface
                )
            } else {
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    mvp = overlayMvpMatrix,
                    bmpW = overlayBmpW,
                    bmpH = overlayBmpH,
                    dstW = dstW,
                    dstH = dstH,
                    corner = posMode,
                    maxHeightFrac = 0.18f,
                    maxWidthFrac = 0.22f
                )
                drawRgbaQuad(
                    h = rgbaHandles,
                    texId = overlayTexId,
                    mvp = overlayMvpMatrix,
                    verts = fullQuadVerts,
                    texCoords = bitmapTexCoords,
                    enableBlend = true,
                    isHdr10 = isHdr10Surface
                )
            }
        }

        // 4. Pro Broadcast Overlays (SolHUD™, Corner QR, PNGTuber) — zero-overlap Shorts Pro Header in 9:16
        val activeShortsHeader = if (dstIsVertical && liveShortsHeaderLayout) shortsTopLayout else null

        if (hudTexId != 0) {
            val hdrHudRect = activeShortsHeader?.hudRect
            if (hdrHudRect != null) {
                SolHudAndQrRenderer.computeRectQuadMvp(overlayMvpMatrix, hdrHudRect)
            } else {
                val maxH = if (dstIsVertical) 0.042f else 0.062f
                val maxW = if (dstIsVertical) 0.52f else 0.30f
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    mvp = overlayMvpMatrix,
                    bmpW = SolHudAndQrRenderer.HUD_WIDTH_PX,
                    bmpH = SolHudAndQrRenderer.HUD_HEIGHT_PX,
                    dstW = dstW,
                    dstH = dstH,
                    corner = liveHudTelemetryCorner,
                    maxHeightFrac = maxH,
                    maxWidthFrac = maxW
                )
            }
            drawRgbaQuad(
                h = rgbaHandles,
                texId = hudTexId,
                mvp = overlayMvpMatrix,
                verts = fullQuadVerts,
                texCoords = bitmapTexCoords,
                enableBlend = true,
                isHdr10 = isHdr10Surface
            )
        }

        if (qrTexId != 0) {
            val hdrQrRect = activeShortsHeader?.qrRect
            if (hdrQrRect != null) {
                SolHudAndQrRenderer.computeRectQuadMvp(overlayMvpMatrix, hdrQrRect)
            } else {
                val qrMaxH = if (dstIsVertical) 0.13f else 0.18f
                val qrMaxW = if (dstIsVertical) 0.24f else 0.14f
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    mvp = overlayMvpMatrix,
                    bmpW = SolHudAndQrRenderer.QR_SIZE_PX,
                    bmpH = SolHudAndQrRenderer.QR_SIZE_PX,
                    dstW = dstW,
                    dstH = dstH,
                    corner = liveQrOverlayCorner,
                    maxHeightFrac = qrMaxH,
                    maxWidthFrac = qrMaxW
                )
            }
            drawRgbaQuad(
                h = rgbaHandles,
                texId = qrTexId,
                mvp = overlayMvpMatrix,
                verts = fullQuadVerts,
                texCoords = bitmapTexCoords,
                enableBlend = true,
                isHdr10 = isHdr10Surface
            )
        }

        if (pngTuberTexId != 0) {
            val hdrAvatarRect = activeShortsHeader?.pngTuberRect
            if (hdrAvatarRect != null) {
                SolHudAndQrRenderer.computeRectQuadMvp(overlayMvpMatrix, hdrAvatarRect)
            } else {
                val sizeFrac = (livePngTuberSizePercent.coerceIn(12, 30) / 100.0f) * (if (dstIsVertical) 0.78f else 1.0f)
                val hopNdcY = pngTuberBounceFrac * 0.032f
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    mvp = overlayMvpMatrix,
                    bmpW = pngTuberBmpW,
                    bmpH = pngTuberBmpH,
                    dstW = dstW,
                    dstH = dstH,
                    corner = livePngTuberCorner,
                    maxHeightFrac = sizeFrac,
                    maxWidthFrac = if (dstIsVertical) 0.34f else 0.24f,
                    extraOffsetY = hopNdcY
                )
            }
            drawRgbaQuad(
                h = rgbaHandles,
                texId = pngTuberTexId,
                mvp = overlayMvpMatrix,
                verts = fullQuadVerts,
                texCoords = bitmapTexCoords,
                enableBlend = true,
                isHdr10 = isHdr10Surface
            )
        }

        // 5. Live Text Banner (topmost layer)
        if (bannerTexId != 0) {
            val bannerVerts = if (liveBannerPosition == "BOTTOM") bannerBottomVerts else bannerTopVerts
            drawRgbaQuad(
                h = rgbaHandles,
                texId = bannerTexId,
                mvp = identityMvp,
                verts = bannerVerts,
                texCoords = bitmapTexCoords,
                enableBlend = true,
                isHdr10 = isHdr10Surface
            )
        }
    }

    /**
     * Draws one zero-copy Tactical HUD Loupe cropped straight from [oesTexId] with a crisp 2px cyan border
     * (converted via exact ITU-R BT.2408 75% HLG BT.2020 when HDR10 is active).
     */
    private fun drawTacticalLoupe(
        oesHandles: GlShaderBank.OesHandles,
        oesTexId: Int,
        stMatrix: FloatArray,
        identityMvp: FloatArray,
        loupeQuadVerts: FloatBuffer,
        loupeTexCoords: FloatBuffer,
        crop: CropUvRect,
        dest: NdcRect,
        flipDeg: Int,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        coolModeActive: Boolean,
        isHdr10: Boolean
    ) {
        val borderPx = 2
        val pxLeft = (((dest.left + 1.0f) * 0.5f * dstW).roundToInt() - borderPx).coerceIn(0, dstW - 1)
        val pxRight = (((dest.right + 1.0f) * 0.5f * dstW).roundToInt() + borderPx).coerceIn(pxLeft + 1, dstW)
        val pxBottom = (((dest.bottom + 1.0f) * 0.5f * dstH).roundToInt() - borderPx).coerceIn(0, dstH - 1)
        val pxTop = (((dest.top + 1.0f) * 0.5f * dstH).roundToInt() + borderPx).coerceIn(pxBottom + 1, dstH)

        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(pxLeft, pxBottom, pxRight - pxLeft, pxTop - pxBottom)
        if (isHdr10) {
            GLES20.glClearColor(HDR10_LOUPE_BORDER_RGB[0], HDR10_LOUPE_BORDER_RGB[1], HDR10_LOUPE_BORDER_RGB[2], 1.0f)
        } else {
            GLES20.glClearColor(0.0f, 0.72f, 0.90f, 1.0f)
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

        loupeQuadVerts.clear()
        loupeQuadVerts.put(dest.left).put(dest.bottom)
        loupeQuadVerts.put(dest.right).put(dest.bottom)
        loupeQuadVerts.put(dest.left).put(dest.top)
        loupeQuadVerts.put(dest.right).put(dest.top)
        loupeQuadVerts.position(0)

        loupeTexCoords.clear()
        if (flipDeg == 180) {
            val uLeft = 1.0f - crop.x0
            val uRight = 1.0f - crop.x1
            val vBottom = crop.yBot
            val vTop = crop.yTop
            loupeTexCoords.put(uLeft).put(vBottom)
            loupeTexCoords.put(uRight).put(vBottom)
            loupeTexCoords.put(uLeft).put(vTop)
            loupeTexCoords.put(uRight).put(vTop)
        } else {
            val uLeft = crop.x0
            val uRight = crop.x1
            val vBottom = 1.0f - crop.yBot
            val vTop = 1.0f - crop.yTop
            loupeTexCoords.put(uLeft).put(vBottom)
            loupeTexCoords.put(uRight).put(vBottom)
            loupeTexCoords.put(uLeft).put(vTop)
            loupeTexCoords.put(uRight).put(vTop)
        }
        loupeTexCoords.position(0)

        val srcCropW = max(1f, (crop.x1 - crop.x0) * srcW.toFloat())
        val srcCropH = max(1f, (crop.yBot - crop.yTop) * srcH.toFloat())
        val dstQuadW = max(1f, (dest.right - dest.left) * 0.5f * dstW.toFloat())
        val dstQuadH = max(1f, (dest.top - dest.bottom) * 0.5f * dstH.toFloat())
        val loupeScaleRatio = min(dstQuadW / srcCropW, dstQuadH / srcCropH)

        drawOesGameplayQuad(
            h = oesHandles,
            oesTexId = oesTexId,
            mvp = identityMvp,
            texMatrix = stMatrix,
            verts = loupeQuadVerts,
            texCoords = loupeTexCoords,
            srcW = srcW,
            srcH = srcH,
            dstW = dstW,
            dstH = dstH,
            scaleRatio = loupeScaleRatio,
            isBlurPass = false,
            coolModeActive = coolModeActive,
            isHdr10 = isHdr10,
            forceBilinear = false
        )
    }

    private fun drawOesGameplayQuad(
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
        forceBilinear: Boolean = false
    ) {
        GLES20.glUseProgram(h.programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(h.uTexSamplerLoc, 0)

        val safeSrcW = max(1, srcW).toFloat()
        val safeSrcH = max(1, srcH).toFloat()
        GLES20.glUniformMatrix4fv(h.uMvpLoc, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(h.uTexMatLoc, 1, false, texMatrix, 0)
        GLES20.glUniform2f(h.uTexelStepLoc, 1.0f / safeSrcW, 1.0f / safeSrcH)
        GLES20.glUniform2f(h.uTexSizeLoc, safeSrcW, safeSrcH)
        GLES20.glUniform1f(h.uScaleRatioLoc, scaleRatio.coerceIn(0.35f, 1.0f))

        val spatialMode = GlShaderBank.resolveSpatialMode(
            upscalerMode = liveUpscalerMode,
            scaleRatio = scaleRatio,
            forceBilinear = forceBilinear,
            isBlurPass = isBlurPass,
            coolModeActive = coolModeActive
        )

        // All visual filters run in BOTH SDR and 10-Bit HDR10 (AgX auto-bypassed in HDR10 inside shader)
        val shadowVal = if (!isBlurPass && liveShadowBoost) 1.0f else 0.0f
        val gradeVal = if (!isBlurPass) GlShaderBank.resolveCinemaGradeUniform(liveCinemaGradeMode) else 0.0f
        val vividVal = if (!isBlurPass && liveAmoledVivid) 1.0f else 0.0f
        val kelvinRgb = if (!isBlurPass) GlShaderBank.resolveKelvinTintRgb(liveColorTempFilter) else NEUTRAL_KELVIN_RGB
        val isNeutralTemp = isBlurPass || liveColorTempFilter.equals("NEUTRAL", ignoreCase = true)
        val sharpVal = if (!forceBilinear && !isBlurPass && !coolModeActive && liveGpuSharpen) 0.72f else 0.0f

        // CRITICAL: Never allow fastPassthrough when isHdr10 == true (must always run BT.709 -> BT.2020 HLG10)
        val fastPassthrough = !isBlurPass &&
            !isHdr10 &&
            spatialMode < 0.5f &&
            shadowVal < 0.5f &&
            gradeVal < 0.5f &&
            vividVal < 0.5f &&
            isNeutralTemp &&
            sharpVal < 0.01f

        GLES20.glUniform1f(h.uFastPassthroughLoc, if (fastPassthrough) 1.0f else 0.0f)
        GLES20.glUniform1f(h.uSpatialModeLoc, spatialMode)
        GLES20.glUniform1f(h.uBlurModeLoc, if (isBlurPass) 1.0f else 0.0f)
        GLES20.glUniform1f(h.uShadowBoostLoc, shadowVal)
        GLES20.glUniform1f(h.uGradeModeLoc, gradeVal)
        GLES20.glUniform1f(h.uVividLoc, vividVal)
        GLES20.glUniform3f(h.uKelvinTintLoc, kelvinRgb[0], kelvinRgb[1], kelvinRgb[2])
        GLES20.glUniform1f(h.uSharpenLoc, sharpVal)
        GLES20.glUniform1f(h.uIsHdr10Loc, if (isHdr10) 1.0f else 0.0f)
        if (h.uPulseGainLoc >= 0) {
            val pulseGain = if (isBlurPass) 1.0f else GlShaderBank.computeSolPulseGain(dstW, dstH, liveAvgQp)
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

    private fun drawRgbaQuad(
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
        if (h.uIsHdr10Loc >= 0) {
            GLES20.glUniform1f(h.uIsHdr10Loc, if (isHdr10) 1.0f else 0.0f)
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
        if (enableBlend) {
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    private fun computeFramingMatrixAndScaleRatio(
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
        if (translateNdcY != 0.0f) {
            Matrix.translateM(mvp, 0, 0f, translateNdcY, 0f)
        }
        if (flipDeg == 180) {
            Matrix.rotateM(mvp, 0, 180f, 0f, 0f, 1f)
        }
        Matrix.scaleM(mvp, 0, scaleX, scaleY, 1.0f)
        val ratioX = (scaleX * max(1, dstW).toFloat()) / max(1, srcW).toFloat()
        val ratioY = (scaleY * max(1, dstH).toFloat()) / max(1, srcH).toFloat()
        return min(ratioX, ratioY)
    }

    private fun runEncoderDrainLoop(
        codec: MediaCodec,
        codecKey: String,
        originTimeUs: Long,
        isPrimaryStream: Boolean,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit,
        onEncodedVideo: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        val maxDimPx = if (isPrimaryStream) max(primaryOutW, primaryOutH) else 1920
        val initialSlotBytes = resolveInitialPacketPoolSlotBytes(maxDimPx)
        val packetPool = Array(6) { ByteBuffer.allocateDirect(initialSlotBytes) }
        val infoPool = Array(6) { MediaCodec.BufferInfo() }
        var poolIdx = 0

        var ptsBaseLocked = false
        var ptsBaseUs = 0L
        var lastSentPtsUs = 0L

        var lastLoggedFormatSig = ""
        var lastSentConfigSig: ByteArray? = null

        var statsWindowStartMs = SystemClock.elapsedRealtime()
        var framesInWindow = 0
        var bytesInWindow = 0L
        var qpSumInWindow = 0L
        var qpCountInWindow = 0
        var consecutiveTransientErrors = 0

        try {
            while (isRunning) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(bufferInfo, 15_000L)
                } catch (ce: MediaCodec.CodecException) {
                    if (shouldRetryTransientCodecException(ce.isTransient, isRunning, consecutiveTransientErrors)) {
                        consecutiveTransientErrors++
                        DiagnosticsLogger.log(
                            "ENC_TRANSIENT",
                            "Hardware video encoder reported transient stall #$consecutiveTransientErrors/$MAX_TRANSIENT_CODEC_RETRIES; retrying safely.",
                            ce.diagnosticInfo
                        )
                        try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (isRunning) {
                        if (isPrimaryStream) {
                            val msg = "Hardware video encoder fatal error (${ce.diagnosticInfo})."
                            DiagnosticsLogger.log("ENC_ERR", msg, ce.message ?: "")
                            onFatalPipelineError?.invoke(msg)
                        } else {
                            onCompanionPipelineStopped?.invoke("Companion encoder fatal error")
                        }
                    }
                    break
                }

                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    consecutiveTransientErrors = 0
                    val outFmt = codec.outputFormat
                    if (isPrimaryStream &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        outFmt.containsKey(MediaFormat.KEY_VIDEO_QP_AVERAGE)
                    ) {
                        val qp = outFmt.getInteger(MediaFormat.KEY_VIDEO_QP_AVERAGE)
                        if (qp in 0..63) {
                            qpSumInWindow += qp
                            qpCountInWindow++
                        }
                    }

                    val fmtSig = buildFormatSignature(outFmt)
                    if (isPrimaryStream && fmtSig != lastLoggedFormatSig) {
                        lastLoggedFormatSig = fmtSig
                        logActualEncoderOutputFormat(outFmt, codecKey)
                    }

                    val combinedCsd = combineCsdBuffers(outFmt)
                    if (combinedCsd != null && (lastSentConfigSig == null || !combinedCsd.contentEquals(lastSentConfigSig))) {
                        lastSentConfigSig = combinedCsd
                        extractAndSendCodecHeaders(outFmt, codecKey, combinedCsd, onVideoConfig)
                    }
                    continue
                }
                if (outIdx < 0) continue

                consecutiveTransientErrors = 0

                if (isPrimaryStream && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try {
                        val frameFmt = codec.getOutputFormat(outIdx)
                        if (frameFmt.containsKey(MediaFormat.KEY_VIDEO_QP_AVERAGE)) {
                            val qp = frameFmt.getInteger(MediaFormat.KEY_VIDEO_QP_AVERAGE)
                            if (qp in 0..63) {
                                qpSumInWindow += qp
                                qpCountInWindow++
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                val outBuf = codec.getOutputBuffer(outIdx)
                val isConfigFlag = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                if (outBuf != null && bufferInfo.size > 0) {
                    if (isConfigFlag) {
                        val dup = outBuf.duplicate()
                        dup.position(bufferInfo.offset)
                        dup.limit(infoEnd(bufferInfo))
                        val cfgBytes = ByteArray(dup.remaining())
                        dup.get(cfgBytes)
                        if (lastSentConfigSig == null || !cfgBytes.contentEquals(lastSentConfigSig)) {
                            lastSentConfigSig = cfgBytes
                            extractHeadersFromConfigBuffer(outBuf, bufferInfo, codecKey, onVideoConfig)
                        }
                    } else {
                        val slot = poolIdx
                        poolIdx = (poolIdx + 1) % packetPool.size

                        var targetBuf = packetPool[slot]
                        if (bufferInfo.size > targetBuf.capacity()) {
                            targetBuf = ByteBuffer.allocateDirect(bufferInfo.size + 65536)
                            packetPool[slot] = targetBuf
                        }

                        targetBuf.clear()
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(infoEnd(bufferInfo))
                        targetBuf.put(outBuf)
                        targetBuf.flip()

                        if (!ptsBaseLocked) {
                            ptsBaseUs = if (originTimeUs > 2_000_000L &&
                                bufferInfo.presentationTimeUs >= originTimeUs - 500_000L
                            ) {
                                min(originTimeUs, bufferInfo.presentationTimeUs)
                            } else {
                                0L
                            }
                            ptsBaseLocked = true
                        }
                        var adjPtsUs = max(0L, bufferInfo.presentationTimeUs - ptsBaseUs)
                        if (adjPtsUs < lastSentPtsUs) {
                            adjPtsUs = lastSentPtsUs + 1_000L
                        }
                        lastSentPtsUs = adjPtsUs
                        if (isPrimaryStream) {
                            lastSentVideoPtsUs = adjPtsUs
                        }

                        val outInfo = infoPool[slot].apply {
                            set(0, bufferInfo.size, adjPtsUs, bufferInfo.flags)
                        }
                        onEncodedVideo(targetBuf, outInfo)

                        framesInWindow++
                        bytesInWindow += bufferInfo.size
                    }
                }
                codec.releaseOutputBuffer(outIdx, false)

                if (isPrimaryStream) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsedMs = nowMs - statsWindowStartMs
                    if (elapsedMs >= 1000L) {
                        actualEncodedFps = ((framesInWindow * 1000L) / elapsedMs).toInt()
                        actualEncodedBitrateBps = ((bytesInWindow * 8000L) / elapsedMs).toInt()
                        DiagnosticsLogger.lastEncodedFps = actualEncodedFps
                        DiagnosticsLogger.recordBitrateSample(actualEncodedBitrateBps / 1000)
                        if (qpCountInWindow > 0) {
                            val avgQpNow = (qpSumInWindow / qpCountInWindow).toInt()
                            liveAvgQp = avgQpNow
                            DiagnosticsLogger.lastAverageQp = avgQpNow
                        }
                        statsWindowStartMs = nowMs
                        framesInWindow = 0
                        bytesInWindow = 0L
                        qpSumInWindow = 0L
                        qpCountInWindow = 0
                    }
                }
            }
        } catch (ce: MediaCodec.CodecException) {
            if (isRunning) {
                if (isPrimaryStream) {
                    val msg = "Hardware video encoder fatal error (${ce.diagnosticInfo})."
                    DiagnosticsLogger.log("ENC_ERR", msg, ce.message ?: "")
                    onFatalPipelineError?.invoke(msg)
                } else {
                    onCompanionPipelineStopped?.invoke("Companion encoder fatal error")
                }
            }
        } catch (e: Exception) {
            if (isRunning) {
                if (isPrimaryStream) {
                    val msg = "Hardware video encoder stopped unexpectedly (${e.javaClass.simpleName})."
                    DiagnosticsLogger.log("ENC_ERR", msg, e.message ?: "")
                    onFatalPipelineError?.invoke(msg)
                } else {
                    onCompanionPipelineStopped?.invoke("Companion encoder stopped")
                }
            }
        } finally {
            if (isPrimaryStream) {
                drainThread = null
                releasePrimaryCodecSafely()
            } else {
                companionDrainThread = null
                releaseCompanionCodecSafely()
            }
        }
    }

    private fun infoEnd(info: MediaCodec.BufferInfo): Int = info.offset + info.size

    private fun buildFormatSignature(format: MediaFormat): String {
        return try {
            val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else -1
            val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else -1
            val std = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            val rng = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
            val trf = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val prof = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else -1
            "$w:$h:$prof:$std:$rng:$trf"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun combineCsdBuffers(format: MediaFormat): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            val keys = arrayOf("csd-0", "csd-1", "csd-2")
            for (k in keys) {
                val bb = format.getByteBuffer(k)?.duplicate() ?: continue
                if (bb.remaining() <= 0) continue
                val arr = ByteArray(bb.remaining()).also { bb.get(it) }
                val hasStartCode = (arr.size >= 4 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 0 && arr[3].toInt() == 1) ||
                    (arr.size >= 3 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 1)
                if (!hasStartCode) {
                    out.write(byteArrayOf(0, 0, 0, 1))
                }
                out.write(arr)
            }
            val merged = out.toByteArray()
            if (merged.isNotEmpty()) merged else null
        } catch (_: Exception) {
            null
        }
    }

    private fun logActualEncoderOutputFormat(format: MediaFormat, codecKey: String) {
        try {
            val std = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            val rng = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
            val trf = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val prof = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else -1
            DiagnosticsLogger.log(
                "VIDEO_FMT",
                "$codecKey hardware encoder locked output format.",
                "profile=$prof colorStd=$std colorRange=$rng transfer=$trf"
            )
        } catch (_: Exception) {
        }
    }

    private fun extractAndSendCodecHeaders(
        format: MediaFormat,
        codecKey: String,
        combinedCsd: ByteArray,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit
    ) {
        val csd0 = format.getByteBuffer("csd-0")?.duplicate() ?: return
        when (codecKey) {
            "H264" -> {
                val csd1 = format.getByteBuffer("csd-1")?.duplicate()
                if (csd1 != null) {
                    onVideoConfig(stripStartCode(csd0), stripStartCode(csd1), null)
                } else {
                    parseAnnexBNalsAndSend(ByteBuffer.wrap(combinedCsd), isHevc = false, onVideoConfig)
                }
            }
            "HEVC" -> parseAnnexBNalsAndSend(ByteBuffer.wrap(combinedCsd), isHevc = true, onVideoConfig)
            "AV1" -> onVideoConfig(copyBuffer(csd0), null, null)
        }
    }

    private fun extractHeadersFromConfigBuffer(
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo,
        codecKey: String,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit
    ) {
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(infoEnd(info))
        when (codecKey) {
            "H264" -> parseAnnexBNalsAndSend(dup, isHevc = false, onVideoConfig)
            "HEVC" -> parseAnnexBNalsAndSend(dup, isHevc = true, onVideoConfig)
            "AV1" -> onVideoConfig(copyBuffer(dup), null, null)
        }
    }

    private fun stripStartCode(src: ByteBuffer): ByteBuffer {
        val arr = ByteArray(src.remaining())
        src.get(arr)
        val offset = when {
            arr.size >= 4 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 0 && arr[3].toInt() == 1 -> 4
            arr.size >= 3 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 1 -> 3
            else -> 0
        }
        return ByteBuffer.wrap(arr.copyOfRange(offset, arr.size))
    }

    private fun parseAnnexBNalsAndSend(
        source: ByteBuffer,
        isHevc: Boolean,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit
    ) {
        val bytes = ByteArray(source.remaining())
        source.get(bytes)
        val nals = splitAnnexBNalsWithStartCode(bytes)

        var vps: ByteBuffer? = null
        var sps: ByteBuffer? = null
        var pps: ByteBuffer? = null

        for (nal in nals) {
            val scLen = if (nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 0 && nal[3].toInt() == 1) 4 else 3
            if (nal.size <= scLen) continue
            val rawNal = nal.copyOfRange(scLen, nal.size)
            val headerByte = rawNal[0].toInt() and 0xFF
            if (isHevc) {
                when ((headerByte shr 1) and 0x3F) {
                    32 -> vps = ByteBuffer.wrap(rawNal)
                    33 -> sps = ByteBuffer.wrap(rawNal)
                    34 -> pps = ByteBuffer.wrap(rawNal)
                }
            } else {
                when (headerByte and 0x1F) {
                    7 -> sps = ByteBuffer.wrap(rawNal)
                    8 -> pps = ByteBuffer.wrap(rawNal)
                }
            }
        }
        val finalSps = sps ?: return
        onVideoConfig(finalSps, pps, vps)
    }

    private fun splitAnnexBNalsWithStartCode(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i < data.size - 3) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i)
                    i += 3
                    continue
                } else if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return listOf(data)
        val out = mutableListOf<ByteArray>()
        for (idx in starts.indices) {
            val from = starts[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            out.add(data.copyOfRange(from, to))
        }
        return out
    }

    private fun copyBuffer(src: ByteBuffer): ByteBuffer {
        val arr = ByteArray(src.remaining())
        src.get(arr)
        return ByteBuffer.wrap(arr)
    }

    companion object {
        private const val SCREENSHOT_COOLDOWN_MS = 3_000L
        private const val HUD_REFRESH_INTERVAL_MS = 2_000L
        private const val PNGTUBER_TALK_HOLD_MS = 140L
        private const val SHORTS_COOLER_STEPUP_DEBOUNCE_MS = 1_800L
        private const val BLUR_FBO_WIDTH = 270
        private const val BLUR_FBO_HEIGHT = 480
        private const val BLUR_FBO_REFRESH_INTERVAL_MS = 66L // ~15 Hz cached SDR 9:16 blur backdrop
        internal const val MAX_TRANSIENT_CODEC_RETRIES = 5
        internal const val RATIONAL_PTS_STALL_SNAP_NS = 65_000_000L

        internal const val PHASE_LOCK_DEADBAND_NS = 1_200_000L
        internal const val PHASE_LOCK_MAX_NUDGE_NS = 250_000L
        internal const val PHASE_LOCK_MAX_JITTER_NS = 2_500_000L
        private val NEUTRAL_KELVIN_RGB = floatArrayOf(1.0f, 1.0f, 1.0f)

        // Exact ITU-R BT.2408 203-nit (75% HLG) BT.2020 conversion of SDR cyan Loupe border (0.0, 0.72, 0.90)
        private val HDR10_LOUPE_BORDER_RGB = GlShaderBank.applySdrGraphicsToHdr10HlgCpu(0.0f, 0.72f, 0.90f)

        /**
         * SolPhaseLock™ 2.0 Exact Rational Presentation Timestamp (v1.7.0):
         * Locks spacing to exact integer ratio (idx * 1_000_000_000L / fps) so 60 FPS produces
         * 16,666,666.67 ns with zero cumulative drift (preventing YouTube 1080p50 downgrades),
         * while smoothly snapping forward to wall time if an OS/UFS stall exceeds 65 ms.
         */
        internal fun computeRationalPtsNs(
            state: RationalPtsState,
            nowRelNs: Long,
            outputFps: Int
        ): Pair<Long, RationalPtsState> {
            val safeFps = if (outputFps <= 30) 30L else 60L
            val safeNow = max(1_000L, nowRelNs)

            if (state.anchorRelNs < 0L) {
                val initState = RationalPtsState(
                    anchorRelNs = safeNow,
                    rationalIndex = 1L,
                    lastPtsNs = safeNow
                )
                return safeNow to initState
            }

            val candidatePts = state.anchorRelNs + ((state.rationalIndex * 1_000_000_000L) / safeFps)
            val driftNs = safeNow - candidatePts

            if (abs(driftNs) > RATIONAL_PTS_STALL_SNAP_NS) {
                val minStepNs = 1_000_000L
                val snapped = max(state.lastPtsNs + minStepNs, safeNow)
                val nextState = RationalPtsState(
                    anchorRelNs = snapped,
                    rationalIndex = 1L,
                    lastPtsNs = snapped
                )
                return snapped to nextState
            }

            val monotonicPts = max(state.lastPtsNs + 1_000_000L, candidatePts)
            val nextState = RationalPtsState(
                anchorRelNs = state.anchorRelNs,
                rationalIndex = state.rationalIndex + 1L,
                lastPtsNs = monotonicPts
            )
            return monotonicPts to nextState
        }

        /**
         * SolEye™ Psychovisual Hardware ROI Regions (v1.7.0):
         * - 9:16 Vertical Shorts: focuses -4 QP on the exact center gameplay strip and -3 QP on
         *   active top Loupes while assigning +3 QP to static blurred/dark top & bottom margins.
         * - 16:9 Landscape: focuses -3 QP on center action zone and -2 QP on HUD/minimap margins.
         */
        internal fun buildSolEyeRoiRegions(
            width: Int,
            height: Int,
            mode: String,
            isVerticalShorts: Boolean,
            shortsSharpScaleY: Float = 0.45f,
            shortsTranslateY: Float = 0.0f,
            hasActiveLoupes: Boolean = false
        ): List<RoiRegion> {
            val safeW = max(64, width)
            val safeH = max(64, height)
            val m = mode.trim().uppercase(Locale.US)
            if (m == "OFF") return emptyList()

            val out = ArrayList<RoiRegion>(4)
            fun addSafe(l: Int, t: Int, r: Int, b: Int, qp: Int) {
                val cl = l.coerceIn(0, safeW - 2)
                val ct = t.coerceIn(0, safeH - 2)
                val cr = r.coerceIn(cl + 2, safeW)
                val cb = b.coerceIn(ct + 2, safeH)
                if (cr - cl >= 16 && cb - ct >= 16) {
                    out.add(RoiRegion(cl, ct, cr, cb, qp))
                }
            }

            if (isVerticalShorts) {
                // Convert OpenGL NDC Y [-1..+1] (bottom..top) to Video Top-Down Pixel Y [0..height]
                val topNdc = (shortsTranslateY + shortsSharpScaleY).coerceIn(-0.95f, 0.98f)
                val botNdc = (shortsTranslateY - shortsSharpScaleY).coerceIn(-0.98f, 0.95f)
                val gameTopPx = ((1.0f - topNdc) * 0.5f * safeH).roundToInt().coerceIn(0, safeH - 32)
                val gameBotPx = ((1.0f - botNdc) * 0.5f * safeH).roundToInt().coerceIn(gameTopPx + 32, safeH)

                if (m == "CENTER") {
                    val innerL = (safeW * 0.12f).roundToInt()
                    val innerR = (safeW * 0.88f).roundToInt()
                    addSafe(innerL, gameTopPx, innerR, gameBotPx, -4)
                } else {
                    addSafe(0, gameTopPx, safeW, gameBotPx, -4)
                    if (hasActiveLoupes && gameTopPx >= 80) {
                        val loupeTopPx = (safeH * 0.15f).roundToInt().coerceAtMost(gameTopPx - 32).coerceAtLeast(0)
                        addSafe(0, loupeTopPx, safeW, gameTopPx, -3)
                        if (loupeTopPx >= 32) {
                            addSafe(0, 0, safeW, loupeTopPx, +3)
                        }
                    } else if (gameTopPx >= 32) {
                        addSafe(0, 0, safeW, gameTopPx, +3)
                    }
                    if (safeH - gameBotPx >= 32) {
                        addSafe(0, gameBotPx, safeW, safeH, +3)
                    }
                }
                return out
            }

            val cTop = (safeH * 0.18f).roundToInt()
            val cBot = (safeH * 0.82f).roundToInt()
            val cLeft = (safeW * 0.18f).roundToInt()
            val cRight = (safeW * 0.82f).roundToInt()

            when (m) {
                "CENTER" -> addSafe(cLeft, cTop, cRight, cBot, -3)
                "HUD" -> {
                    val mBot = (safeH * 0.34f).roundToInt()
                    val mLeft = (safeW * 0.72f).roundToInt()
                    val bTop = (safeH * 0.74f).roundToInt()
                    addSafe(mLeft, 0, safeW, mBot, -2)
                    addSafe(0, bTop, safeW, safeH, -2)
                }
                else -> {
                    val mBot = (safeH * 0.32f).roundToInt()
                    val mLeft = (safeW * 0.74f).roundToInt()
                    addSafe(cLeft, cTop, cRight, cBot, -3)
                    addSafe(mLeft, 0, safeW, mBot, -2)
                }
            }
            return out
        }

        internal fun formatLegacyRoiRectSpec(regions: List<RoiRegion>): String {
            return buildString {
                for (r in regions) {
                    append(r.top).append(',').append(r.left)
                        .append('-').append(r.bottom).append(',').append(r.right)
                        .append('=').append(r.qpOffset).append(';')
                }
            }
        }

        /**
         * Adaptive Native DirectByteBuffer pool slot size:
         * Uses 256 KB slots for <=1080p streams (saving ~3.1 MB native RAM per encoder; auto-grows if a
         * giant keyframe ever exceeds capacity) and 768 KB slots for 2K/4K streams.
         */
        internal fun resolveInitialPacketPoolSlotBytes(maxDimPx: Int): Int {
            return if (maxDimPx <= 1920) 262_144 else 786_432
        }

        /**
         * CFR-Safe Output Cadence:
         * Always preserves constant targetFps output across LIVE, Cool Mode, BRB, and STARTING_SOON
         * so YouTube's mobile HLS/DASH player never enters VFR flicker loops.
         */
        internal fun resolveCfrOutputFps(targetFps: Int): Int = if (targetFps <= 30) 30 else 60

        /**
         * CFR-Safe Capture Cadence:
         * Drops capture sampling to 30 Hz during Cool Mode or static BRB/STARTING_SOON scenes
         * while output remains strictly locked at 60.00 FPS CFR (zero-motion HEVC SKIP frames).
         */
        internal fun resolveCfrCaptureFps(
            targetFps: Int,
            sceneMode: String,
            coolModeActive: Boolean
        ): Int {
            val base = resolveCfrOutputFps(targetFps)
            return if (!sceneMode.equals("LIVE", ignoreCase = true) || coolModeActive) {
                min(base, 30)
            } else {
                base
            }
        }

        /**
         * Pure framing scale helper used to drive both the OpenGL MVP matrix and SolClarity™ Ultra 2.2's
         * exact visible pixel ratio (scaleRatio < 0.95 -> Crisp-RGSS, >= 0.95 -> Bicubic/Lanczos).
         */
        internal fun computeFramingNdcScale(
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
                norm == "STRETCH" && sameOrientation -> {
                    scaleX = 1.0f
                    scaleY = 1.0f
                }
                norm == "FILL" -> {
                    if (srcAspect > dstAspect) {
                        scaleX = srcAspect / dstAspect
                    } else {
                        scaleY = dstAspect / srcAspect
                    }
                }
                else -> {
                    if (srcAspect > dstAspect) {
                        scaleY = dstAspect / srcAspect
                    } else {
                        scaleX = srcAspect / dstAspect
                    }
                    if (norm == "SMART") {
                        val zoom = (smartZoomPct.coerceIn(100, 250)) / 100.0f
                        scaleX *= zoom
                        scaleY *= zoom
                    }
                }
            }
            return scaleX to scaleY
        }

        internal fun computeFramingPixelScaleRatio(
            srcW: Int,
            srcH: Int,
            dstW: Int,
            dstH: Int,
            mode: String,
            smartZoomPct: Int
        ): Float {
            val (scaleX, scaleY) = computeFramingNdcScale(srcW, srcH, dstW, dstH, mode, smartZoomPct)
            val ratioX = (scaleX * max(1, dstW).toFloat()) / max(1, srcW).toFloat()
            val ratioY = (scaleY * max(1, dstH).toFloat()) / max(1, srcH).toFloat()
            return min(ratioX, ratioY)
        }

        /**
         * SolPhaseLock™ VSYNC Phase-Locked Pacer:
         * Computes a bounded (<= ±0.25 ms) wake-up sleep nudge so the 60/30 FPS capture tick stays
         * centered inside the display's frame window (~45% after arrival) on integer-multiple displays
         * (60/120 Hz for 60 FPS; 30/60/90/120 Hz for 30 FPS) and automatically returns 0 on uneven
         * ratios (90/144/165 Hz at 60 FPS) or high arrival jitter (>2.5 ms).
         */
        internal fun computePhaseLockNudgeNs(
            wakeNs: Long,
            lastArrivalNs: Long,
            smoothedGamePeriodNs: Long,
            arrivalJitterNs: Long,
            frameIntervalNs: Long
        ): Long {
            if (lastArrivalNs <= 0L || smoothedGamePeriodNs !in 5_500_000L..36_000_000L) return 0L
            if (frameIntervalNs <= 0L || arrivalJitterNs > PHASE_LOCK_MAX_JITTER_NS) return 0L

            val ageNs = wakeNs - lastArrivalNs
            if (ageNs < 0L || ageNs > smoothedGamePeriodNs * 2L) return 0L

            val ratio = frameIntervalNs.toDouble() / smoothedGamePeriodNs.toDouble()
            val nearestInt = ratio.roundToInt().coerceAtLeast(1)
            if (abs(ratio - nearestInt) > 0.08) return 0L

            val phaseNs = ageNs % smoothedGamePeriodNs
            val targetPhaseNs = (smoothedGamePeriodNs * 45L) / 100L
            val errorNs = targetPhaseNs - phaseNs
            if (abs(errorNs) <= PHASE_LOCK_DEADBAND_NS) return 0L

            return (errorNs / 4L).coerceIn(-PHASE_LOCK_MAX_NUDGE_NS, PHASE_LOCK_MAX_NUDGE_NS)
        }

        /**
         * Builds the dirty-check signature for SolHUD™ so Canvas redraw + glTexSubImage2D uploads
         * are skipped whenever FPS, temperature, smoothed Mbps, and Cool Mode state are unchanged.
         */
        internal fun buildHudDirtySignature(
            fps: Int,
            tempC: Float,
            mbps: Float,
            isCoolMode: Boolean
        ): String {
            val tempTenth = if (tempC > 0f) (tempC * 10f).roundToInt() else -1
            val mbpsTenth = (mbps.coerceAtLeast(0f) * 10f).roundToInt()
            return "$fps:$tempTenth:$mbpsTenth:$isCoolMode"
        }

        /**
         * YouTube Mobile GOP Guard:
         * Requests an immediate IDR sync frame on any scene transition or pacing switch,
         * and maintains exact configuredKeyframeSec (2s) intervals if output ever paces below targetFps.
         */
        internal fun shouldRequestPacingSyncFrame(
            sceneChanged: Boolean,
            fpsChanged: Boolean,
            effectiveFps: Int,
            targetFps: Int,
            elapsedSinceLastSyncMs: Long,
            keyframeIntervalSec: Int
        ): Boolean {
            if (sceneChanged || fpsChanged) return true
            val intervalMs = keyframeIntervalSec.coerceIn(1, 4) * 1000L
            return effectiveFps < targetFps && elapsedSinceLastSyncMs >= intervalMs
        }

        /**
         * Bounded retry gate for transient MediaCodec.CodecException errors inside the drain loop:
         * retries up to MAX_TRANSIENT_CODEC_RETRIES consecutive times while running, then escalates
         * cleanly to fatal error handling instead of silently stopping the encoder in LIVE state.
         */
        internal fun shouldRetryTransientCodecException(
            isTransient: Boolean,
            isRunning: Boolean,
            consecutiveTransientErrors: Int
        ): Boolean {
            return isTransient && isRunning && consecutiveTransientErrors < MAX_TRANSIENT_CODEC_RETRIES
        }

        /**
         * 3-Tier SolShorts™ Capture Cooler (gated strictly to <=1080p vertical outputs):
         * - FILL or SMART >= 175% -> 1920 long side (1920x886, -33% BW vs 2340x1080; zero upscaling on extreme zoom).
         * - SMART 135%..160% OR active Tactical Loupes -> 1760 long side (1760x812, -43.5% BW, -16% cooler vs 1920x886).
         * - FIT or SMART <= 125% without Loupes -> 1600 long side (1600x738, -53% BW).
         * - Automatically bypasses whenever outShortSidePx > 1080 (1440p/4K vertical).
         */
        internal fun scaleCaptureForShortsCooler(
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

        /**
         * Computes vertical NDC offset for 9:16 Shorts gameplay:
         * CENTER: 0.0f
         * ABOVE_CHAT: +0.20f (+10% viewport height upward shift so gameplay sits above YouTube's
         *   bottom 35% live chat zone while keeping top clearance below the 15% LIVE/search header).
         */
        internal fun computeShortsVerticalOffsetNdc(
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

        /**
         * Resolves visual normalized crop rectangles (0..1 left-to-right, 0..1 top-to-bottom)
         * for zero-copy SolShorts™ Tactical HUD Loupes.
         */
        internal fun resolveShortsLoupeSourceCrop(loupeMode: String, isMinimap: Boolean): CropUvRect? {
            val m = loupeMode.trim().uppercase(Locale.US)
            if (m == "OFF") return null
            return if (isMinimap) {
                when (m) {
                    "TOP_RIGHT" -> CropUvRect(x0 = 0.835f, yTop = 0.015f, x1 = 1.00f, yBot = 0.265f)
                    "TOP_LEFT" -> CropUvRect(x0 = 0.00f, yTop = 0.015f, x1 = 0.165f, yBot = 0.265f)
                    else -> null
                }
            } else {
                when (m) {
                    "TOP_LEFT_FEED" -> CropUvRect(x0 = 0.00f, yTop = 0.00f, x1 = 0.28f, yBot = 0.27f)
                    "TOP_LEFT" -> CropUvRect(x0 = 0.00f, yTop = 0.00f, x1 = 0.24f, yBot = 0.20f)
                    "TOP_CENTER" -> CropUvRect(x0 = 0.34f, yTop = 0.00f, x1 = 0.66f, yBot = 0.16f)
                    else -> null
                }
            }
        }

        /**
         * Privacy safety guard: automatically suppresses the Minimap Loupe whenever Minimap Blur Shield
         * is actively protecting that same radar corner so stream-sniper protection is never bypassed.
         */
        internal fun isMinimapLoupeSuppressedByShield(
            minimapLoupe: String,
            shieldEnabled: Boolean,
            shieldCorner: String
        ): Boolean {
            if (!shieldEnabled) return false
            val loupe = minimapLoupe.trim().uppercase(Locale.US)
            val corner = shieldCorner.trim().uppercase(Locale.US)
            return when (loupe) {
                "TOP_RIGHT" -> corner.startsWith("TOP_RIGHT")
                "TOP_LEFT" -> corner == "TOP_LEFT"
                else -> false
            }
        }

        /**
         * Fits a cropped HUD Loupe cleanly inside its NDC slot above gameplay while preserving exact
         * pixel aspect ratio (zero squished circles or stretched killfeed text).
         */
        internal fun computeShortsLoupeDestNdc(
            slotLeftNdc: Float,
            slotRightNdc: Float,
            slotBottomNdc: Float,
            slotTopNdc: Float,
            cropAspect: Float,
            dstAspect: Float,
            alignRight: Boolean
        ): NdcRect? {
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
            val right = left + w
            val bottom = slotBottomNdc
            val top = bottom + h
            return NdcRect(
                left = left.coerceIn(-0.98f, 0.98f),
                bottom = bottom.coerceIn(-0.98f, 0.98f),
                right = right.coerceIn(-0.98f, 0.98f),
                top = top.coerceIn(-0.98f, 0.98f)
            )
        }

        /**
         * Unified Graphics/Gralloc PSS Resize Guard (16:9 Landscape & 9:16 Vertical):
         * Blocks VirtualDisplay reallocations when the captured target is hidden/unfocused,
         * blocks redundant identical-size resizes, and blocks temporary portrait resizes during 16:9 streams.
         */
        internal fun shouldAcceptCaptureResize(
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

        /**
         * Clamps clean screenshot dimensions to <=1920 on the longest side (max 1920x1080 = 7.91 MiB RGBA8)
         * while preserving exact aspect ratio for both 16:9 landscape and 9:16 Shorts streams.
         */
        internal fun computeScreenshotDimensions(primaryW: Int, primaryH: Int): Pair<Int, Int> {
            val safeW = max(2, primaryW)
            val safeH = max(2, primaryH)
            val longSide = max(safeW, safeH)
            val scale = if (longSide > 1920) 1920f / longSide.toFloat() else 1.0f
            val w = max(2, (safeW * scale).roundToInt()).let { if (it % 2 == 0) it else it - 1 }
            val h = max(2, (safeH * scale).roundToInt()).let { if (it % 2 == 0) it else it - 1 }
            return w to h
        }

        /**
         * Resolves the exact OpenGL glScissor rectangle for all 8 Privacy Blur Shield zones
         * across any landscape (16:9) or vertical (9:16) output resolution.
         */
        internal fun resolvePrivacyBlurRect(dstW: Int, dstH: Int, zone: String): ScissorRect {
            return when (zone.uppercase(Locale.US)) {
                "KEYBOARD" -> {
                    val h = (dstH * 0.54f).roundToInt().coerceIn(64, dstH)
                    ScissorRect(0, 0, dstW, h)
                }
                "CENTER_BOX" -> {
                    val w = (dstW * 0.44f).roundToInt().coerceAtLeast(64)
                    val h = (dstH * 0.36f).roundToInt().coerceAtLeast(64)
                    ScissorRect((dstW - w) / 2, (dstH - h) / 2, w, h)
                }
                "TOP_RIGHT_SMALL" -> {
                    val w = (dstW * 0.14f).roundToInt().coerceAtLeast(32)
                    val h = (dstH * 0.12f).roundToInt().coerceAtLeast(32)
                    ScissorRect(dstW - w, dstH - h, w, h)
                }
                "TOP_RIGHT_LARGE" -> {
                    val w = (dstW * 0.28f).roundToInt().coerceAtLeast(48)
                    val h = (dstH * 0.36f).roundToInt().coerceAtLeast(48)
                    ScissorRect(dstW - w, dstH - h, w, h)
                }
                "TOP_LEFT" -> {
                    val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                    val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                    ScissorRect(0, dstH - h, w, h)
                }
                "BOTTOM_LEFT" -> {
                    val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                    val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                    ScissorRect(0, 0, w, h)
                }
                "BOTTOM_RIGHT" -> {
                    val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                    val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                    ScissorRect(dstW - w, 0, w, h)
                }
                else -> {
                    val w = (dstW * 0.21f).roundToInt().coerceAtLeast(32)
                    val h = (dstH * 0.28f).roundToInt().coerceAtLeast(32)
                    ScissorRect(dstW - w, dstH - h, w, h)
                }
            }
        }

        internal fun resolveSupportedResolutionAndFps(
            report: HardwareEncoderReport,
            reqWidth: Int,
            reqHeight: Int,
            reqFps: Int
        ): Triple<Int, Int, Int> {
            val reqLong = max(reqWidth, reqHeight)
            val want60 = reqFps >= 60

            if (reqLong >= 3840) {
                if (want60 && report.supports4k60) return Triple(3840, 2160, 60)
                if (report.supports4k30 || report.supports4k60) return Triple(3840, 2160, 30)
            }
            if (reqLong >= 2560) {
                if (want60 && report.supports1440p60) return Triple(2560, 1440, 60)
                if (report.supports1440p30 || report.supports1440p60) return Triple(2560, 1440, 30)
            }
            if (reqLong >= 1920) {
                if (want60 && report.supports1080p60) return Triple(1920, 1080, 60)
                if (!want60 && (report.supports1080p30 || report.supports1080p60)) return Triple(1920, 1080, 30)
                if (report.supports1080p30) return Triple(1920, 1080, 30)
                if (want60 && report.supports720p60) return Triple(1280, 720, 60)
            }
            if (reqLong >= 1280) {
                if (want60 && report.supports720p60) return Triple(1280, 720, 60)
                if (report.supports720p30 || report.supports720p60) return Triple(1280, 720, 30)
            }
            if (reqLong >= 800) {
                if (report.supports480p60 || report.supports480p30 || report.supports480p) {
                    val fps480 = if (want60 && report.supports480p60) 60 else 30
                    return Triple(854, 480, fps480)
                }
                return Triple(1280, 720, if (want60 && report.supports720p60) 60 else 30)
            }
            if (report.supports360p60 || report.supports360p30 || report.supports360p) {
                val fps360 = if (want60 && report.supports360p60) 60 else 30
                return Triple(640, 360, fps360)
            }
            if (report.supports480p) return Triple(854, 480, 30)
            return Triple(1280, 720, 30)
        }

        internal fun buildResolutionFallbackLadder(
            report: HardwareEncoderReport,
            startLong: Int,
            startShort: Int,
            startFps: Int
        ): List<Triple<Int, Int, Int>> {
            val allTiers = buildList {
                add(Triple(startLong, startShort, startFps))
                if (startLong >= 3840 && startFps >= 60 && (report.supports4k30 || report.supports4k60)) {
                    add(Triple(3840, 2160, 30))
                }
                if (startLong >= 3840 && report.supports1440p60 && startFps >= 60) {
                    add(Triple(2560, 1440, 60))
                }
                if (startLong >= 2560 && (report.supports1440p30 || report.supports1440p60)) {
                    add(Triple(2560, 1440, 30))
                }
                if (startLong >= 1920 && report.supports1080p60 && startFps >= 60) {
                    add(Triple(1920, 1080, 60))
                }
                if (startLong >= 1920 && (report.supports1080p30 || report.supports1080p60)) {
                    add(Triple(1920, 1080, 30))
                }
                if (startLong >= 1280 && report.supports720p60 && startFps >= 60) {
                    add(Triple(1280, 720, 60))
                }
                if (startLong >= 1280 && (report.supports720p30 || report.supports720p60)) {
                    add(Triple(1280, 720, 30))
                }
                if (startLong >= 800 && report.supports480p60 && startFps >= 60) {
                    add(Triple(854, 480, 60))
                }
                if (startLong >= 800 && (report.supports480p30 || report.supports480p)) {
                    add(Triple(854, 480, 30))
                }
                if (report.supports360p60 && startFps >= 60) {
                    add(Triple(640, 360, 60))
                }
                if (report.supports360p30 || report.supports360p) {
                    add(Triple(640, 360, 30))
                }
                // Last-resort safety net ONLY if a sub-720p request fails on an encoder enforcing >=720p
                if (startLong < 1280 && (report.supports720p30 || report.supports720p60)) {
                    add(Triple(1280, 720, 30))
                }
            }
            return allTiers.distinct()
        }
    }
}

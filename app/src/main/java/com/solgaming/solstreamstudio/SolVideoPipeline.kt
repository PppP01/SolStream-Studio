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
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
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
import com.solgaming.solstreamstudio.video.SolColorLutBaker
import com.solgaming.solstreamstudio.video.SolGlCompositorHelper
import com.solgaming.solstreamstudio.video.SolVideoEncoderHelper
import java.nio.ByteBuffer
import java.nio.IntBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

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

    private data class EglInitResult(
        val primaryReady: Boolean,
        val companionReady: Boolean,
        val actualGlMajor: Int,
        val actualIs10Bit: Boolean,
        val engineSummary: String
    )

    private data class ShortsRoiGeometry(
        val isVerticalShorts: Boolean,
        val sharpScaleY: Float,
        val translateY: Float,
        val hasActiveLoupes: Boolean
    )

    @Volatile var isRunning = false
        private set

    @Volatile var activeSceneMode: String = "LIVE"
    @Volatile var securityAlertHeadline: String = "DEVICE INTEGRITY ALERT"
    @Volatile var securityAlertSubtitle: String = "RUNNING COUNTERMEASURES • AUTO-SAFETY INITIATING • VIEWERS PLEASE STAND BY"

    // Live-adjustable visual & filter states (0-ms hot-swap inside OpenGL render loop)
    @Volatile var liveFramingMode = "FIT"
    @Volatile var liveSmartZoomPercent = 108
    @Volatile var liveLandscapeFlip = 0
    @Volatile var liveUpscalerMode = "BICUBIC"
    @Volatile var liveCinemaGradeMode = "OFF"
    @Volatile var liveCinematicFilmic = false
    @Volatile var liveAmoledVivid = false
    @Volatile var liveShadowBoost = false
    @Volatile var liveColorTempFilter = "NEUTRAL"
    @Volatile var liveGpuSharpen = false
    @Volatile var liveShortsBackdropMode = "BLUR"
    @Volatile var liveOverlayImageEnabled = false
    @Volatile var liveOverlayPosition = "FULL"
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

    // SolShorts™ Studio Controls
    @Volatile var liveShortsVerticalAnchor = "CENTER"
    @Volatile var liveShortsMinimapLoupe = "OFF"
    @Volatile var liveShortsScoreLoupe = "OFF"
    @Volatile var liveShortsHeaderLayout = false
    @Volatile var liveShortsCaptureCooler = true
    @Volatile var liveShortsLoupesPaused = false

    @Volatile var keyboardBlurActive: Boolean = false
    @Volatile var thermalThrottle30Fps = false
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
    @Volatile var activeGlEngineSummary: String = "OpenGL ES 3.0 SolClarity™ 3.0"
        private set

    // SolClarity™ 3.0 live GPU render-time telemetry (preserved across stopPipeline() for final reports)
    @Volatile var recentGlFrameMs: Float = 0f
        private set
    @Volatile var sessionAvgGlFrameMs: Float = 0f
        private set
    @Volatile var sessionPeakGlFrameMs: Float = 0f
        private set

    @Volatile private var liveAvgQp: Int = -1

    @Volatile var onFatalPipelineError: ((String) -> Unit)? = null
    @Volatile var onCompanionPipelineStopped: ((String) -> Unit)? = null

    private val pendingCaptureResize = AtomicReference<Pair<Int, Int>?>(null)
    @Volatile private var capturedContentVisible = true

    val isCapturedContentVisible: Boolean
        get() = capturedContentVisible

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val frameSync = Object()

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
        activeSceneMode = when (mode.uppercase(Locale.US)) {
            "STARTING_SOON" -> "STARTING_SOON"
            "BRB" -> "BRB"
            "SECURITY_ALERT" -> "SECURITY_ALERT"
            else -> "LIVE"
        }
    }

    fun setLoupesPaused(paused: Boolean) {
        liveShortsLoupesPaused = paused
    }

    fun applyLiveVisualSettings(s: StreamSettings) {
        liveFramingMode = s.framingMode.uppercase(Locale.US)
        liveSmartZoomPercent = s.smartZoomPercent.coerceIn(100, 250)
        liveLandscapeFlip = if (s.landscapeFlip == 180) 180 else 0
        liveUpscalerMode = s.upscalerMode.uppercase(Locale.US)

        val normGrade = SolColorLutBaker.normalizeGradeMode(s.cinemaGradeMode)
        liveCinemaGradeMode = if (normGrade == "OFF" && s.cinematicFilmic) "SOL_CINEMA" else normGrade
        liveCinematicFilmic = (liveCinemaGradeMode != "OFF")

        liveAmoledVivid = s.amoledVivid
        liveShadowBoost = s.shadowBoost
        liveColorTempFilter = SolColorLutBaker.normalizeKelvinMode(s.colorTempFilter)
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

        liveHudTelemetryEnabled = s.hudTelemetryEnabled
        liveHudTelemetryCorner = KeystoreVault.sanitizeOverlayCorner(s.hudTelemetryCorner, "TOP_LEFT")
        liveQrOverlayEnabled = s.qrOverlayEnabled
        liveQrOverlayText = s.qrOverlayText.trim().take(KeystoreVault.MAX_QR_OVERLAY_CHARS)
        liveQrOverlayCorner = KeystoreVault.sanitizeOverlayCorner(s.qrOverlayCorner, "BOTTOM_RIGHT")
        livePngTuberEnabled = s.pngTuberEnabled
        livePngTuberCorner = KeystoreVault.sanitizeOverlayCorner(s.pngTuberCorner, "BOTTOM_LEFT")
        livePngTuberSizePercent = s.pngTuberSizePercent.coerceIn(12, 30)
        liveVoiceGenderProfile = s.voiceGenderProfile.uppercase(Locale.US)

        liveShortsVerticalAnchor = KeystoreVault.sanitizeShortsVerticalAnchor(s.shortsVerticalAnchor)
        liveShortsMinimapLoupe = KeystoreVault.sanitizeShortsMinimapLoupe(s.shortsMinimapLoupe)
        liveShortsScoreLoupe = KeystoreVault.sanitizeShortsScoreLoupe(s.shortsScoreLoupe)
        liveShortsHeaderLayout = s.shortsHeaderLayout
        liveShortsCaptureCooler = s.shortsCaptureCooler
    }

    fun requestCleanScreenshot(onComplete: (Result<String>) -> Unit): Boolean {
        if (!isRunning) {
            onComplete(Result.failure(IllegalStateException("Stream is not active.")))
            return false
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastScreenshotAcceptedMs < SCREENSHOT_COOLDOWN_MS) return false
        if (!screenshotInFlight.compareAndSet(false, true)) return false
        lastScreenshotAcceptedMs = nowMs
        pendingScreenshotCallback.set(onComplete)
        return true
    }

    fun setBitrateOnFly(newBitrateBps: Int) {
        val clamped = newBitrateBps.coerceIn(400_000, maxHardwareBitrateBps)
        currentBitrateBps = clamped
        try {
            val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped) }
            videoCodecInstance?.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun setCompanionBitrateOnFly(newBitrateBps: Int) {
        val clamped = newBitrateBps.coerceIn(800_000, maxCompanionBitrateBps)
        companionBitrateBps = clamped
        try {
            val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped) }
            companionCodecInstance?.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun requestSyncFrame() {
        val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
        try { videoCodecInstance?.setParameters(params) } catch (_: Exception) {}
        try { companionCodecInstance?.setParameters(params) } catch (_: Exception) {}
    }

    fun prepareForImmediateStop() {
        isRunning = false
        pendingCaptureResize.set(null)
        synchronized(frameSync) { frameSync.notifyAll() }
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

    private fun hasAnyConfiguredLoupe(): Boolean =
        !liveShortsScoreLoupe.equals("OFF", ignoreCase = true) ||
            (!liveShortsMinimapLoupe.equals("OFF", ignoreCase = true) &&
                !isMinimapLoupeSuppressedByShield(liveShortsMinimapLoupe, liveMinimapShieldEnabled, liveMinimapShieldCorner))

    private fun computeShortsRoiGeometry(outW: Int, outH: Int, srcW: Int, srcH: Int): ShortsRoiGeometry {
        val isVert = outH > outW
        val srcIsLand = srcW > srcH
        val framing = liveFramingMode
        val isVertShorts = isVert && srcIsLand && framing != "FILL"
        val srcAspect = max(1, srcW).toFloat() / max(1, srcH).toFloat()
        val dstAspect = max(1, outW).toFloat() / max(1, outH).toFloat()
        val activeZoom = if (framing == "SMART") (liveSmartZoomPercent.coerceIn(100, 250) / 100.0f) else 1.0f
        val sharpScaleY = if (isVertShorts) ((dstAspect / srcAspect) * activeZoom).coerceIn(0.10f, 1.50f) else 1.0f
        val shortsTranslateY = computeShortsVerticalOffsetNdc(isVert, srcIsLand, framing, sharpScaleY, liveShortsVerticalAnchor)
        val hasLoupesNow = isVertShorts && !liveShortsLoupesPaused && hasAnyConfiguredLoupe()
        return ShortsRoiGeometry(isVertShorts, sharpScaleY, shortsTranslateY, hasLoupesNow)
    }

    private fun snapshotVisualDrawState(): SolGlCompositorHelper.VisualDrawState =
        SolGlCompositorHelper.VisualDrawState(
            framingMode = liveFramingMode,
            smartZoomPercent = liveSmartZoomPercent,
            landscapeFlip = liveLandscapeFlip,
            upscalerMode = liveUpscalerMode,
            cinemaGradeMode = liveCinemaGradeMode,
            amoledVivid = liveAmoledVivid,
            shadowBoost = liveShadowBoost,
            colorTempFilter = liveColorTempFilter,
            gpuSharpen = liveGpuSharpen,
            shortsBackdropMode = liveShortsBackdropMode,
            overlayPosition = liveOverlayPosition,
            bannerPosition = liveBannerPosition,
            minimapShieldEnabled = liveMinimapShieldEnabled,
            minimapShieldCorner = liveMinimapShieldCorner,
            keyboardBlurActive = keyboardBlurActive,
            hudTelemetryCorner = liveHudTelemetryCorner,
            qrOverlayCorner = liveQrOverlayCorner,
            pngTuberCorner = livePngTuberCorner,
            pngTuberSizePercent = livePngTuberSizePercent,
            shortsVerticalAnchor = liveShortsVerticalAnchor,
            shortsMinimapLoupe = liveShortsMinimapLoupe,
            shortsScoreLoupe = liveShortsScoreLoupe,
            shortsHeaderLayout = liveShortsHeaderLayout,
            shortsLoupesPaused = liveShortsLoupesPaused,
            liveAvgQp = liveAvgQp
        )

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
        recentGlFrameMs = 0f
        sessionAvgGlFrameMs = 0f
        sessionPeakGlFrameMs = 0f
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
            "ES20" -> false; "ES30" -> true; else -> scan.supportsGlEs30
        }
        val canRecord10BitEgl = safeSettings.hdr10Enabled &&
            preferEs30 &&
            !strictH264Lock &&
            SolGlCompositorHelper.canCreateRecordable10BitEglConfig()

        val preferHevcForHdr = canRecord10BitEgl &&
            safeSettings.codec.equals("AV1", ignoreCase = true) &&
            scan.hevcHardware?.supports10BitHdr == true
        val effectiveCodecReq = when {
            strictH264Lock -> "H264"
            preferHevcForHdr -> "HEVC"
            else -> safeSettings.codec
        }
        if (preferHevcForHdr) {
            DiagnosticsLogger.log("HDR_GUARD", "Switched requested AV1 + 10-Bit HDR10 to Hardware HEVC Main10 (YouTube Live HDR requires HEVC).")
        }

        val candidateReports = SolVideoEncoderHelper.resolveCandidateHardwareEncoders(scan, effectiveCodecReq, strictH264Lock)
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
        var configured: SolVideoEncoderHelper.ConfiguredEncoder? = null
        var outWidth = 1920
        var outHeight = 1080
        var targetFps = requestedFps
        var startBps = 12_000_000

        outerLoop@ for ((reportIdx, candidate) in candidateReports.withIndex()) {
            if (strictCbrLock && !candidate.supportsCbr) {
                DiagnosticsLogger.log("VIDEO_SKIP", "Skipped ${candidate.encoderName} because destination requires strict CBR.")
                continue
            }

            val (initialLong, initialShort, initialFps) = resolveSupportedResolutionAndFps(candidate, safeSettings.width, safeSettings.height, requestedFps)
            val ladder = buildResolutionFallbackLadder(candidate, initialLong, initialShort, initialFps)
            val candidateMaxBps = min(candidate.maxBitrateMbps.coerceIn(4, 100) * 1_000_000, destinationMaxBitrateBps)
            val wantHdr10 = canRecord10BitEgl && candidate.codecKey == "HEVC" && candidate.supports10BitHdr

            for ((tierIdx, tier) in ladder.withIndex()) {
                val (tierLong, tierShort, tierFps) = tier
                val (alignedW, alignedH) = candidate.alignDimensions(
                    if (safeSettings.isVertical) tierShort else tierLong,
                    if (safeSettings.isVertical) tierLong else tierShort
                )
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

                val attemptCfg = SolVideoEncoderHelper.configureHardwareSurfaceEncoder(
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
                            "Hardware encoder stepped to ${candidate.codecKey} (${candidate.encoderName}) ${alignedW}x${alignedH}@${tierFps}fps.",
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

        // Secondary Hardware Encoder setup
        var compConfigured: SolVideoEncoderHelper.ConfiguredEncoder? = null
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
            val eligibleCompReports = scan.eligibleCompanionEncoders(finalReport.codecKey, companionIsLandscapeH264)
            if (eligibleCompReports.isEmpty()) {
                DiagnosticsLogger.log("DUAL_SKIP", "Companion encoder skipped: hardware lacks simultaneous 1080p instances.")
            } else {
                val rawCompW = if (companionIsLandscapeH264) 1920 else 1080
                val rawCompH = if (companionIsLandscapeH264) 1080 else 1920
                val compCapBps = if (companionIsLandscapeH264) {
                    if (safeSettings.simulcastTwitchEnabled) 6_000_000 else 8_000_000
                } else 20_000_000
                val compStartBps = if (companionIsLandscapeH264) compCapBps else (safeSettings.dualFormatBitrateKbps.coerceIn(1500, 20000) * 1000).coerceAtMost(compCapBps)
                for (candidateComp in eligibleCompReports) {
                    if (companionIsLandscapeH264 && !candidateComp.supportsCbr) continue
                    val (w, h) = candidateComp.alignDimensions(rawCompW, rawCompH)
                    val fps = if (candidateComp.supports1080p60 && targetFps >= 60) 60 else 30
                    val attempt = SolVideoEncoderHelper.configureHardwareSurfaceEncoder(
                        report = candidateComp,
                        width = w,
                        height = h,
                        fps = fps,
                        bitrateBps = compStartBps,
                        wantVbr = false,
                        requireStrictCbr = companionIsLandscapeH264,
                        wantHdr10 = false,
                        settings = safeSettings.copy(isVertical = !companionIsLandscapeH264, keyframeIntervalSec = 2, maxBFrames = 0)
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
            }
        }

        val (rawScreenW, rawScreenH, densityDpi) = readPhysicalDisplayMetrics()
        val panelLong = evenDimension(max(rawScreenW, rawScreenH).coerceAtLeast(1280))
        val panelShort = evenDimension(min(rawScreenW, rawScreenH).coerceAtLeast(720))

        val primaryShortSidePx = min(outWidth, outHeight)
        val (capWidth, capHeight) = if (safeSettings.isVertical && safeSettings.shortsCaptureCooler) {
            scaleCaptureForShortsCooler(
                panelLong, panelShort, safeSettings.framingMode, safeSettings.smartZoomPercent,
                coolerEnabled = true, outShortSidePx = primaryShortSidePx, hasActiveLoupes = hasAnyConfiguredLoupe()
            )
        } else {
            val w = if (safeSettings.isVertical && !isDisplayCurrentlyLandscape()) panelShort else panelLong
            w to (if (w == panelShort) panelLong else panelShort)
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
                        } catch (_: Exception) { true }
                        val stopReasonMsg = when {
                            !isScreenOn -> "Screen was locked/turned off (Android revokes screen capture on lock)."
                            !capturedContentVisible -> "Captured game closed in Single-App Capture mode (use 'Entire Screen' to survive game restarts)."
                            else -> "Android system or status-bar Cast chip stopped screen capture."
                        }
                        DiagnosticsLogger.log("CAPTURE_STOP", stopReasonMsg, "interactive=$isScreenOn visible=$capturedContentVisible")
                        onProjectionStoppedBySystem()
                    }
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    val safeW = evenDimension(width)
                    val safeH = evenDimension(height)
                    if (!isRunning) return
                    if (!shouldAcceptCaptureResize(safeSettings.isVertical, safeW, safeH, capturedContentVisible, 0, 0)) return
                    pendingCaptureResize.set(safeW to safeH)
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    if (isVisible == capturedContentVisible) return
                    capturedContentVisible = isVisible
                    if (!isVisible) pendingCaptureResize.set(null)
                    if (isRunning) {
                        DiagnosticsLogger.log(
                            "CAPTURE_VIS",
                            if (isVisible) "Single-app capture target returned to foreground." else "Single-app capture target moved to background; holding steady broadcast cadence.",
                            "visible=$isVisible"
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
            runEncoderDrainLoop(codec, finalReport.codecKey, originTimeNs / 1000L, true, onVideoConfig, onEncodedVideo)
        }, "SolVideoDrain").apply { start() }

        val eglLatch = CountDownLatch(1)
        val eglInitRef = AtomicReference(EglInitResult(false, false, if (preferEs30) 3 else 2, false, "Initializing"))
        val compSurf = compConfigured?.inputSurface
        renderThread = Thread({
            runGlRenderLoop(
                mediaProjection = mediaProjection,
                encoderInputSurface = encoderInputSurface,
                companionInputSurface = compSurf,
                companionWidth = compAlignedW,
                companionHeight = compAlignedH,
                preferGlEs30 = preferEs30,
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

        val latchCompleted = try { eglLatch.await(3000, TimeUnit.MILLISECONDS) } catch (_: Exception) { false }
        val eglInitResult = eglInitRef.get()

        if (!latchCompleted || !eglInitResult.primaryReady) {
            DiagnosticsLogger.log("GL_ERR", "Video capture/EGL initialization failed (latch=$latchCompleted ready=${eglInitResult.primaryReady}).")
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
            DiagnosticsLogger.log("DUAL_ENC", "$modeDesc active (${compAlignedW}x${compAlignedH}@${compFps}fps).", "encoder=${activeCompReport.encoderName}")
            companionDrainThread = Thread({
                runEncoderDrainLoop(activeCompCfg.codec, activeCompReport.codecKey, originTimeNs / 1000L, false, onCompanionConfig, onCompanionVideo)
            }, "SolCompanionDrain").apply { start() }
            true
        } else {
            if (activeCompCfg != null) releaseCompanionCodecSafely()
            false
        }

        return ActiveVideoInfo(
            codecKey = finalReport.codecKey,
            encoderName = finalReport.encoderName,
            outWidth = outWidth,
            outHeight = outHeight,
            fps = targetFps,
            isVbr = finalConfigured.actualIsVbr,
            isHdr10 = finalConfigured.actualIsHdr10 && eglInitResult.actualIs10Bit,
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
            val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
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

        // SolClarity™ 3.0 L1-Cached 16x16x16 Color LUT (16.0 KB VRAM, baked strictly on filter change)
        var colorLutTexId = 0
        var loadedLutSig = ""
        var lutEs30Buf: IntBuffer? = null
        var lutEs20Buf: ByteBuffer? = null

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

        var blurFboId = 0
        var blurFboTexId = 0
        var lastBlurFboUpdateMs = 0L
        var blurFboLastFlip = -1
        var blurFboLastSrcW = 0
        var blurFboLastSrcH = 0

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

        var glTotalDurNs = 0L
        var glTotalFrames = 0L
        var glWindowDurNs = 0L
        var glWindowFrames = 0
        var glPeakNs = 0L

        val primaryShortSidePx = min(outWidth, outHeight)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val phm = context.getSystemService(PerformanceHintManager::class.java)
                    adpfSession = phm?.createHintSession(intArrayOf(Process.myTid()), 1_000_000_000L / max(30, targetFps).toLong())
                } catch (_: Throwable) {
                }
            }

            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("EGL_DEFAULT_DISPLAY unavailable")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw IllegalStateException("eglInitialize failed")

            val chosenCfgTriple = SolGlCompositorHelper.chooseEncoderEglConfig(eglDisplay, preferGlEs30, use10BitEgl)
                ?: throw IllegalStateException("No recordable EGLConfig available")
            var eglConfig = chosenCfgTriple.first
            glClientVer = chosenCfgTriple.second
            var actual10BitEgl = chosenCfgTriple.third

            var ctx = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, glClientVer, EGL14.EGL_NONE), 0)
            if (ctx == EGL14.EGL_NO_CONTEXT && glClientVer == 3) {
                val fallback20 = SolGlCompositorHelper.chooseEncoderEglConfig(eglDisplay, wantEs30 = false, want10Bit = false)
                    ?: throw IllegalStateException("OpenGL ES 2.0 fallback failed")
                eglConfig = fallback20.first
                glClientVer = 2
                actual10BitEgl = false
                ctx = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            }
            if (ctx == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext failed")
            eglContext = ctx

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderInputSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("Primary eglCreateWindowSurface failed")

            if (companionInputSurface != null) {
                try {
                    val compCfg = if (actual10BitEgl) {
                        SolGlCompositorHelper.chooseEncoderEglConfig(eglDisplay, glClientVer >= 3, want10Bit = false)?.first ?: eglConfig
                    } else eglConfig
                    companionEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, compCfg, companionInputSurface, surfAttribs, 0)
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
                                    arrivalJitterNs = (arrivalJitterNs * 7L + abs(deltaNs - smoothedGamePeriodNs)) / 8L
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
                        if (wasFirst) frameSync.notifyAll()
                    }
                }
            }
            surfaceTexture = st
            val capSurf = Surface(st)
            captureSurface = capSurf

            var lastAppliedSurfaceFps = targetFps
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try { capSurf.setFrameRate(targetFps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) } catch (_: Throwable) {}
            }

            val createdVd = mediaProjection.createVirtualDisplay(
                "SolStreamCapture", activeCapW, activeCapH, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, capSurf, null, null
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            synchronized(codecReleaseLock) { virtualDisplay = createdVd }

            val lutTag = if (oesHandles.isEs30Program) "10-Bit 3D LUT" else "2D LUT"
            val summary = "OpenGL ES $glClientVer.0 SolClarity™ 3.0 ($lutTag" + (if (actual10BitEgl) " • HLG10)" else ")")
            activeGlEngineSummary = summary
            initNotified = true
            onEglInitialized(EglInitResult(true, companionEglSurface != EGL14.EGL_NO_SURFACE, glClientVer, actual10BitEgl, summary))
            DiagnosticsLogger.log("GL_INIT", "Initialized $activeGlEngineSummary + SolPhaseLock™ 2.0 (capture=${activeCapW}x${activeCapH} -> stream=${outWidth}x${outHeight}).")

            val fullQuadVerts = GlShaderBank.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            val oesTexCoords = GlShaderBank.createFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            val bitmapTexCoords = GlShaderBank.createFloatBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            val bannerTopVerts = GlShaderBank.createFloatBuffer(floatArrayOf(-0.92f, 0.78f, 0.92f, 0.78f, -0.92f, 0.95f, 0.92f, 0.95f))
            val bannerBottomVerts = GlShaderBank.createFloatBuffer(floatArrayOf(-0.92f, -0.95f, 0.92f, -0.95f, -0.92f, -0.78f, 0.92f, -0.78f))
            val loupeQuadVerts = GlShaderBank.createFloatBuffer(FloatArray(8))
            val loupeTexCoords = GlShaderBank.createFloatBuffer(FloatArray(8))

            val stMatrix = FloatArray(16)
            val mvpMatrix = FloatArray(16)
            val overlayMvpMatrix = FloatArray(16)
            val identityMvp = FloatArray(16)
            Matrix.setIdentityM(stMatrix, 0)
            Matrix.setIdentityM(identityMvp, 0)

            val outputFps = resolveCfrOutputFps(targetFps)
            val frameIntervalNs = 1_000_000_000L / outputFps.toLong()
            var nextRenderNs = System.nanoTime()
            var cfrFrameCounter = 0L
            var rationalPtsState = RationalPtsState()
            var lastSurfaceTsNs = -1L
            var freshWindowStartMs = SystemClock.elapsedRealtime()
            var lastRoiSig = ""
            var roiCurrentlyApplied = false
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
                    try { capSurf.setFrameRate(desiredCaptureFps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) } catch (_: Throwable) {}
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && adpfSession != null) {
                    val wantPowerEff = coolModeNow || (sceneNow != "LIVE")
                    if (wantPowerEff != lastAdpfPowerEff) {
                        lastAdpfPowerEff = wantPowerEff
                        try { adpfSession.setPreferPowerEfficiency(wantPowerEff) } catch (_: Throwable) {}
                    }
                }

                val nowNs = System.nanoTime()
                val waitNs = nextRenderNs - nowNs
                if (waitNs > 400_000L) {
                    if (!hasFirstFrame) {
                        synchronized(frameSync) {
                            if (!hasFirstFrame && isRunning) frameSync.wait(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                        }
                    } else {
                        LockSupport.parkNanos(waitNs - 200_000L)
                    }
                    if (!isRunning) break
                    continue
                }

                val workStartNs = System.nanoTime()
                val monoMs = SystemClock.elapsedRealtime()
                val frameIdx = cfrFrameCounter++

                // Bind primary EGL context at TOP of frame (before SurfaceTexture.updateTexImage, LUT/bitmap uploads & blur FBO)
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    consecutivePrimaryEglErrors++
                    if (consecutivePrimaryEglErrors >= 3) {
                        throw IllegalStateException("Primary eglMakeCurrent failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                    }
                    nextRenderNs = workStartNs + frameIntervalNs
                    continue
                }

                val allowTexturePullThisFrame = (sceneNow == "LIVE") && !(coolModeNow && targetFps > 30 && (frameIdx and 1L) != 0L)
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

                val phaseNudgeNs = if (sceneNow == "LIVE" && hasFirstFrame && !coolModeNow) {
                    computePhaseLockNudgeNs(workStartNs, capturedArrivalNs, capturedPeriodNs, capturedJitterNs, frameIntervalNs)
                } else 0L
                nextRenderNs += frameIntervalNs + phaseNudgeNs
                if (workStartNs - nextRenderNs > frameIntervalNs || nextRenderNs < workStartNs) {
                    nextRenderNs = workStartNs + frameIntervalNs
                }

                // 1.8s Debounced Step-Up-Only Live Shorts Capture Cooler Check
                if (isVerticalPrimary && liveShortsCaptureCooler && primaryShortSidePx <= 1080 && capturedContentVisible && activeCapW > activeCapH) {
                    val (desiredCapW, _) = scaleCaptureForShortsCooler(
                        panelLong, panelShort, liveFramingMode, liveSmartZoomPercent,
                        coolerEnabled = true, outShortSidePx = primaryShortSidePx, hasActiveLoupes = hasAnyConfiguredLoupe()
                    )
                    if (desiredCapW > activeCapW) {
                        if (pendingCoolerStepUpStartMs == 0L) pendingCoolerStepUpStartMs = monoMs
                        else if (monoMs - pendingCoolerStepUpStartMs >= SHORTS_COOLER_STEPUP_DEBOUNCE_MS) {
                            pendingCoolerStepUpStartMs = 0L
                            pendingCaptureResize.compareAndSet(null, panelLong to panelShort)
                        }
                    } else pendingCoolerStepUpStartMs = 0L
                } else pendingCoolerStepUpStartMs = 0L

                val pendingSize = pendingCaptureResize.getAndSet(null)
                if (pendingSize != null) {
                    val (rawReqW, rawReqH) = pendingSize
                    val (reqW, reqH) = if (isVerticalPrimary && liveShortsCaptureCooler) {
                        scaleCaptureForShortsCooler(rawReqW, rawReqH, liveFramingMode, liveSmartZoomPercent, true, primaryShortSidePx, hasAnyConfiguredLoupe())
                    } else rawReqW to rawReqH
                    if (shouldAcceptCaptureResize(isVerticalPrimary, reqW, reqH, capturedContentVisible, activeCapW, activeCapH)) {
                        activeCapW = reqW
                        activeCapH = reqH
                        try {
                            st.setDefaultBufferSize(activeCapW, activeCapH)
                            synchronized(codecReleaseLock) { virtualDisplay?.resize(activeCapW, activeCapH, densityDpi) }
                            DiagnosticsLogger.log("CAPTURE_RESIZE", "Adapted incoming capture size seamlessly.", "capture=${activeCapW}x${activeCapH} -> stream=${outWidth}x${outHeight}")
                        } catch (_: Exception) {}
                    }
                }

                if (pullNewTexture) {
                    st.updateTexImage()
                    st.getTransformMatrix(stMatrix)
                    val curTs = st.timestamp
                    if (curTs != lastSurfaceTsNs) { lastSurfaceTsNs = curTs; freshFramesInWindow++ } else repeatedFramesTotal++
                } else if (sceneNow == "LIVE" && hasFirstFrame) {
                    repeatedFramesTotal++
                }

                val elapsedMs = monoMs - freshWindowStartMs
                if (elapsedMs >= 1000L) {
                    actualFreshCaptureFps = ((freshFramesInWindow * 1000L) / elapsedMs).toInt()
                    DiagnosticsLogger.freshCaptureFps = actualFreshCaptureFps
                    DiagnosticsLogger.repeatedFramesCount = repeatedFramesTotal
                    if (glWindowFrames > 0) {
                        recentGlFrameMs = (glWindowDurNs.toDouble() / glWindowFrames.toDouble() / 1_000_000.0).toFloat()
                        glWindowDurNs = 0L
                        glWindowFrames = 0
                    }
                    if (glTotalFrames > 0L) {
                        sessionAvgGlFrameMs = (glTotalDurNs.toDouble() / glTotalFrames.toDouble() / 1_000_000.0).toFloat()
                        sessionPeakGlFrameMs = (glPeakNs.toDouble() / 1_000_000.0).toFloat()
                    }
                    freshWindowStartMs = monoMs
                    freshFramesInWindow = 0
                    if (isVerticalPrimary && capturedContentVisible && activeCapW < activeCapH && isDisplayCurrentlyLandscape()) {
                        pendingCaptureResize.compareAndSet(null, panelLong to panelShort)
                    }
                }

                // Event-Driven SolEye™ Psychovisual Hardware ROI (-2/+2 QP, zero 4s setParameters() spam, neutral reset on OFF/BRB)
                if (primarySupportsRoi) {
                    val roiGeom = computeShortsRoiGeometry(primaryOutW, primaryOutH, activeCapW, activeCapH)
                    val isLiveSceneNow = (sceneNow == "LIVE")
                    val curRoiSig = SolVideoEncoderHelper.buildRoiLayoutSignature(
                        width = primaryOutW,
                        height = primaryOutH,
                        mode = liveRoiMode,
                        isVerticalShorts = roiGeom.isVerticalShorts,
                        shortsSharpScaleY = roiGeom.sharpScaleY,
                        shortsTranslateY = roiGeom.translateY,
                        hasActiveLoupes = roiGeom.hasActiveLoupes,
                        isLiveScene = isLiveSceneNow
                    )
                    if (shouldPushEventDrivenRoi(curRoiSig, lastRoiSig)) {
                        lastRoiSig = curRoiSig
                        val disableRoiNow = !isLiveSceneNow || liveRoiMode.equals("OFF", ignoreCase = true)
                        videoCodecInstance?.let { activeCodec ->
                            if (disableRoiNow) {
                                if (roiCurrentlyApplied) {
                                    SolVideoEncoderHelper.pushSolEyeRoiRegions(
                                        activeCodec,
                                        primarySupportsRoi,
                                        primaryEncoderName,
                                        SolVideoEncoderHelper.buildNeutralResetRoiRegion(primaryOutW, primaryOutH)
                                    )
                                    roiCurrentlyApplied = false
                                }
                            } else {
                                val regions = buildSolEyeRoiRegions(
                                    width = primaryOutW,
                                    height = primaryOutH,
                                    mode = liveRoiMode,
                                    isVerticalShorts = roiGeom.isVerticalShorts,
                                    shortsSharpScaleY = roiGeom.sharpScaleY,
                                    shortsTranslateY = roiGeom.translateY,
                                    hasActiveLoupes = roiGeom.hasActiveLoupes
                                )
                                if (regions.isNotEmpty()) {
                                    SolVideoEncoderHelper.pushSolEyeRoiRegions(activeCodec, primarySupportsRoi, primaryEncoderName, regions)
                                    roiCurrentlyApplied = true
                                }
                            }
                        }
                    }
                }

                val sceneChanged = (sceneNow != prevSceneMode)
                if (sceneChanged) prevSceneMode = sceneNow
                if (shouldRequestPacingSyncFrame(sceneChanged, false, outputFps, targetFps, monoMs - lastWallKeyframePushMs, configuredKeyframeSec)) {
                    lastWallKeyframePushMs = monoMs
                    requestSyncFrame()
                }

                val curRev = SolSceneAssetStore.currentRevision()
                if (curRev != seenAssetRevision) {
                    seenAssetRevision = curRev
                    loadedSceneSlotKey = ""
                    overlayLoadAttemptedRev = -1
                    posterLoadAttemptedRev = -1
                    if (overlayTexId != 0) { GlShaderBank.deleteTexture2d(overlayTexId); overlayTexId = 0 }
                    if (posterTexId != 0) { GlShaderBank.deleteTexture2d(posterTexId); posterTexId = 0 }
                    if (pngTuberIdleTexId != 0) { GlShaderBank.deleteTexture2d(pngTuberIdleTexId); pngTuberIdleTexId = 0 }
                    if (pngTuberTalkTexId != 0) { GlShaderBank.deleteTexture2d(pngTuberTalkTexId); pngTuberTalkTexId = 0 }
                    loadedPngTuberGender = ""
                }

                if (sceneNow != "LIVE") {
                    val wantKey = if (sceneNow == "SECURITY_ALERT") {
                        "SECURITY_ALERT:$isVerticalPrimary:$securityAlertHeadline:$securityAlertSubtitle"
                    } else "$sceneNow:$isVerticalPrimary:${liveBannerText.trim()}"
                    if (sceneTexId == 0 || loadedSceneSlotKey != wantKey) {
                        if (sceneTexId != 0) GlShaderBank.deleteTexture2d(sceneTexId)
                        val bmp = if (sceneNow == "SECURITY_ALERT") {
                            SolGlCompositorHelper.buildSecurityAlertSlateBitmap(isVerticalPrimary, securityAlertHeadline, securityAlertSubtitle)
                        } else {
                            val slot = if (sceneNow == "STARTING_SOON") SolSceneAssetStore.AssetSlot.STARTING_SOON else SolSceneAssetStore.AssetSlot.BRB_SCENE
                            SolSceneAssetStore.loadOrGenerateSceneBitmap(context, slot, isVerticalPrimary, liveBannerText)
                        }
                        sceneTexId = GlShaderBank.uploadBitmapTexture2d(bmp)
                        bmp.recycle()
                        loadedSceneSlotKey = wantKey
                    }
                } else if (sceneTexId != 0 || loadedSceneSlotKey.isNotEmpty()) {
                    GlShaderBank.deleteTexture2d(sceneTexId); sceneTexId = 0; loadedSceneSlotKey = ""
                }

                if (liveOverlayImageEnabled) {
                    if (overlayTexId == 0 && overlayLoadAttemptedRev != curRev) {
                        overlayLoadAttemptedRev = curRev
                        SolSceneAssetStore.loadSavedBitmapForGl(context, SolSceneAssetStore.AssetSlot.OVERLAY_PNG)?.let { bmp ->
                            overlayBitmapW = max(1, bmp.width); overlayBitmapH = max(1, bmp.height)
                            overlayTexId = GlShaderBank.uploadBitmapTexture2d(bmp); bmp.recycle()
                        }
                    }
                } else {
                    if (overlayTexId != 0) { GlShaderBank.deleteTexture2d(overlayTexId); overlayTexId = 0 }
                    overlayLoadAttemptedRev = -1
                }

                val needPoster = (isVerticalPrimary || companionEglSurface != EGL14.EGL_NO_SURFACE) && liveShortsBackdropMode == "POSTER"
                if (needPoster) {
                    if (posterTexId == 0 && posterLoadAttemptedRev != curRev) {
                        posterLoadAttemptedRev = curRev
                        SolSceneAssetStore.loadSavedBitmapForGl(context, SolSceneAssetStore.AssetSlot.SHORTS_POSTER)?.let { bmp ->
                            posterTexId = GlShaderBank.uploadBitmapTexture2d(bmp); bmp.recycle()
                        }
                    }
                } else {
                    if (posterTexId != 0) { GlShaderBank.deleteTexture2d(posterTexId); posterTexId = 0 }
                    posterLoadAttemptedRev = -1
                }

                val visualState = snapshotVisualDrawState()

                // SolClarity™ 3.0 CPU-Baked 16x16x16 Color LUT (0.00 ms steady-state; ~0.3 ms strictly on filter tap)
                val isIdentityLut = SolColorLutBaker.isIdentityColorConfig(
                    gradeMode = visualState.cinemaGradeMode,
                    vividEnabled = visualState.amoledVivid,
                    colorTempFilter = visualState.colorTempFilter,
                    shadowBoostEnabled = visualState.shadowBoost
                )
                if (!isIdentityLut) {
                    val wantLutSig = SolColorLutBaker.buildLutSignature(
                        gradeMode = visualState.cinemaGradeMode,
                        vividEnabled = visualState.amoledVivid,
                        colorTempFilter = visualState.colorTempFilter,
                        shadowBoostEnabled = visualState.shadowBoost,
                        isHdr10 = actual10BitEgl
                    )
                    if (colorLutTexId == 0 || wantLutSig != loadedLutSig) {
                        if (oesHandles.isEs30Program) {
                            val buf = lutEs30Buf ?: SolColorLutBaker.createEs30LutIntBuffer().also { lutEs30Buf = it }
                            SolColorLutBaker.bakeEs30Lut10BitInto(
                                dest = buf,
                                gradeMode = visualState.cinemaGradeMode,
                                vividEnabled = visualState.amoledVivid,
                                colorTempFilter = visualState.colorTempFilter,
                                shadowBoostEnabled = visualState.shadowBoost,
                                isHdr10 = actual10BitEgl
                            )
                            colorLutTexId = GlShaderBank.uploadOrUpdateLut3dEs30(colorLutTexId, buf)
                        } else {
                            val buf = lutEs20Buf ?: SolColorLutBaker.createEs20LutByteBuffer().also { lutEs20Buf = it }
                            SolColorLutBaker.bakeEs20StripRgba8Into(
                                dest = buf,
                                gradeMode = visualState.cinemaGradeMode,
                                vividEnabled = visualState.amoledVivid,
                                colorTempFilter = visualState.colorTempFilter,
                                shadowBoostEnabled = visualState.shadowBoost,
                                isHdr10 = actual10BitEgl
                            )
                            colorLutTexId = GlShaderBank.uploadOrUpdateLut2dEs20(colorLutTexId, buf)
                        }
                        loadedLutSig = if (colorLutTexId != 0) wantLutSig else ""
                    }
                }
                val colorLutEnabledNow = !isIdentityLut && colorLutTexId != 0

                // 10 Hz Cached Low-Res 9:16 Blur FBO (TBDR glClear avoids DRAM tile reload on mobile GPUs)
                val hasVerticalTarget = isVerticalPrimary ||
                    (companionEglSurface != EGL14.EGL_NO_SURFACE && companionHeight > companionWidth && !companionPausedByThermal)
                val wantsBlurBackdrop = liveShortsBackdropMode == "BLUR" || (liveShortsBackdropMode == "POSTER" && posterTexId == 0)
                val needCachedBlurFbo = !actual10BitEgl && sceneNow == "LIVE" && hasFirstFrame &&
                    hasVerticalTarget && activeCapW > activeCapH && liveFramingMode != "FILL" && wantsBlurBackdrop

                if (needCachedBlurFbo) {
                    if (blurFboId == 0 || blurFboTexId == 0) {
                        val createdFbo = SolGlCompositorHelper.createLowResBlurFbo()
                        blurFboId = createdFbo.first; blurFboTexId = createdFbo.second; lastBlurFboUpdateMs = 0L
                    }
                    val blurNeedsRefresh = blurFboId != 0 && blurFboTexId != 0 && (
                        lastBlurFboUpdateMs == 0L ||
                            monoMs - lastBlurFboUpdateMs >= SolGlCompositorHelper.BLUR_FBO_REFRESH_INTERVAL_MS ||
                            blurFboLastFlip != visualState.landscapeFlip ||
                            blurFboLastSrcW != activeCapW ||
                            blurFboLastSrcH != activeCapH
                        )
                    if (blurNeedsRefresh) {
                        lastBlurFboUpdateMs = monoMs
                        blurFboLastFlip = visualState.landscapeFlip
                        blurFboLastSrcW = activeCapW
                        blurFboLastSrcH = activeCapH
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFboId)
                        GLES20.glViewport(0, 0, SolGlCompositorHelper.BLUR_FBO_WIDTH, SolGlCompositorHelper.BLUR_FBO_HEIGHT)
                        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        SolGlCompositorHelper.computeFramingMatrixAndScaleRatio(
                            mvpMatrix, activeCapW, activeCapH,
                            SolGlCompositorHelper.BLUR_FBO_WIDTH, SolGlCompositorHelper.BLUR_FBO_HEIGHT,
                            "FILL", 100, visualState.landscapeFlip, 0.0f
                        )
                        SolGlCompositorHelper.drawOesGameplayQuad(
                            v = visualState,
                            h = oesHandles,
                            oesTexId = oesTexId,
                            mvp = mvpMatrix,
                            texMatrix = stMatrix,
                            verts = fullQuadVerts,
                            texCoords = oesTexCoords,
                            srcW = activeCapW,
                            srcH = activeCapH,
                            dstW = SolGlCompositorHelper.BLUR_FBO_WIDTH,
                            dstH = SolGlCompositorHelper.BLUR_FBO_HEIGHT,
                            scaleRatio = 1.0f,
                            isBlurPass = true,
                            coolModeActive = coolModeNow,
                            isHdr10 = false,
                            colorLutTexId = colorLutTexId,
                            colorLutEnabled = false
                        )
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    }
                } else if (blurFboId != 0 || blurFboTexId != 0) {
                    SolGlCompositorHelper.releaseBlurFbo(blurFboId, blurFboTexId)
                    blurFboId = 0; blurFboTexId = 0; lastBlurFboUpdateMs = 0L
                    blurFboLastFlip = -1; blurFboLastSrcW = 0; blurFboLastSrcH = 0
                }

                val wantBanner = liveBannerEnabled && liveBannerText.isNotBlank()
                val curBannerSig = if (wantBanner) "${liveBannerPosition}:${liveBannerText.trim()}" else ""
                if (wantBanner) {
                    if (curBannerSig != loadedBannerSig) {
                        if (bannerTexId != 0) GlShaderBank.deleteTexture2d(bannerTexId)
                        val bBmp = SolSceneAssetStore.buildLiveBannerBitmap(liveBannerText.trim())
                        bannerTexId = if (bBmp != null) GlShaderBank.uploadBitmapTexture2d(bBmp).also { bBmp.recycle() } else 0
                        loadedBannerSig = curBannerSig
                    }
                } else if (bannerTexId != 0 || loadedBannerSig.isNotEmpty()) {
                    GlShaderBank.deleteTexture2d(bannerTexId); bannerTexId = 0; loadedBannerSig = ""
                }

                if (liveHudTelemetryEnabled) {
                    if (hudTexId == 0 || monoMs - lastHudUpdateMs >= HUD_REFRESH_INTERVAL_MS) {
                        lastHudUpdateMs = monoMs
                        val shownFps = if (actualEncodedFps > 0) actualEncodedFps else outputFps
                        val rawMbps = if (actualEncodedBitrateBps > 0) actualEncodedBitrateBps / 1_000_000f else currentBitrateBps / 1_000_000f
                        hudSmoothedMbps = SolHudAndQrRenderer.smoothHudBitrateMbps(hudSmoothedMbps, rawMbps)
                        val hudSig = buildHudDirtySignature(shownFps, liveHudTempC, hudSmoothedMbps, coolModeNow)
                        if (hudTexId == 0 || hudSig != lastHudRenderSig) {
                            lastHudRenderSig = hudSig
                            val scratch = hudScratchBitmap ?: SolHudAndQrRenderer.createHudScratchBitmap().also { hudScratchBitmap = it }
                            SolHudAndQrRenderer.renderHudIntoBitmap(scratch, shownFps, liveHudTempC, hudSmoothedMbps, coolModeNow)
                            if (hudTexId == 0) hudTexId = GlShaderBank.uploadBitmapTexture2d(scratch)
                            else GlShaderBank.updateBitmapTexture2d(hudTexId, scratch)
                        }
                    }
                } else {
                    if (hudTexId != 0) { GlShaderBank.deleteTexture2d(hudTexId); hudTexId = 0 }
                    hudScratchBitmap?.let { bmp -> if (!bmp.isRecycled) bmp.recycle(); hudScratchBitmap = null }
                    lastHudUpdateMs = 0L; lastHudRenderSig = ""; hudSmoothedMbps = 0f
                }

                val wantQr = liveQrOverlayEnabled && liveQrOverlayText.isNotBlank()
                val curQrSig = if (wantQr) liveQrOverlayText.trim() else ""
                if (wantQr) {
                    if (curQrSig != loadedQrSig) {
                        if (qrTexId != 0) GlShaderBank.deleteTexture2d(qrTexId)
                        val qrBmp = SolHudAndQrRenderer.generateQrOverlayBitmap(curQrSig)
                        qrTexId = if (qrBmp != null) GlShaderBank.uploadBitmapTexture2d(qrBmp, nearestFilter = true).also { qrBmp.recycle() } else 0
                        loadedQrSig = curQrSig
                    }
                } else if (qrTexId != 0 || loadedQrSig.isNotEmpty()) {
                    GlShaderBank.deleteTexture2d(qrTexId); qrTexId = 0; loadedQrSig = ""
                }

                if (livePngTuberEnabled) {
                    val genderNow = liveVoiceGenderProfile
                    if (pngTuberIdleTexId == 0 || loadedPngTuberGender != genderNow) {
                        if (pngTuberIdleTexId != 0) { GlShaderBank.deleteTexture2d(pngTuberIdleTexId); pngTuberIdleTexId = 0 }
                        if (pngTuberTalkTexId != 0) { GlShaderBank.deleteTexture2d(pngTuberTalkTexId); pngTuberTalkTexId = 0 }
                        val (idleBmp, talkBmp) = SolSceneAssetStore.loadPngTuberPairForGl(context, genderNow)
                        pngTuberBmpW = max(1, idleBmp.width); pngTuberBmpH = max(1, idleBmp.height)
                        pngTuberIdleTexId = GlShaderBank.uploadBitmapTexture2d(idleBmp); idleBmp.recycle()
                        if (talkBmp != null) { pngTuberTalkTexId = GlShaderBank.uploadBitmapTexture2d(talkBmp); talkBmp.recycle() }
                        loadedPngTuberGender = genderNow
                    }
                    if (liveVoiceSpeaking) lastVoiceActiveMs = monoMs
                    val targetBounce = if (liveVoiceSpeaking || (monoMs - lastVoiceActiveMs < PNGTUBER_TALK_HOLD_MS)) 1.0f else 0.0f
                    pngTuberBounceFrac += (targetBounce - pngTuberBounceFrac) * 0.35f
                } else {
                    if (pngTuberIdleTexId != 0) { GlShaderBank.deleteTexture2d(pngTuberIdleTexId); pngTuberIdleTexId = 0 }
                    if (pngTuberTalkTexId != 0) { GlShaderBank.deleteTexture2d(pngTuberTalkTexId); pngTuberTalkTexId = 0 }
                    loadedPngTuberGender = ""; pngTuberBounceFrac = 0f
                }

                val activePngTuberTexId = if (!livePngTuberEnabled || pngTuberIdleTexId == 0) 0
                else if ((liveVoiceSpeaking || (monoMs - lastVoiceActiveMs < PNGTUBER_TALK_HOLD_MS)) && pngTuberTalkTexId != 0) pngTuberTalkTexId
                else pngTuberIdleTexId

                val (ptsNs, nextRationalState) = computeRationalPtsNs(rationalPtsState, max(1_000L, System.nanoTime() - originTimeNs), outputFps)
                rationalPtsState = nextRationalState

                val primaryPassArgs = SolGlCompositorHelper.CompositePassArgs(
                    visual = visualState, oesHandles = oesHandles, rgbaHandles = rgbaHandles, oesTexId = oesTexId,
                    sceneNow = sceneNow, sceneTexId = sceneTexId, posterTexId = posterTexId, cachedBlurTexId = blurFboTexId,
                    overlayTexId = overlayTexId, overlayBmpW = overlayBitmapW, overlayBmpH = overlayBitmapH,
                    hudTexId = hudTexId, qrTexId = qrTexId, pngTuberTexId = activePngTuberTexId,
                    pngTuberBmpW = pngTuberBmpW, pngTuberBmpH = pngTuberBmpH, pngTuberBounceFrac = pngTuberBounceFrac,
                    bannerTexId = bannerTexId, hasFirstFrame = hasFirstFrame, coolModeActive = coolModeNow,
                    srcW = activeCapW, srcH = activeCapH, dstW = outWidth, dstH = outHeight, isHdr10Surface = actual10BitEgl,
                    fullQuadVerts = fullQuadVerts, bannerTopVerts = bannerTopVerts, bannerBottomVerts = bannerBottomVerts,
                    loupeQuadVerts = loupeQuadVerts, loupeTexCoords = loupeTexCoords, oesTexCoords = oesTexCoords,
                    bitmapTexCoords = bitmapTexCoords, stMatrix = stMatrix, mvpMatrix = mvpMatrix,
                    overlayMvpMatrix = overlayMvpMatrix, identityMvp = identityMvp,
                    colorLutTexId = colorLutTexId, colorLutEnabled = colorLutEnabledNow
                )
                SolGlCompositorHelper.renderCompositePass(primaryPassArgs)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
                if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                    consecutivePrimaryEglErrors++
                    if (consecutivePrimaryEglErrors >= 3) {
                        throw IllegalStateException("Primary eglSwapBuffers failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                    }
                } else {
                    consecutivePrimaryEglErrors = 0
                }

                var manualScreenshotRan = false
                pendingScreenshotCallback.getAndSet(null)?.let { shotCallback ->
                    manualScreenshotRan = true
                    SolGlCompositorHelper.captureCleanFboScreenshot(
                        appContext = context.applicationContext,
                        screenshotInFlight = screenshotInFlight,
                        glClientVer = glClientVer,
                        primaryW = outWidth,
                        primaryH = outHeight,
                        baseArgs = primaryPassArgs,
                        onComplete = shotCallback
                    )
                }

                if (companionEglSurface != EGL14.EGL_NO_SURFACE && !companionPausedByThermal) {
                    if (!EGL14.eglMakeCurrent(eglDisplay, companionEglSurface, companionEglSurface, eglContext)) {
                        DiagnosticsLogger.log("DUAL_ERR", "Companion EGL makeCurrent failed; stopping secondary companion target.")
                        try { EGL14.eglDestroySurface(eglDisplay, companionEglSurface) } catch (_: Exception) {}
                        companionEglSurface = EGL14.EGL_NO_SURFACE
                        onCompanionPipelineStopped?.invoke("Companion EGL makeCurrent failed")
                    } else {
                        SolGlCompositorHelper.renderCompositePass(
                            primaryPassArgs.copy(dstW = companionWidth, dstH = companionHeight, isHdr10Surface = false)
                        )
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, companionEglSurface, ptsNs)
                        if (!EGL14.eglSwapBuffers(eglDisplay, companionEglSurface)) {
                            DiagnosticsLogger.log("DUAL_ERR", "Companion EGL swapBuffers failed; stopping secondary companion target.")
                            try { EGL14.eglDestroySurface(eglDisplay, companionEglSurface) } catch (_: Exception) {}
                            companionEglSurface = EGL14.EGL_NO_SURFACE
                            onCompanionPipelineStopped?.invoke("Companion EGL swapBuffers failed")
                        }
                    }
                }

                val workDurNs = System.nanoTime() - workStartNs
                if (!manualScreenshotRan && sceneNow == "LIVE" && hasFirstFrame && workDurNs > 0L) {
                    glTotalDurNs += workDurNs
                    glTotalFrames++
                    glWindowDurNs += workDurNs
                    glWindowFrames++
                    if (workDurNs > glPeakNs) glPeakNs = workDurNs
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && adpfSession != null) {
                    try { adpfSession.reportActualWorkDuration(workDurNs) } catch (_: Throwable) {}
                }
            }
        } catch (e: Exception) {
            if (!initNotified) {
                initNotified = true
                onEglInitialized(EglInitResult(false, false, 2, false, "EGL Error"))
            }
            if (isRunning) {
                val msg = "Video OpenGL render loop interrupted (${e.javaClass.simpleName}: ${e.message ?: "unknown"})."
                DiagnosticsLogger.log("GL_ERR", msg, e.javaClass.name)
                onFatalPipelineError?.invoke(msg)
            }
        } finally {
            if (glTotalFrames > 0L) {
                sessionAvgGlFrameMs = (glTotalDurNs.toDouble() / glTotalFrames.toDouble() / 1_000_000.0).toFloat()
                sessionPeakGlFrameMs = (glPeakNs.toDouble() / 1_000_000.0).toFloat()
            }
            renderThread = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) try { adpfSession?.close() } catch (_: Throwable) {}
            releaseVirtualDisplaySafely()
            try { captureSurface?.release() } catch (_: Exception) {}
            try { surfaceTexture?.release() } catch (_: Exception) {}

            SolGlCompositorHelper.releaseBlurFbo(blurFboId, blurFboTexId)
            GlShaderBank.deleteTexture2d(colorLutTexId)
            GlShaderBank.deleteTexture2d(sceneTexId)
            GlShaderBank.deleteTexture2d(overlayTexId)
            GlShaderBank.deleteTexture2d(posterTexId)
            GlShaderBank.deleteTexture2d(bannerTexId)
            GlShaderBank.deleteTexture2d(hudTexId)
            GlShaderBank.deleteTexture2d(qrTexId)
            GlShaderBank.deleteTexture2d(pngTuberIdleTexId)
            GlShaderBank.deleteTexture2d(pngTuberTalkTexId)
            hudScratchBitmap?.let { bmp -> try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {} }
            if (oesTexId != 0) try { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) } catch (_: Exception) {}
            if (oesProg != 0) try { GLES20.glDeleteProgram(oesProg) } catch (_: Exception) {}
            if (rgbaProg != 0) try { GLES20.glDeleteProgram(rgbaProg) } catch (_: Exception) {}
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

    private fun runEncoderDrainLoop(
        codec: MediaCodec,
        codecKey: String,
        originTimeUs: Long,
        isPrimaryStream: Boolean,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit,
        onEncodedVideo: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        val initialSlotBytes = resolveInitialPacketPoolSlotBytes(if (isPrimaryStream) max(primaryOutW, primaryOutH) else 1920)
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
        var qpProbeFrameCounter = 0L
        var consecutiveTransientErrors = 0

        try {
            while (isRunning) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(bufferInfo, 15_000L)
                } catch (ce: MediaCodec.CodecException) {
                    if (shouldRetryTransientCodecException(ce.isTransient, isRunning, consecutiveTransientErrors)) {
                        consecutiveTransientErrors++
                        DiagnosticsLogger.log("ENC_TRANSIENT", "Video encoder transient stall #$consecutiveTransientErrors/$MAX_TRANSIENT_CODEC_RETRIES; retrying.", ce.diagnosticInfo)
                        try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (isRunning) {
                        if (isPrimaryStream) {
                            val msg = "Hardware video encoder fatal error (${ce.diagnosticInfo})."
                            DiagnosticsLogger.log("ENC_ERR", msg, ce.message ?: "")
                            onFatalPipelineError?.invoke(msg)
                        } else onCompanionPipelineStopped?.invoke("Companion encoder fatal error")
                    }
                    break
                }

                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    consecutiveTransientErrors = 0
                    val outFmt = codec.outputFormat
                    if (isPrimaryStream && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && outFmt.containsKey(MediaFormat.KEY_VIDEO_QP_AVERAGE)) {
                        val qp = outFmt.getInteger(MediaFormat.KEY_VIDEO_QP_AVERAGE)
                        if (qp in 0..63) { qpSumInWindow += qp; qpCountInWindow++ }
                    }
                    val fmtSig = SolVideoEncoderHelper.buildFormatSignature(outFmt)
                    if (isPrimaryStream && fmtSig != lastLoggedFormatSig) {
                        lastLoggedFormatSig = fmtSig
                        SolVideoEncoderHelper.logActualEncoderOutputFormat(outFmt, codecKey)
                    }
                    val combinedCsd = SolVideoEncoderHelper.combineCsdBuffers(outFmt)
                    if (combinedCsd != null && (lastSentConfigSig == null || !combinedCsd.contentEquals(lastSentConfigSig))) {
                        lastSentConfigSig = combinedCsd
                        SolVideoEncoderHelper.extractAndSendCodecHeaders(outFmt, codecKey, combinedCsd, onVideoConfig)
                    }
                    continue
                }
                if (outIdx < 0) continue

                consecutiveTransientErrors = 0
                val isConfigFlag = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                // Strided 4 Hz QP sampling (1 in 15 frames) cuts MediaCodec.getOutputFormat() JNI/GC churn by -93.3%
                if (isPrimaryStream &&
                    !isConfigFlag &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    shouldSampleQpOnFrame(qpProbeFrameCounter++)
                ) {
                    try {
                        val frameFmt = codec.getOutputFormat(outIdx)
                        if (frameFmt.containsKey(MediaFormat.KEY_VIDEO_QP_AVERAGE)) {
                            val qp = frameFmt.getInteger(MediaFormat.KEY_VIDEO_QP_AVERAGE)
                            if (qp in 0..63) { qpSumInWindow += qp; qpCountInWindow++ }
                        }
                    } catch (_: Exception) {}
                }

                val outBuf = codec.getOutputBuffer(outIdx)

                if (outBuf != null && bufferInfo.size > 0) {
                    if (isConfigFlag) {
                        val dup = outBuf.duplicate().apply { position(bufferInfo.offset); limit(bufferInfo.offset + bufferInfo.size) }
                        val cfgBytes = ByteArray(dup.remaining()).also { dup.get(it) }
                        if (lastSentConfigSig == null || !cfgBytes.contentEquals(lastSentConfigSig)) {
                            lastSentConfigSig = cfgBytes
                            SolVideoEncoderHelper.extractHeadersFromConfigBuffer(outBuf, bufferInfo, codecKey, onVideoConfig)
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
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        targetBuf.put(outBuf)
                        targetBuf.flip()

                        if (!ptsBaseLocked) {
                            ptsBaseUs = if (originTimeUs > 2_000_000L && bufferInfo.presentationTimeUs >= originTimeUs - 500_000L) {
                                min(originTimeUs, bufferInfo.presentationTimeUs)
                            } else 0L
                            ptsBaseLocked = true
                        }
                        var adjPtsUs = max(0L, bufferInfo.presentationTimeUs - ptsBaseUs)
                        if (adjPtsUs < lastSentPtsUs) adjPtsUs = lastSentPtsUs + 1_000L
                        lastSentPtsUs = adjPtsUs
                        if (isPrimaryStream) lastSentVideoPtsUs = adjPtsUs

                        val outInfo = infoPool[slot].apply { set(0, bufferInfo.size, adjPtsUs, bufferInfo.flags) }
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
                } else onCompanionPipelineStopped?.invoke("Companion encoder fatal error")
            }
        } catch (e: Exception) {
            if (isRunning) {
                if (isPrimaryStream) {
                    val msg = "Hardware video encoder stopped unexpectedly (${e.javaClass.simpleName})."
                    DiagnosticsLogger.log("ENC_ERR", msg, e.message ?: "")
                    onFatalPipelineError?.invoke(msg)
                } else onCompanionPipelineStopped?.invoke("Companion encoder stopped")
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

    companion object {
        private const val SCREENSHOT_COOLDOWN_MS = 3_000L
        private const val HUD_REFRESH_INTERVAL_MS = 2_000L
        private const val PNGTUBER_TALK_HOLD_MS = 140L
        private const val SHORTS_COOLER_STEPUP_DEBOUNCE_MS = 1_800L

        internal const val QP_SAMPLE_STRIDE = 15L

        internal const val MAX_TRANSIENT_CODEC_RETRIES = SolVideoEncoderHelper.MAX_TRANSIENT_CODEC_RETRIES
        internal const val RATIONAL_PTS_STALL_SNAP_NS = SolVideoEncoderHelper.RATIONAL_PTS_STALL_SNAP_NS
        internal const val PHASE_LOCK_DEADBAND_NS = SolVideoEncoderHelper.PHASE_LOCK_DEADBAND_NS
        internal const val PHASE_LOCK_MAX_NUDGE_NS = SolVideoEncoderHelper.PHASE_LOCK_MAX_NUDGE_NS
        internal const val PHASE_LOCK_MAX_JITTER_NS = SolVideoEncoderHelper.PHASE_LOCK_MAX_JITTER_NS

        internal fun shouldSampleQpOnFrame(frameIndex: Long): Boolean =
            frameIndex >= 0L && (frameIndex % QP_SAMPLE_STRIDE) == 0L

        internal fun shouldPushEventDrivenRoi(currentSig: String, lastSig: String): Boolean =
            currentSig.isNotEmpty() && currentSig != lastSig

        internal fun computeRationalPtsNs(state: RationalPtsState, nowRelNs: Long, outputFps: Int): Pair<Long, RationalPtsState> =
            SolVideoEncoderHelper.computeRationalPtsNs(state, nowRelNs, outputFps)

        internal fun buildSolEyeRoiRegions(
            width: Int,
            height: Int,
            mode: String,
            isVerticalShorts: Boolean,
            shortsSharpScaleY: Float = 0.45f,
            shortsTranslateY: Float = 0.0f,
            hasActiveLoupes: Boolean = false
        ): List<RoiRegion> = SolVideoEncoderHelper.buildSolEyeRoiRegions(
            width, height, mode, isVerticalShorts, shortsSharpScaleY, shortsTranslateY, hasActiveLoupes
        )

        internal fun formatLegacyRoiRectSpec(regions: List<RoiRegion>): String =
            SolVideoEncoderHelper.formatLegacyRoiRectSpec(regions)

        internal fun resolveInitialPacketPoolSlotBytes(maxDimPx: Int): Int =
            SolVideoEncoderHelper.resolveInitialPacketPoolSlotBytes(maxDimPx)

        internal fun resolveCfrOutputFps(targetFps: Int): Int =
            SolVideoEncoderHelper.resolveCfrOutputFps(targetFps)

        internal fun resolveCfrCaptureFps(targetFps: Int, sceneMode: String, coolModeActive: Boolean): Int =
            SolVideoEncoderHelper.resolveCfrCaptureFps(targetFps, sceneMode, coolModeActive)

        internal fun computeFramingNdcScale(srcW: Int, srcH: Int, dstW: Int, dstH: Int, mode: String, smartZoomPct: Int): Pair<Float, Float> =
            SolGlCompositorHelper.computeFramingNdcScale(srcW, srcH, dstW, dstH, mode, smartZoomPct)

        internal fun computeFramingPixelScaleRatio(srcW: Int, srcH: Int, dstW: Int, dstH: Int, mode: String, smartZoomPct: Int): Float =
            SolGlCompositorHelper.computeFramingPixelScaleRatio(srcW, srcH, dstW, dstH, mode, smartZoomPct)

        internal fun computePhaseLockNudgeNs(
            wakeNs: Long,
            lastArrivalNs: Long,
            smoothedGamePeriodNs: Long,
            arrivalJitterNs: Long,
            frameIntervalNs: Long
        ): Long = SolVideoEncoderHelper.computePhaseLockNudgeNs(wakeNs, lastArrivalNs, smoothedGamePeriodNs, arrivalJitterNs, frameIntervalNs)

        internal fun buildHudDirtySignature(fps: Int, tempC: Float, mbps: Float, isCoolMode: Boolean): String =
            SolGlCompositorHelper.buildHudDirtySignature(fps, tempC, mbps, isCoolMode)

        internal fun shouldRequestPacingSyncFrame(
            sceneChanged: Boolean,
            fpsChanged: Boolean,
            effectiveFps: Int,
            targetFps: Int,
            elapsedSinceLastSyncMs: Long,
            keyframeIntervalSec: Int
        ): Boolean = SolVideoEncoderHelper.shouldRequestPacingSyncFrame(
            sceneChanged, fpsChanged, effectiveFps, targetFps, elapsedSinceLastSyncMs, keyframeIntervalSec
        )

        internal fun shouldRetryTransientCodecException(isTransient: Boolean, isRunning: Boolean, consecutiveTransientErrors: Int): Boolean =
            SolVideoEncoderHelper.shouldRetryTransientCodecException(isTransient, isRunning, consecutiveTransientErrors)

        internal fun scaleCaptureForShortsCooler(
            rawW: Int,
            rawH: Int,
            framingMode: String,
            smartZoomPercent: Int,
            coolerEnabled: Boolean,
            outShortSidePx: Int = 1080,
            hasActiveLoupes: Boolean = false
        ): Pair<Int, Int> = SolGlCompositorHelper.scaleCaptureForShortsCooler(
            rawW, rawH, framingMode, smartZoomPercent, coolerEnabled, outShortSidePx, hasActiveLoupes
        )

        internal fun computeShortsVerticalOffsetNdc(
            isVerticalDst: Boolean,
            isLandscapeSrc: Boolean,
            framingMode: String,
            sharpScaleY: Float,
            anchorMode: String
        ): Float = SolGlCompositorHelper.computeShortsVerticalOffsetNdc(isVerticalDst, isLandscapeSrc, framingMode, sharpScaleY, anchorMode)

        internal fun resolveShortsLoupeSourceCrop(loupeMode: String, isMinimap: Boolean): CropUvRect? =
            SolGlCompositorHelper.resolveShortsLoupeSourceCrop(loupeMode, isMinimap)

        internal fun isMinimapLoupeSuppressedByShield(minimapLoupe: String, shieldEnabled: Boolean, shieldCorner: String): Boolean =
            SolGlCompositorHelper.isMinimapLoupeSuppressedByShield(minimapLoupe, shieldEnabled, shieldCorner)

        internal fun computeShortsLoupeDestNdc(
            slotLeftNdc: Float,
            slotRightNdc: Float,
            slotBottomNdc: Float,
            slotTopNdc: Float,
            cropAspect: Float,
            dstAspect: Float,
            alignRight: Boolean
        ): NdcRect? = SolGlCompositorHelper.computeShortsLoupeDestNdc(
            slotLeftNdc, slotRightNdc, slotBottomNdc, slotTopNdc, cropAspect, dstAspect, alignRight
        )

        internal fun shouldAcceptCaptureResize(
            isVerticalPrimary: Boolean,
            reqW: Int,
            reqH: Int,
            isVisible: Boolean,
            currentCapW: Int,
            currentCapH: Int
        ): Boolean = SolGlCompositorHelper.shouldAcceptCaptureResize(isVerticalPrimary, reqW, reqH, isVisible, currentCapW, currentCapH)

        internal fun computeScreenshotDimensions(primaryW: Int, primaryH: Int): Pair<Int, Int> =
            SolGlCompositorHelper.computeScreenshotDimensions(primaryW, primaryH)

        internal fun resolvePrivacyBlurRect(dstW: Int, dstH: Int, zone: String): ScissorRect =
            SolGlCompositorHelper.resolvePrivacyBlurRect(dstW, dstH, zone)

        internal fun resolveSupportedResolutionAndFps(report: HardwareEncoderReport, reqWidth: Int, reqHeight: Int, reqFps: Int): Triple<Int, Int, Int> =
            SolVideoEncoderHelper.resolveSupportedResolutionAndFps(report, reqWidth, reqHeight, reqFps)

        internal fun buildResolutionFallbackLadder(report: HardwareEncoderReport, startLong: Int, startShort: Int, startFps: Int): List<Triple<Int, Int, Int>> =
            SolVideoEncoderHelper.buildResolutionFallbackLadder(report, startLong, startShort, startFps)
    }
}

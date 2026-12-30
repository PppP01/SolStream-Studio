/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.rtmp.rtmp.RtmpClient
import com.solgaming.solstreamstudio.benchmark.SolAppBenchmarker
import com.solgaming.solstreamstudio.diagnostics.SolSessionReportManager
import com.solgaming.solstreamstudio.security.SolSecurityShield
import com.solgaming.solstreamstudio.service.SolLiveActionRouter
import com.solgaming.solstreamstudio.service.SolServiceNotificationHelper
import com.solgaming.solstreamstudio.thermal.SolThermalGovernor
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class SolStreamService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rttProbeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SolIngestRttProbe").apply { isDaemon = true }
    }
    private val checkpointExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SolCheckpointIo").apply { isDaemon = true }
    }

    @Volatile private var rtmpClient: RtmpClient? = null
    private val auxTargets = mutableListOf<SolAuxRtmpTarget>()
    @Volatile private var companionTarget: SolAuxRtmpTarget? = null
    @Volatile private var splitEncodeSimulcastActive = false

    private var activeVideoCodecEnum: VideoCodec = VideoCodec.H265
    private var activeNegotiatedWidth: Int = 1920
    private var activeNegotiatedHeight: Int = 1080
    private var activeNegotiatedFps: Int = 60
    private var activeAudioBitrateKbps: Int = 256

    @Volatile private var videoPipeline: SolVideoPipeline? = null
    @Volatile private var audioEngine: SolDualAudioEngine? = null
    @Volatile private var mediaProjection: MediaProjection? = null
    @Volatile private var benchmarkProjection: MediaProjection? = null
    private var benchmarkProjectionCallback: MediaProjection.Callback? = null
    private val appBenchmarker = SolAppBenchmarker()
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastActiveNetworkHandle: Long = 0L
    @Volatile private var activeTeardownLatch: CountDownLatch? = null

    private var activeSettings: StreamSettings = StreamSettings()
    private var primaryStreamUrl: String = ""
    private var backupStreamUrl: String? = null
    private var primaryIngestHost: String = ""
    private var primaryIngestPort: Int = 443
    private var usingBackupUrl = false

    private val broadcastStarting = AtomicBoolean(false)
    private val killRecoveryCheckedThisProcess = AtomicBoolean(false)
    @Volatile private var broadcastActive = false
    @Volatile private var benchmarkOnlyActive = false
    @Volatile private var rtmpConnected = false
    @Volatile private var awaitingFirstKeyframeOnPrimary = false
    @Volatile private var firstKeyframeGateEnteredElapsedMs: Long = 0L
    @Volatile private var rtmpConnectedSinceElapsedMs: Long = 0L
    @Volatile private var connectAttemptStartElapsedMs: Long = 0L
    private val reconnectScheduled = AtomicBoolean(false)
    @Volatile private var pendingReconnectRunnable: Runnable? = null
    @Volatile private var pendingSecurityBrbRunnable: Runnable? = null
    private val connectionSessionGen = AtomicLong(0L)

    // Real-time outbound send-queue & live RtmpClient bitrate callback tracking
    private val inFlightVideoFrames = AtomicInteger(0)
    private val inFlightVideoBytes = AtomicLong(0L)
    @Volatile private var lastVideoSendLatencyMs: Long = 0L
    @Volatile private var lastCallbackBitrateKbps: Int = -1
    @Volatile private var lastCallbackBitrateElapsedMs: Long = 0L

    // Cached 10s hardware snapshot (eliminates ~90% of Main-Thread Battery/RAM Binder IPCs)
    @Volatile private var cachedLiveTempC: Float = 0f
    @Volatile private var cachedThermalPressurePct: Int = 0
    @Volatile private var cachedTotalRamGb: Int = 8
    @Volatile private var cachedAvailRamGb: Float = 2.0f
    @Volatile private var sessionStartedElapsedMs: Long = 0L
    @Volatile private var lastHardwareHealthPollElapsedMs: Long = 0L
    @Volatile private var lowStorageWarnedThisSession: Boolean = false

    // SolShield™ 30s off-Main-Thread integrity cadence & alert cooldown
    @Volatile private var lastSecurityCheckElapsedMs: Long = 0L
    @Volatile private var lastSecurityAlertTriggeredElapsedMs: Long = 0L
    @Volatile private var userCaAdvisoryLoggedThisSession: Boolean = false

    // Process CPU & RAM Telemetry (tracked strictly separately from Android Thermal Pressure)
    private var prevProcessCpuTimeMs: Long = 0L
    private var prevProcessSampleWallMs: Long = 0L
    @Volatile private var lastAppCpuPercent: Int = 4
    @Volatile private var peakAppCpuPercent: Int = 4
    private var appCpuSamplesSum: Long = 0L
    private var appCpuSamplesCount: Long = 0L

    // Modular SolTempGuard™ 2.0 Thermal Governor states (Stage 1 PID dT/dt + Stage 2/3 SEVERE/CRITICAL + 43.8°C Backstop)
    private val tempVelocityTracker = SolThermalGovernor.TempVelocityTracker()
    private val thermalTransitionTracker = SolThermalGovernor.ThermalTransitionTracker()
    private var deviceThermalThresholds = SolThermalGovernor.DeviceHeadroomThresholds()
    private var stage2ThermalState = SolThermalGovernor.Stage2ThermalState()
    private var solTempGuardState = SolThermalGovernor.TempGuardState()
    private val solTempGuardActive: Boolean
        get() = solTempGuardState.active
    private var userManuallyOverrodeSharp = false
    private var manualCoolModeEnabled = false
    private var lastManualCoolToggleElapsedMs: Long = 0L

    // Preserves manual mic mute state across BRB / STARTING_SOON / SECURITY_ALERT scene transitions
    private var micWasMutedBeforeSceneSwitch = false

    // Dual-Layer Keyboard Privacy Blur & Ghost Touch-Through notification restore state
    @Volatile private var imeKeyboardVisible = false
    @Volatile private var manualKeyboardBlurOverride = false
    @Volatile private var pillTouchThroughActive = false

    @Volatile private var reconnectCount = 0
    @Volatile private var serverFailureReconnectCount = 0
    private var maxConfiguredBitrateBps = 20_000_000
    private var maxConfiguredCompanionBps = 8_000_000
    private var minAdaptiveBitrateBps = 6_000_000
    private var abrTargetBitrateBps = 20_000_000
    private var activeBitrateBps = 20_000_000
    private var activeThermalCeilingBps = 20_000_000
    private var lastAppliedThermalCeilingBps = 20_000_000
    private var calmTicksCount = 0
    private var zeroThroughputStallTicks = 0
    private var lastDroppedTotal = 0L
    private var cumulativeDroppedFramesBeforeReconnect = 0L
    private var lastRttProbeElapsedMs = 0L
    private var lastCheckpointSavedElapsedMs = 0L

    @Volatile private var cachedSps: ByteArray? = null
    @Volatile private var cachedPps: ByteArray? = null
    @Volatile private var cachedVps: ByteArray? = null

    private var windowManager: WindowManager? = null
    private var pillController: SolFloatingPillController? = null
    private var thermalListenerObj: Any? = null

    // Live GPU / Audio DSP / HAL-shift getters for DiagnosticsLogger checkpoints & Session Reports
    internal val currentSessionAvgGlMs: Float
        get() = videoPipeline?.sessionAvgGlFrameMs ?: 0f
    internal val currentSessionPeakGlMs: Float
        get() = videoPipeline?.sessionPeakGlFrameMs ?: 0f
    internal val currentSessionAvgAudioMixMs: Float
        get() = audioEngine?.sessionAvgAudioMixMs ?: 0f
    internal val currentSessionPeakAudioMixMs: Float
        get() = audioEngine?.sessionPeakAudioMixMs ?: 0f
    internal val currentMicHalShiftCount: Int
        get() = audioEngine?.micHalShiftCount ?: 0

    private val healthTickRunnable = object : Runnable {
        override fun run() {
            if (!broadcastActive && !benchmarkOnlyActive) return
            runHealthAndRecoveryTick()
            mainHandler.postDelayed(this, 2000L)
        }
    }

    private class PrimaryRtmpCallback(
        private val sessionGen: Long,
        private val service: SolStreamService
    ) : ConnectChecker {
        @Volatile var clientRef: RtmpClient? = null

        override fun onConnectionStarted(url: String) = service.onPrimaryConnectionStarted(sessionGen, clientRef)
        override fun onConnectionSuccess() = service.onPrimaryConnectionSuccess(sessionGen, clientRef)
        override fun onNewBitrate(bitrate: Long) = service.onPrimaryNewBitrate(sessionGen, clientRef, bitrate)
        override fun onConnectionFailed(reason: String) = service.onPrimaryConnectionFailed(sessionGen, clientRef, reason)
        override fun onDisconnect() = service.onPrimaryDisconnect(sessionGen, clientRef)
        override fun onAuthError() = service.onPrimaryAuthError(sessionGen, clientRef)
        override fun onAuthSuccess() = service.onPrimaryAuthSuccess(sessionGen)
    }

    private val actionHost = object : SolLiveActionRouter.Host {
        override fun buildPillSnapshot(): PillTelemetrySnapshot = this@SolStreamService.buildPillSnapshot()
        override fun getActiveSettings(): StreamSettings = activeSettings
        override fun getVideoPipeline(): SolVideoPipeline? = videoPipeline
        override fun getAudioEngine(): SolDualAudioEngine? = audioEngine
        override fun isBroadcastActive(): Boolean = broadcastActive
        override fun getActiveBitrateBps(): Int = activeBitrateBps
        override fun getMicWasMutedBeforeSceneSwitch(): Boolean = micWasMutedBeforeSceneSwitch
        override fun setMicWasMutedBeforeSceneSwitch(muted: Boolean) { micWasMutedBeforeSceneSwitch = muted }
        override fun setUserManuallyOverrodeSharp(overrode: Boolean) { userManuallyOverrodeSharp = overrode }
        override fun isManualKeyboardBlurOverride(): Boolean = manualKeyboardBlurOverride
        override fun setManualKeyboardBlurOverride(enabled: Boolean) { manualKeyboardBlurOverride = enabled }
        override fun onLiveStateLabelChanged(label: String) { currentLiveStateLabel = label }
        override fun onImeKeyboardVisibilityChanged(visible: Boolean) {
            imeKeyboardVisible = visible
            updateEffectiveKeyboardBlurState()
        }
        override fun updateEffectiveKeyboardBlurState() = this@SolStreamService.updateEffectiveKeyboardBlurState()
        override fun cancelPendingSecurityBrbTransition() = this@SolStreamService.cancelPendingSecurityBrbTransition()
        override fun saveAndPushSettings(updated: StreamSettings) = this@SolStreamService.saveAndPushSettings(updated)
        override fun refreshPillAndDashboard(updateTelemetryToo: Boolean) {
            pillController?.refreshExpandedControls()
            if (updateTelemetryToo) pillController?.updateTelemetry()
            notifyDashboardStateChanged()
        }
        override fun updateNotificationStatus(text: String) {
            SolServiceNotificationHelper.updateStreamNotification(this@SolStreamService, text, pillTouchThroughActive)
        }
        override fun onStepLiveBitrateBpsRequested(requestedBps: Int) = applySteppedLiveBitrateBps(requestedBps)
        override fun onToggleCoolModeRequested() = toggleCoolModeLive()
        override fun onStopConfirmed() = stopLiveBroadcast("Stopped from floating menu")
    }

    private val actionRouter: SolLiveActionRouter by lazy {
        SolLiveActionRouter(this, mainHandler, actionHost)
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticsLogger.installPrivacySafeCrashHandler(applicationContext)
        instance = this
        activeSettings = KeystoreVault.loadSettings(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        SolServiceNotificationHelper.ensureNotificationChannels(this)
        if (!broadcastActive && !benchmarkOnlyActive) {
            SolServiceNotificationHelper.cancelLiveNotification(this)
        }
        registerThermalStatusListenerIfSupported()
        notifyDashboardStateChanged()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        notifyDashboardStateChanged()
        if (killRecoveryCheckedThisProcess.compareAndSet(false, true)) {
            mainHandler.postDelayed({ maybeShowKillRecoveryPrompt() }, 700L)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Zero UI inspection: strictly used for optional TYPE_ACCESSIBILITY_OVERLAY dock.
    }

    override fun onInterrupt() {}

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_STREAM -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = extractParcelableIntentExtra(intent)
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startLiveBroadcast(resultCode, resultData)
                } else {
                    satisfyForegroundContractAndStopIfIdle("Screen capture permission was not granted.")
                }
            }
            ACTION_START_BENCHMARK -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = extractParcelableIntentExtra(intent)
                startCompetitorBenchmark(resultCode, resultData)
            }
            ACTION_STOP_STREAM -> stopLiveBroadcast("Stopped by user")
            ACTION_TOGGLE_MIC_MUTE -> actionRouter.onToggleMicMute()
            ACTION_TOGGLE_BRB -> actionRouter.onCycleScene()
            ACTION_MARK_CLIP -> actionRouter.saveClipMarkerLive("Notification ★ Clip")
            ACTION_RESTORE_PILL_TOUCH -> restorePillTouchFromNotification()
        }
        return START_NOT_STICKY
    }

    private fun extractParcelableIntentExtra(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagnosticsLogger.log(
            "FGS_TIMEOUT",
            "Android OS signaled foreground service time limit (type=$fgsType); stopping stream safely."
        )
        stopLiveBroadcast("Android OS Foreground Service Timeout")
        stopSelf(startId)
    }

    private fun satisfyForegroundContractAndStopIfIdle(logMsg: String) {
        broadcastStarting.set(false)
        CodecCapabilityProbe.isBroadcastStartingOrLive = false
        DiagnosticsLogger.log("START_ABORT", logMsg)
        if (!broadcastActive && !benchmarkOnlyActive) {
            try {
                startForeground(
                    SolServiceNotificationHelper.NOTIF_ID,
                    SolServiceNotificationHelper.buildStreamNotification(this, "SolStream Studio Ready", false)
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
        }
        notifyDashboardStateChanged()
    }

    override fun onDestroy() {
        unregisterThermalStatusListenerIfSupported()
        cancelPendingReconnectTimer()
        cancelPendingSecurityBrbTransition()
        SolServiceNotificationHelper.cancelReconnectNotification(this)
        pillController?.dismissKillRecoveryBanner()
        stopLiveBroadcast("Service destroyed", saveSyncOnDestroy = true)
        mainHandler.removeCallbacksAndMessages(null)
        try { rttProbeExecutor.shutdownNow() } catch (_: Exception) {}
        try { checkpointExecutor.shutdownNow() } catch (_: Exception) {}
        if (instance === this) instance = null
        notifyDashboardStateChanged()
        super.onDestroy()
    }

    private fun notifyDashboardStateChanged() {
        if (onStateChangedListener == null) return
        mainHandler.post {
            try { onStateChangedListener?.invoke() } catch (_: Exception) {}
        }
    }

    private fun archiveUnfinishedCheckpointIfPresent() {
        if (!DiagnosticsLogger.hasUnfinishedLiveCheckpoint(this)) return
        val recoveredBody = DiagnosticsLogger.getRecoveredLiveCheckpointReport(this)
        val recoveredLabel = DiagnosticsLogger.getRecoveredLiveCheckpointSummaryLabel(this)
            ?: "SolStream (OS-Killed Recovery)"
        if (!recoveredBody.isNullOrBlank()) {
            saveReportToLocalArchive(this, "⚠️ $recoveredLabel", recoveredBody)
        }
        DiagnosticsLogger.clearLiveCheckpoint(this)
    }

    // === OVER-GAME OS-KILL & SINGLE-APP CAPTURE RECOVERY PROMPT ===

    private fun maybeShowKillRecoveryPrompt() {
        if (broadcastActive || benchmarkOnlyActive || broadcastStarting.get()) return
        if (!DiagnosticsLogger.hasFreshUnfinishedLiveCheckpoint(this)) return
        val recoveredReport = DiagnosticsLogger.getRecoveredLiveCheckpointReport(this).orEmpty()
        if (recoveredReport.contains("Passive Thermal & Memory Profiler", ignoreCase = true)) return
        val savedSettings = KeystoreVault.loadSettings(this)
        if (KeystoreVault.buildActivePrimaryEndpoint(this, savedSettings).isNullOrBlank()) return

        val hint = DiagnosticsLogger.readShortOsKillBannerHint(this)
        SolServiceNotificationHelper.postReconnectFallbackNotification(this, hint)
        val ctrl = ensurePillController() ?: return
        ctrl.showKillRecoveryBanner(
            killReasonHint = hint,
            onReconnectYes = { SolServiceNotificationHelper.launchCaptureResumeOverGame(this, hint) },
            onDismiss = {
                SolServiceNotificationHelper.cancelReconnectNotification(this)
                if (!broadcastActive && !benchmarkOnlyActive) detachFloatingOverlayPill()
            }
        )
    }

    private fun showProjectionStoppedReconnectPrompt(reasonHint: String, attachOverlayBanner: Boolean) {
        if (broadcastActive || benchmarkOnlyActive || broadcastStarting.get()) return
        val savedSettings = KeystoreVault.loadSettings(this)
        if (KeystoreVault.buildActivePrimaryEndpoint(this, savedSettings).isNullOrBlank()) return
        SolServiceNotificationHelper.postReconnectFallbackNotification(
            context = this,
            killHint = reasonHint,
            customTitle = "Screen capture stopped ($reasonHint)"
        )
        if (!attachOverlayBanner) return
        val ctrl = ensurePillController() ?: return
        ctrl.showKillRecoveryBanner(
            killReasonHint = reasonHint,
            onReconnectYes = { SolServiceNotificationHelper.launchCaptureResumeOverGame(this, reasonHint) },
            onDismiss = {
                SolServiceNotificationHelper.cancelReconnectNotification(this)
                if (!broadcastActive && !benchmarkOnlyActive) detachFloatingOverlayPill()
            }
        )
    }

    private fun refreshCachedHardwareSnapshot(): LiveHardwareHealth {
        val h = CodecCapabilityProbe.readLiveHardwareHealth(this)
        cachedLiveTempC = h.batteryTempC
        cachedThermalPressurePct = h.thermalPressurePercent
        cachedTotalRamGb = h.totalRamGb.coerceAtLeast(2)
        cachedAvailRamGb = h.availRamGb
        return h
    }

    private fun registerThermalStatusListenerIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                if (!broadcastActive && !benchmarkOnlyActive) return@OnThermalStatusChangedListener
                if (status > DiagnosticsLogger.worstThermalState) {
                    DiagnosticsLogger.worstThermalState = status
                }
                if (thermalTransitionTracker.shouldLogTransition(status)) {
                    DiagnosticsLogger.log(
                        "THERMAL_EVENT",
                        "Android thermal status changed to ${DiagnosticsLogger.thermalStatusName(status)}."
                    )
                }
            }
            pm.addThermalStatusListener(mainExecutor, listener)
            thermalListenerObj = listener
        } catch (_: Exception) {
        }
    }

    private fun unregisterThermalStatusListenerIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val l = thermalListenerObj as? PowerManager.OnThermalStatusChangedListener ?: return
            pm.removeThermalStatusListener(l)
            thermalListenerObj = null
        } catch (_: Exception) {
        }
    }

    // === SOLBENCH™ COMPETITOR / PASSIVE BENCHMARK (OPTIONAL 64x64 ZERO-GL FPS + 1% LOW + WATTS) ===

    private fun startCompetitorBenchmark(resultCode: Int, resultData: Intent?) {
        if (broadcastActive || benchmarkOnlyActive || broadcastStarting.get()) return
        SolServiceNotificationHelper.cancelReconnectNotification(this)
        pillController?.dismissKillRecoveryBanner()

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            satisfyForegroundContractAndStopIfIdle("Benchmark aborted: Microphone permission missing.")
            Toast.makeText(
                this,
                "Grant Microphone permission in Card 1 first to start Benchmark mode.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val grantData = if (resultCode == Activity.RESULT_OK) resultData else null
        val hasProjectionGrant = (grantData != null)
        activeSettings = KeystoreVault.loadSettings(this)
        val notif = SolServiceNotificationHelper.buildStreamNotification(
            this,
            if (hasProjectionGrant) "SolBench™ FPS, Watts & Thermal Profiler Active"
            else "Competitor App Thermal, Watts & RAM Benchmark Active",
            false
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgMask = if (hasProjectionGrant) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !hasProjectionGrant) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fgMask = fgMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                }
                if (fgMask != 0) startForeground(SolServiceNotificationHelper.NOTIF_ID, notif, fgMask)
                else startForeground(SolServiceNotificationHelper.NOTIF_ID, notif)
            } else {
                startForeground(SolServiceNotificationHelper.NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            DiagnosticsLogger.log("BENCH_ERR", "Benchmark foreground service blocked (${e.javaClass.simpleName}).")
            Toast.makeText(this, "Could not start Benchmark service (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }

        appBenchmarker.resetSession()
        var zeroGlFpsActive = false
        if (grantData != null) {
            val proj = try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mpm.getMediaProjection(resultCode, grantData)
            } catch (_: Exception) {
                null
            }
            if (proj != null) {
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        appBenchmarker.stopZeroGlFrameProfiler()
                    }
                }
                try {
                    // Android 14-18 requires MediaProjection.Callback registered BEFORE createVirtualDisplay()
                    proj.registerCallback(cb, mainHandler)
                    benchmarkProjection = proj
                    benchmarkProjectionCallback = cb
                    zeroGlFpsActive = appBenchmarker.startZeroGlFrameProfiler(proj)
                    if (!zeroGlFpsActive) {
                        releaseBenchmarkProjectionSafely()
                    }
                } catch (_: Throwable) {
                    releaseBenchmarkProjectionSafely()
                }
            }
        }

        benchmarkOnlyActive = true
        needsProjectionReapproval = false
        pillTouchThroughActive = false
        lowStorageWarnedThisSession = false
        currentLiveStateLabel = if (zeroGlFpsActive) {
            "BENCHMARK ACTIVE (64x64 FPS • Watts • Thermal)"
        } else {
            "BENCHMARK ACTIVE (Profiling Thermal, Watts & RAM)"
        }
        userManuallyOverrodeSharp = false
        manualCoolModeEnabled = false
        lastManualCoolToggleElapsedMs = 0L
        stage2ThermalState = SolThermalGovernor.Stage2ThermalState()
        solTempGuardState = SolThermalGovernor.TempGuardState()
        tempVelocityTracker.reset()
        thermalTransitionTracker.reset(DiagnosticsLogger.readThermalStatus(this))
        deviceThermalThresholds = SolThermalGovernor.readDeviceThermalThresholds(this)

        val nowStartMs = SystemClock.elapsedRealtime()
        sessionStartedElapsedMs = nowStartMs
        lastHardwareHealthPollElapsedMs = nowStartMs
        lastCheckpointSavedElapsedMs = nowStartMs
        prevProcessCpuTimeMs = Process.getElapsedCpuTime()
        prevProcessSampleWallMs = nowStartMs
        lastAppCpuPercent = 4
        peakAppCpuPercent = 4
        appCpuSamplesSum = 0L
        appCpuSamplesCount = 0L

        val benchDesc = if (zeroGlFpsActive) {
            "SolBench™ 64x64 Zero-GL True FPS, 1% Low, Watts & Thermal Profiler"
        } else {
            "Passive Thermal, Watts & Memory Profiler (Zero Encoding)"
        }
        DiagnosticsLogger.startNewSession(
            context = this,
            modeTitle = "Competitor App Benchmark",
            pipelineDesc = benchDesc,
            saveInitialCheckpoint = false
        )
        // Strict FIFO on checkpointExecutor: archive any prior killed session BEFORE writing the new checkpoint
        val appCtx = applicationContext
        try {
            checkpointExecutor.execute {
                archiveUnfinishedCheckpointIfPresent()
                if (benchmarkOnlyActive) {
                    DiagnosticsLogger.saveLiveCheckpoint(appCtx, skipHealthResample = true)
                }
            }
        } catch (_: RejectedExecutionException) {
            archiveUnfinishedCheckpointIfPresent()
            DiagnosticsLogger.saveLiveCheckpoint(appCtx, skipHealthResample = true)
        }

        val h = refreshCachedHardwareSnapshot()
        tempVelocityTracker.recordSample(nowStartMs, h.batteryTempC)
        if (h.powerWatts > 0.1f) {
            DiagnosticsLogger.recordPowerWattsSample(h.powerWatts)
            appBenchmarker.recordPowerWatts(h.powerWatts)
        }
        attachFloatingOverlayPill()
        mainHandler.removeCallbacks(healthTickRunnable)
        mainHandler.post(healthTickRunnable)
        notifyDashboardStateChanged()
        Toast.makeText(
            this,
            "Benchmark active! Open your other stream app & play, then tap Stop.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun releaseBenchmarkProjectionSafely() {
        appBenchmarker.stopZeroGlFrameProfiler()
        val proj = benchmarkProjection
        val cb = benchmarkProjectionCallback
        benchmarkProjection = null
        benchmarkProjectionCallback = null
        if (proj != null) {
            if (cb != null) {
                try { proj.unregisterCallback(cb) } catch (_: Exception) {}
            }
            try { proj.stop() } catch (_: Exception) {}
        }
    }

    private fun parseIngestHostAndPort(url: String) {
        try {
            val uri = Uri.parse(url)
            primaryIngestHost = uri.host ?: ""
            val p = uri.port
            primaryIngestPort = if (p > 0) p else if (url.startsWith("rtmps://", ignoreCase = true)) 443 else 1935
        } catch (_: Exception) {
            primaryIngestHost = ""
            primaryIngestPort = 443
        }
    }

    private fun isCurrentNetworkWifiOrEthernet(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun buildConfiguredPrimaryRtmpClient(sessionGen: Long, targetUrl: String): RtmpClient {
        val cb = PrimaryRtmpCallback(sessionGen, this)
        val newClient = RtmpClient(cb)
        newClient.setLogs(false)
        newClient.setCheckServerAlive(false)
        newClient.setOnlyVideo(false)
        val chunkSize = resolveAdaptiveRtmpChunkSize(isCurrentNetworkWifiOrEthernet(), targetUrl)
        SolRtmpTelemetryBridge.configureClientSecurityPingsAndChunkSize(newClient, chunkSize)
        try { newClient.resizeCache(120) } catch (_: Throwable) {}
        SolRtmpTelemetryBridge.clearCacheSafely(newClient)
        newClient.setVideoCodec(activeVideoCodecEnum)
        newClient.setVideoResolution(activeNegotiatedWidth, activeNegotiatedHeight)
        newClient.setFps(activeNegotiatedFps)
        newClient.setAudioInfo(SolDualAudioEngine.SAMPLE_RATE, true)
        cachedSps?.let { sps ->
            try {
                newClient.setVideoInfo(
                    ByteBuffer.wrap(sps),
                    cachedPps?.let { ByteBuffer.wrap(it) },
                    cachedVps?.let { ByteBuffer.wrap(it) }
                )
            } catch (_: Exception) {
            }
        }
        cb.clientRef = newClient
        return newClient
    }

    private fun startLiveBroadcast(resultCode: Int, resultData: Intent) {
        if (broadcastActive || !broadcastStarting.compareAndSet(false, true)) return
        cancelPendingReconnectTimer()
        cancelPendingSecurityBrbTransition()
        SolServiceNotificationHelper.cancelReconnectNotification(this)
        pillController?.dismissKillRecoveryBanner()

        if (benchmarkOnlyActive) {
            stopLiveBroadcast("Switching to Live Broadcast")
            if (!broadcastStarting.compareAndSet(false, true)) return
        }

        CodecCapabilityProbe.isBroadcastStartingOrLive = true
        val mySessionGen = connectionSessionGen.incrementAndGet()

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notif = SolServiceNotificationHelper.buildStreamNotification(
            this,
            "Starting SolApex™ HyperStream broadcast...",
            false
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgMask = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPerm) {
                    fgMask = fgMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(SolServiceNotificationHelper.NOTIF_ID, notif, fgMask)
            } else {
                startForeground(SolServiceNotificationHelper.NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            broadcastStarting.set(false)
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            DiagnosticsLogger.log("FGS_ERR", "Foreground service promotion failed (${e.javaClass.simpleName}).")
            Toast.makeText(this, "Screen capture token expired. Please tap Go Live again.", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }

        val projection = try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mpm.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            DiagnosticsLogger.log("PROJ_ERR", "getMediaProjection threw ${e.javaClass.simpleName}.")
            null
        }
        if (projection == null) {
            broadcastStarting.set(false)
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            DiagnosticsLogger.log("PROJ_ERR", "MediaProjection returned null.")
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            Toast.makeText(this, "Screen capture token expired. Please tap Go Live again.", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }
        mediaProjection = projection

        val pendingLatch = activeTeardownLatch
        Thread({
            runBroadcastStartupOnWorker(mySessionGen, projection, pendingLatch)
        }, "SolBroadcastStartWorker").apply {
            isDaemon = true
            start()
        }
    }

    private fun isStartupAborted(sessionGen: Long): Boolean {
        return !broadcastStarting.get() || sessionGen != connectionSessionGen.get()
    }

    private fun resetTransientSessionTrackers() {
        cachedSps = null
        cachedPps = null
        cachedVps = null
        inFlightVideoFrames.set(0)
        inFlightVideoBytes.set(0L)
        tempVelocityTracker.reset()
        thermalTransitionTracker.reset(PowerManager.THERMAL_STATUS_NONE)
        stage2ThermalState = SolThermalGovernor.Stage2ThermalState()
        solTempGuardState = SolThermalGovernor.TempGuardState()
        lastManualCoolToggleElapsedMs = 0L
        pillTouchThroughActive = false
        lowStorageWarnedThisSession = false
        userCaAdvisoryLoggedThisSession = false
        lastSecurityCheckElapsedMs = 0L
        lastSecurityAlertTriggeredElapsedMs = 0L
    }

    private fun abortStartupOnWorker(
        sessionGen: Long,
        projection: MediaProjection,
        vPipeline: SolVideoPipeline?,
        aEngine: SolDualAudioEngine?,
        auxToStop: List<SolAuxRtmpTarget> = emptyList(),
        compToStop: SolAuxRtmpTarget? = null,
        userToastMsg: String? = null,
        logTag: String? = null,
        logMsg: String? = null
    ) {
        if (!logTag.isNullOrBlank() && !logMsg.isNullOrBlank()) {
            DiagnosticsLogger.log(logTag, logMsg)
        }
        try {
            if (sessionGen == connectionSessionGen.get()) {
                rtmpClient = null
                unregisterFastNetworkHandoverWatcher()
                resetTransientSessionTrackers()
            }
            aEngine?.rtmpHandshakeReady = true
            for (aux in auxToStop) {
                try { aux.stop() } catch (_: Exception) {}
            }
            try { compToStop?.stop() } catch (_: Exception) {}
            try { aEngine?.stopStreamingAudio() } catch (_: Exception) {}
            try { vPipeline?.stopPipeline() } catch (_: Exception) {}
            try { projection.stop() } catch (_: Exception) {}
            if (mediaProjection === projection) {
                mediaProjection = null
            }
            val wl = wifiLock
            if (sessionGen == connectionSessionGen.get() && wl != null) {
                wifiLock = null
                SolServiceNotificationHelper.releaseWifiLockSafely(wl)
            }
        } finally {
            if (sessionGen == connectionSessionGen.get()) {
                broadcastStarting.set(false)
            }
        }

        mainHandler.post {
            if (sessionGen == connectionSessionGen.get() && !broadcastActive && !benchmarkOnlyActive) {
                CodecCapabilityProbe.isBroadcastStartingOrLive = false
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
                if (!userToastMsg.isNullOrBlank()) {
                    Toast.makeText(this@SolStreamService, userToastMsg, Toast.LENGTH_LONG).show()
                }
                notifyDashboardStateChanged()
            }
        }
    }

    private fun runBroadcastStartupOnWorker(
        mySessionGen: Long,
        projection: MediaProjection,
        pendingLatch: CountDownLatch?
    ) {
        var vPipeline: SolVideoPipeline? = null
        var aEngine: SolDualAudioEngine? = null
        val sessionAuxList = mutableListOf<SolAuxRtmpTarget>()
        var sessionCompTarget: SolAuxRtmpTarget? = null

        try {
            if (pendingLatch != null && pendingLatch.count > 0L) {
                val teardownCompleted = try {
                    pendingLatch.await(5000L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (!teardownCompleted) {
                    abortStartupOnWorker(
                        sessionGen = mySessionGen,
                        projection = projection,
                        vPipeline = null,
                        aEngine = null,
                        userToastMsg = "Previous stream is still finishing cleanup. Tap Go Live again in a moment.",
                        logTag = "START_ABORT",
                        logMsg = "Aborted new broadcast start: previous session teardown did not complete within 5s."
                    )
                    return
                }
            }
            if (isStartupAborted(mySessionGen)) {
                abortStartupOnWorker(mySessionGen, projection, null, null)
                return
            }

            val (enforcedSettings, wasPlatformClamped) = KeystoreVault.enforcePlatformLimits(KeystoreVault.loadSettings(this))
            activeSettings = enforcedSettings
            if (wasPlatformClamped) {
                KeystoreVault.saveSettings(this, enforcedSettings)
            }

            val builtPrimaryUrl = KeystoreVault.buildActivePrimaryEndpoint(this, activeSettings)
            if (builtPrimaryUrl.isNullOrBlank()) {
                abortStartupOnWorker(
                    sessionGen = mySessionGen,
                    projection = projection,
                    vPipeline = null,
                    aEngine = null,
                    userToastMsg = "Save your YouTube/RTMPS Stream Key in the Vault first.",
                    logTag = "START_ABORT",
                    logMsg = "Aborted broadcast start: Primary Stream Key is empty."
                )
                return
            }

            val scan = CodecCapabilityProbe.awaitCachedSummary(this, maxWaitMs = 5000L)
            if (isStartupAborted(mySessionGen)) {
                abortStartupOnWorker(mySessionGen, projection, null, null)
                return
            }

            needsProjectionReapproval = false
            awaitingFirstKeyframeOnPrimary = false
            firstKeyframeGateEnteredElapsedMs = 0L
            userManuallyOverrodeSharp = false
            manualCoolModeEnabled = false
            resetTransientSessionTrackers()
            thermalTransitionTracker.reset(DiagnosticsLogger.readThermalStatus(this))
            deviceThermalThresholds = SolThermalGovernor.readDeviceThermalThresholds(this)
            micWasMutedBeforeSceneSwitch = false
            imeKeyboardVisible = false
            manualKeyboardBlurOverride = false
            lastRttProbeElapsedMs = 0L
            val startupElapsedMs = SystemClock.elapsedRealtime()
            sessionStartedElapsedMs = startupElapsedMs
            lastHardwareHealthPollElapsedMs = startupElapsedMs
            lastCheckpointSavedElapsedMs = startupElapsedMs
            rtmpConnectedSinceElapsedMs = 0L
            connectAttemptStartElapsedMs = startupElapsedMs
            lastVideoSendLatencyMs = 0L
            lastCallbackBitrateKbps = -1
            lastCallbackBitrateElapsedMs = 0L
            prevProcessCpuTimeMs = Process.getElapsedCpuTime()
            prevProcessSampleWallMs = startupElapsedMs
            lastAppCpuPercent = 4
            peakAppCpuPercent = 4
            appCpuSamplesSum = 0L
            appCpuSamplesCount = 0L
            cumulativeDroppedFramesBeforeReconnect = 0L
            SolRtmpTelemetryBridge.resetSessionByteCounter()

            primaryStreamUrl = builtPrimaryUrl
            backupStreamUrl = KeystoreVault.deriveYoutubeBackupUrl(primaryStreamUrl)
            parseIngestHostAndPort(primaryStreamUrl)
            usingBackupUrl = false
            reconnectCount = 0
            serverFailureReconnectCount = 0
            reconnectScheduled.set(false)
            pendingReconnectRunnable = null

            if (activeSettings.wifiLowLatencyLock) {
                wifiLock = SolServiceNotificationHelper.acquireWifiLowLatencyLock(this, wifiLock)
            }

            val originNs = System.nanoTime()
            val originUs = originNs / 1000L

            var splitSimActive = false
            val useShortsSlot = activeSettings.isVertical &&
                activeSettings.useShortsKeySlot &&
                KeystoreVault.getShortsStreamKey(this).isNotBlank()
            val targetNames = mutableListOf(
                if (useShortsSlot) "YouTube 9:16 Shorts" else "Primary (${if (activeSettings.isVertical) "9:16" else "16:9"})"
            )

            val simTargets = KeystoreVault.buildSimulcastTargets(this, activeSettings)
            for ((simName, simUrl) in simTargets) {
                sessionAuxList.add(
                    createAuxTarget(
                        name = simName,
                        fullUrl = simUrl,
                        codecKey = "H264",
                        sessionGen = mySessionGen,
                        width = activeSettings.width,
                        height = activeSettings.height,
                        fps = activeSettings.fps,
                        usesSharedPrimaryHeaders = true
                    )
                )
                targetNames.add(simName)
            }

            val compEndpoint = if (activeSettings.dualFormatCompanionEnabled && !activeSettings.isVertical) {
                KeystoreVault.buildCompanionVerticalEndpoint(this)
            } else {
                null
            }
            val selectedCompReport = if (!compEndpoint.isNullOrBlank()) {
                scan.selectCompanionEncoder(primaryCodec = activeSettings.codec, requireH264Only = false)
            } else {
                null
            }

            if (!compEndpoint.isNullOrBlank() && selectedCompReport != null) {
                val (compAlignedW, compAlignedH) = selectedCompReport.alignDimensions(1080, 1920)
                val compFps = if (selectedCompReport.supports1080p60 && activeSettings.fps >= 60) 60 else 30
                sessionCompTarget = createAuxTarget(
                    name = "YT 9:16 Companion",
                    fullUrl = compEndpoint,
                    codecKey = selectedCompReport.codecKey,
                    sessionGen = mySessionGen,
                    width = compAlignedW,
                    height = compAlignedH,
                    fps = compFps,
                    usesSharedPrimaryHeaders = false
                )
                targetNames.add("YT 9:16 Companion")
            } else if (activeSettings.simulcastSplitEncode &&
                sessionAuxList.isNotEmpty() &&
                !activeSettings.isVertical &&
                scan.selectCompanionEncoder(primaryCodec = activeSettings.codec, requireH264Only = true) != null
            ) {
                splitSimActive = true
            }

            archiveUnfinishedCheckpointIfPresent()

            val initDimLabel = formatInitializingDimensions(
                width = activeSettings.width,
                height = activeSettings.height,
                isVertical = activeSettings.isVertical
            )
            DiagnosticsLogger.activeSimulcastDesc = targetNames.joinToString(" + ")
            DiagnosticsLogger.startNewSession(
                context = this,
                modeTitle = "Live Broadcast",
                pipelineDesc = "Initializing ${activeSettings.codec} $initDimLabel@${activeSettings.fps}fps...",
                saveInitialCheckpoint = false
            )
            DiagnosticsLogger.activeOverlaysDesc = buildActiveOverlaysSummary(activeSettings)

            val localAuxSnapshot = sessionAuxList.toList()
            val localCompTarget = sessionCompTarget
            splitEncodeSimulcastActive = splitSimActive

            val createdVideo = SolVideoPipeline(this).apply {
                onFatalPipelineError = { errMsg ->
                    mainHandler.post {
                        if (shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                            Toast.makeText(this@SolStreamService, errMsg, Toast.LENGTH_LONG).show()
                            stopLiveBroadcast("Video hardware error")
                        }
                    }
                }
                onCompanionPipelineStopped = { reason ->
                    mainHandler.post {
                        if (shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                            val comp = companionTarget
                            companionTarget = null
                            comp?.stop()
                            splitEncodeSimulcastActive = false
                            DiagnosticsLogger.log("DUAL_STOP", "Secondary companion encoder stopped ($reason); Primary stream continues.")
                            pillController?.refreshExpandedControls()
                        }
                    }
                }
            }
            vPipeline = createdVideo

            val createdAudio = SolDualAudioEngine(this).apply {
                rtmpHandshakeReady = false
                onFatalAudioError = { errMsg ->
                    mainHandler.post {
                        if (shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                            Toast.makeText(
                                this@SolStreamService,
                                "Audio engine stopped unexpectedly ($errMsg). Ending stream so viewers don't get silent video.",
                                Toast.LENGTH_LONG
                            ).show()
                            stopLiveBroadcast("Fatal audio error: $errMsg")
                        }
                    }
                }
            }
            aEngine = createdAudio

            val needSecondEncoder = (localCompTarget != null) || splitSimActive
            val videoInfo = createdVideo.startPipeline(
                settings = activeSettings,
                mediaProjection = projection,
                originTimeNs = originNs,
                onProjectionStoppedBySystem = {
                    mainHandler.post {
                        if (shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                            val isScreenOn = try {
                                (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
                            } catch (_: Exception) {
                                true
                            }
                            val targetWasHidden = !createdVideo.isCapturedContentVisible
                            val (stopReason, bannerHint, toastMsg) = when {
                                !isScreenOn -> Triple(
                                    "Screen locked (Android stopped capture)",
                                    "Screen Locked",
                                    "Screen locked — tap the Reconnect notification after unlocking to resume."
                                )
                                targetWasHidden -> Triple(
                                    "Single-app game closed/restarted",
                                    "Game Closed",
                                    "Captured game closed in Single-App mode! Tap Reconnect over your game (or use Entire Screen next time)."
                                )
                                else -> Triple(
                                    "Screen capture stopped by system",
                                    "Capture Stopped",
                                    "Screen capture ended by Android. Tap Reconnect to resume."
                                )
                            }
                            needsProjectionReapproval = true
                            Toast.makeText(this@SolStreamService, toastMsg, Toast.LENGTH_LONG).show()
                            stopLiveBroadcast(stopReason)
                            showProjectionStoppedReconnectPrompt(bannerHint, attachOverlayBanner = isScreenOn)
                        }
                    }
                },
                onVideoConfig = { sps, pps, vps ->
                    if (mySessionGen != connectionSessionGen.get()) return@startPipeline
                    val spsArr = copyToByteArray(sps)
                    val ppsArr = pps?.let { copyToByteArray(it) }
                    val vpsArr = vps?.let { copyToByteArray(it) }
                    cachedSps = spsArr
                    cachedPps = ppsArr
                    cachedVps = vpsArr
                    try {
                        this@SolStreamService.rtmpClient?.setVideoInfo(
                            ByteBuffer.wrap(spsArr),
                            ppsArr?.let { ByteBuffer.wrap(it) },
                            vpsArr?.let { ByteBuffer.wrap(it) }
                        )
                    } catch (_: Exception) {
                    }
                    if (!splitEncodeSimulcastActive) {
                        for (aux in localAuxSnapshot) aux.sendVideoHeader(spsArr, ppsArr, vpsArr)
                    }
                },
                onEncodedVideo = { bb, info ->
                    if (!shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                        return@startPipeline
                    }
                    val activeClient = this@SolStreamService.rtmpClient
                    if (rtmpConnected && activeClient != null) {
                        val gateOpen = if (!awaitingFirstKeyframeOnPrimary) {
                            true
                        } else {
                            val isKey = isKeyFrameByFlagOrNal(bb, info, activeVideoCodecEnum)
                            val elapsedWaitMs = SystemClock.elapsedRealtime() - firstKeyframeGateEnteredElapsedMs
                            if (shouldReleaseFirstKeyframeGate(isKey, elapsedWaitMs)) {
                                awaitingFirstKeyframeOnPrimary = false
                                true
                            } else {
                                false
                            }
                        }
                        if (gateOpen) {
                            inFlightVideoFrames.incrementAndGet()
                            inFlightVideoBytes.addAndGet(info.size.toLong())
                            val t0Ns = System.nanoTime()
                            try {
                                activeClient.sendVideo(bb, info)
                            } catch (_: Exception) {
                            } finally {
                                val elapsedMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(0L)
                                lastVideoSendLatencyMs = elapsedMs
                                DiagnosticsLogger.lastSendLatencyMs = elapsedMs
                                inFlightVideoFrames.decrementAndGet()
                                inFlightVideoBytes.addAndGet(-info.size.toLong())
                            }
                        }
                    }
                    if (localAuxSnapshot.isNotEmpty() && !splitEncodeSimulcastActive) {
                        for (aux in localAuxSnapshot) aux.sendVideoBuffer(bb, info)
                    }
                },
                enableDualCompanion = needSecondEncoder,
                onCompanionConfig = { sps, pps, vps ->
                    if (mySessionGen != connectionSessionGen.get()) return@startPipeline
                    val spsArr = copyToByteArray(sps)
                    val ppsArr = pps?.let { copyToByteArray(it) }
                    val vpsArr = vps?.let { copyToByteArray(it) }
                    if (splitEncodeSimulcastActive) {
                        for (aux in localAuxSnapshot) aux.sendVideoHeader(spsArr, ppsArr, vpsArr)
                    } else {
                        localCompTarget?.sendVideoHeader(spsArr, ppsArr, vpsArr)
                    }
                },
                onCompanionVideo = { bb, info ->
                    if (!shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                        return@startPipeline
                    }
                    if (splitEncodeSimulcastActive) {
                        for (aux in localAuxSnapshot) aux.sendVideoBuffer(bb, info)
                    } else if (localCompTarget != null && localCompTarget.connected) {
                        localCompTarget.sendVideoBuffer(bb, info)
                    }
                },
                companionIsLandscapeH264 = splitSimActive
            )

            if (videoInfo == null) {
                DiagnosticsLogger.activePipelineDesc = "Start Aborted (Video Encoder Rejected)"
                abortStartupOnWorker(
                    sessionGen = mySessionGen,
                    projection = projection,
                    vPipeline = createdVideo,
                    aEngine = null,
                    auxToStop = localAuxSnapshot,
                    compToStop = localCompTarget,
                    userToastMsg = "Hardware video encoder rejected settings. Try 1080p60 or H.264."
                )
                return
            }
            if (isStartupAborted(mySessionGen)) {
                abortStartupOnWorker(mySessionGen, projection, createdVideo, null, localAuxSnapshot, localCompTarget)
                return
            }

            if (!videoInfo.companionActive) {
                localCompTarget?.stop()
                sessionCompTarget = null
                splitEncodeSimulcastActive = false
            }

            activeVideoCodecEnum = when (videoInfo.codecKey) {
                "HEVC" -> VideoCodec.H265
                "AV1" -> VideoCodec.AV1
                else -> VideoCodec.H264
            }
            activeNegotiatedWidth = videoInfo.outWidth
            activeNegotiatedHeight = videoInfo.outHeight
            activeNegotiatedFps = videoInfo.fps

            val (splitAlignedW, splitAlignedH) = (scan.h264Hardware?.alignDimensions(1920, 1080)) ?: (1920 to 1080)
            val splitNegotiatedFps = if (scan.h264Hardware?.supports1080p60 != false && videoInfo.fps >= 60) 60 else 30
            for (aux in localAuxSnapshot) {
                if (splitEncodeSimulcastActive) {
                    aux.updateNegotiatedFormat(splitAlignedW, splitAlignedH, splitNegotiatedFps, "H264", sharedPrimaryHeaders = false)
                } else {
                    aux.updateNegotiatedFormat(activeNegotiatedWidth, activeNegotiatedHeight, activeNegotiatedFps, videoInfo.codecKey, sharedPrimaryHeaders = true)
                }
            }
            if (sessionCompTarget != null) {
                val activeCompReport = scan.selectCompanionEncoder(primaryCodec = videoInfo.codecKey, requireH264Only = false)
                    ?: selectedCompReport
                val (cW, cH) = activeCompReport?.alignDimensions(1080, 1920) ?: (1080 to 1920)
                val cFps = if (activeCompReport?.supports1080p60 != false && videoInfo.fps >= 60) 60 else 30
                sessionCompTarget.updateNegotiatedFormat(cW, cH, cFps, activeCompReport?.codecKey, sharedPrimaryHeaders = false)
            }

            val initialClient = buildConfiguredPrimaryRtmpClient(mySessionGen, primaryStreamUrl)
            rtmpClient = initialClient

            val shortSidePx = min(videoInfo.outWidth, videoInfo.outHeight)
            val effectiveAudioKbps = resolveWeak4gAudioBitrateKbps(
                requestedAudioKbps = activeSettings.audioBitrateKbps,
                videoShortSidePx = shortSidePx,
                videoBitrateKbps = activeSettings.targetBitrateKbps
            )
            activeAudioBitrateKbps = effectiveAudioKbps
            if (effectiveAudioKbps < activeSettings.audioBitrateKbps) {
                DiagnosticsLogger.log(
                    "AUDIO_BUDGET",
                    "Scaled weak-4G ${shortSidePx}p AAC bitrate to ${effectiveAudioKbps} kbps so video stays sharp under ${activeSettings.targetBitrateKbps} kbps."
                )
            }
            val audioStartSettings = if (effectiveAudioKbps != activeSettings.audioBitrateKbps) {
                activeSettings.copy(audioBitrateKbps = effectiveAudioKbps)
            } else {
                activeSettings
            }

            val finalCompTarget = sessionCompTarget
            val audioOk = createdAudio.startStreamingAudio(
                settings = audioStartSettings,
                mediaProjection = projection,
                originTimeUs = originUs,
                onStatusChanged = {
                    mainHandler.postDelayed({
                        if (broadcastActive && mySessionGen == connectionSessionGen.get()) {
                            DiagnosticsLogger.captureLiveAudioPolicySnapshot(this@SolStreamService)
                        }
                    }, 350L)
                    mainHandler.post { pillController?.refreshExpandedControls() }
                },
                onEncodedAac = { aacBuf, aacInfo ->
                    if (!shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                        return@startStreamingAudio
                    }
                    createdVideo.liveVoiceSpeaking = !createdAudio.micDsp.streamMicMuted && createdAudio.micDsp.vadSpeechActive
                    val activeClient = this@SolStreamService.rtmpClient
                    if (rtmpConnected && !awaitingFirstKeyframeOnPrimary && activeClient != null) {
                        try { activeClient.sendAudio(aacBuf, aacInfo) } catch (_: Exception) {}
                    }
                    val vPts = createdVideo.lastSentVideoPtsUs
                    if (vPts > 0L) {
                        DiagnosticsLogger.avDriftMs = (aacInfo.presentationTimeUs - vPts) / 1000L
                    }
                    if (localAuxSnapshot.isNotEmpty() || finalCompTarget != null) {
                        for (aux in localAuxSnapshot) aux.sendAudioBuffer(aacBuf, aacInfo)
                        finalCompTarget?.sendAudioBuffer(aacBuf, aacInfo)
                    }
                }
            )

            if (!audioOk) {
                DiagnosticsLogger.activePipelineDesc = "Start Aborted (Microphone Init Failed)"
                abortStartupOnWorker(
                    sessionGen = mySessionGen,
                    projection = projection,
                    vPipeline = createdVideo,
                    aEngine = createdAudio,
                    auxToStop = localAuxSnapshot,
                    compToStop = finalCompTarget,
                    userToastMsg = "Microphone initialization failed. Check Mic permission."
                )
                return
            }
            if (isStartupAborted(mySessionGen)) {
                abortStartupOnWorker(mySessionGen, projection, createdVideo, createdAudio, localAuxSnapshot, finalCompTarget)
                return
            }

            val hdrTag = if (videoInfo.isHdr10) " • 10-Bit HDR10" else ""
            val dualTag = when {
                videoInfo.companionActive && splitEncodeSimulcastActive -> " + Split-Encode 1080p H.264"
                videoInfo.companionActive -> " + 9:16 Companion"
                else -> ""
            }
            val pipeSummary = "${videoInfo.codecKey} (${videoInfo.encoderName}) ${videoInfo.outWidth}x${videoInfo.outHeight}@${videoInfo.fps}fps ${if (videoInfo.isVbr) "VBR" else "CBR"}$hdrTag$dualTag • ${videoInfo.glEngineLabel}"

            DiagnosticsLogger.activeAudioDspDesc =
                "${createdAudio.micDsp.voiceGenderProfile}/${createdAudio.micDsp.voicePreset} • ${createdAudio.micDsp.activeDenoiserSummary} • ${effectiveAudioKbps}k AAC"
            DiagnosticsLogger.activeOverlaysDesc = buildActiveOverlaysSummary(activeSettings)
            DiagnosticsLogger.updateActivePipelineAndCheckpoint(this, pipeSummary)
            val initHealth = refreshCachedHardwareSnapshot()
            val readyElapsedMs = SystemClock.elapsedRealtime()
            sessionStartedElapsedMs = readyElapsedMs
            lastHardwareHealthPollElapsedMs = readyElapsedMs
            tempVelocityTracker.recordSample(readyElapsedMs, initHealth.batteryTempC)
            if (initHealth.powerWatts > 0.1f) {
                DiagnosticsLogger.recordPowerWattsSample(initHealth.powerWatts)
            }
            maybeLogLowStorageWarning(initHealth)
            createdVideo.liveHudTempC = initHealth.batteryTempC

            mainHandler.post {
                if (isStartupAborted(mySessionGen)) {
                    Thread({
                        abortStartupOnWorker(mySessionGen, projection, createdVideo, createdAudio, localAuxSnapshot, finalCompTarget)
                    }, "SolLateAbortCleanup").apply {
                        isDaemon = true
                        start()
                    }
                    return@post
                }

                auxTargets.clear()
                auxTargets.addAll(localAuxSnapshot)
                companionTarget = finalCompTarget
                videoPipeline = createdVideo
                audioEngine = createdAudio
                broadcastActive = true
                broadcastStarting.set(false)
                currentLiveStateLabel = "CONNECTING TO INGEST..."

                maxConfiguredBitrateBps = min(
                    activeSettings.targetBitrateKbps.coerceIn(500, 100_000) * 1000,
                    KeystoreVault.maxVideoBitrateKbpsForDestination(activeSettings) * 1000
                )
                maxConfiguredCompanionBps = createdVideo.companionBitrateBps
                abrTargetBitrateBps = maxConfiguredBitrateBps
                activeThermalCeilingBps = maxConfiguredBitrateBps
                lastAppliedThermalCeilingBps = maxConfiguredBitrateBps
                activeBitrateBps = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                    maxConfiguredBitrateBps,
                    abrTargetBitrateBps,
                    activeThermalCeilingBps
                )
                minAdaptiveBitrateBps = computeDynamicAbrFloorBps(maxConfiguredBitrateBps)
                calmTicksCount = 0
                zeroThroughputStallTicks = 0
                lastDroppedTotal = 0L

                registerFastNetworkHandoverWatcher(mySessionGen)
                attachFloatingOverlayPill()
                SolServiceNotificationHelper.updateStreamNotification(
                    this@SolStreamService,
                    "LIVE: ${videoInfo.outWidth}x${videoInfo.outHeight}@${videoInfo.fps} (${videoInfo.codecKey})",
                    pillTouchThroughActive
                )
                notifyDashboardStateChanged()

                mainHandler.postDelayed({
                    if (broadcastActive && mySessionGen == connectionSessionGen.get()) {
                        DiagnosticsLogger.captureLiveAudioPolicySnapshot(this@SolStreamService)
                    }
                }, 600L)

                connectRtmpAsync(primaryStreamUrl, mySessionGen, initialClient)
                for (aux in localAuxSnapshot) aux.startAsync()
                if (videoInfo.companionActive) finalCompTarget?.startAsync()

                mainHandler.removeCallbacks(healthTickRunnable)
                mainHandler.postDelayed(healthTickRunnable, 2000L)
            }
        } catch (t: Throwable) {
            abortStartupOnWorker(
                sessionGen = mySessionGen,
                projection = projection,
                vPipeline = vPipeline,
                aEngine = aEngine,
                auxToStop = sessionAuxList,
                compToStop = sessionCompTarget,
                userToastMsg = "Could not start broadcast (${t.javaClass.simpleName}).",
                logTag = "START_ERR",
                logMsg = "Unexpected broadcast startup error (${t.javaClass.simpleName}: ${t.message ?: "unknown"})."
            )
        }
    }

    private fun createAuxTarget(
        name: String,
        fullUrl: String,
        codecKey: String,
        sessionGen: Long,
        width: Int,
        height: Int,
        fps: Int,
        usesSharedPrimaryHeaders: Boolean
    ): SolAuxRtmpTarget = SolAuxRtmpTarget(
        name = name,
        fullUrl = fullUrl,
        codecKey = codecKey,
        sessionGen = sessionGen,
        videoWidth = width,
        videoHeight = height,
        videoFps = fps,
        usesSharedPrimaryHeaders = usesSharedPrimaryHeaders,
        isWifiOrEthernet = { isCurrentNetworkWifiOrEthernet() },
        isSessionStillValid = { gen, targetStopped ->
            shouldAcceptConnectionCallback(broadcastActive, gen, connectionSessionGen.get(), targetStopped)
        },
        fallbackPrimaryHeaders = { cachedSps?.let { Triple(it, cachedPps, cachedVps) } },
        postOnMain = { block -> mainHandler.post(block) },
        postDelayedOnMain = { delayMs, block -> mainHandler.postDelayed(block, delayMs) },
        onStateChanged = { pillController?.refreshExpandedControls() }
    )

    private fun registerFastNetworkHandoverWatcher(sessionGen: Long) {
        unregisterFastNetworkHandoverWatcher()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            lastActiveNetworkHandle = cm.activeNetwork?.networkHandle ?: 0L
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!broadcastActive || sessionGen != connectionSessionGen.get()) return
                    val handle = network.networkHandle
                    val prev = lastActiveNetworkHandle
                    lastActiveNetworkHandle = handle
                    if (prev != 0L && handle != prev) {
                        val caps = try { cm.getNetworkCapabilities(network) } catch (_: Exception) { null }
                        val pipeName = when {
                            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "5G / Mobile Data"
                            else -> "Alternate Network"
                        }
                        DiagnosticsLogger.log(
                            "NET_HANDOFF",
                            "Active internet route switched to $pipeName; triggering fast 0.3s network handover..."
                        )
                        scheduleSilentReconnect("Route handoff to $pipeName", sessionGen, immediateHandover = true)
                        mainHandler.postDelayed({
                            if (broadcastActive && sessionGen == connectionSessionGen.get()) {
                                for (aux in auxTargets) aux.startAsync()
                                companionTarget?.startAsync()
                            }
                        }, 350L)
                    }
                }
            }
            networkCallback = cb
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(cb, mainHandler)
            } else {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(req, cb)
            }
        } catch (_: Exception) {
        }
    }

    private fun unregisterFastNetworkHandoverWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun cancelPendingReconnectTimer() {
        val prev = pendingReconnectRunnable
        pendingReconnectRunnable = null
        if (prev != null) mainHandler.removeCallbacks(prev)
        reconnectScheduled.set(false)
    }

    private fun cancelPendingSecurityBrbTransition() {
        val prev = pendingSecurityBrbRunnable
        pendingSecurityBrbRunnable = null
        if (prev != null) mainHandler.removeCallbacks(prev)
    }

    private fun computeDynamicAbrFloorBps(configuredMaxBps: Int): Int =
        max(SolThermalGovernor.MIN_SAFE_BITRATE_BPS, min(6_000_000, (configuredMaxBps * 35) / 100))

    private fun computeNative30FpsSafeThermalFloorBps(): Int {
        val maxDim = max(activeNegotiatedWidth, activeNegotiatedHeight)
        return when {
            maxDim >= 2560 -> 12_000_000
            maxDim >= 1920 -> 8_000_000
            else -> maxConfiguredBitrateBps
        }
    }

    private fun copyToByteArray(src: ByteBuffer): ByteArray {
        val dup = src.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    private fun connectRtmpAsync(url: String, sessionGen: Long, targetClient: RtmpClient) {
        connectAttemptStartElapsedMs = SystemClock.elapsedRealtime()
        Thread({
            if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
                targetClient !== rtmpClient
            ) return@Thread
            try {
                val endpointLabel = if (usingBackupUrl) "Backup RTMPS (?backup=1)" else "Primary RTMPS"
                val chunkBytes = resolveAdaptiveRtmpChunkSize(isCurrentNetworkWifiOrEthernet(), url)
                DiagnosticsLogger.log(
                    "NETWORK",
                    "Connecting to $endpointLabel server (TLS Host Verified)...",
                    "chunk=${chunkBytes}B"
                )
                targetClient.connect(url)
            } catch (e: Exception) {
                if (targetClient === rtmpClient) {
                    val errDetail = e.message ?: e.javaClass.simpleName
                    DiagnosticsLogger.log("NET_ERR", "RTMPS connect exception (${e.javaClass.simpleName}).", errDetail)
                    scheduleSilentReconnect(errDetail, sessionGen)
                }
            }
        }, "SolRtmpConnectAttempt").apply {
            isDaemon = true
            start()
        }
    }

    private fun scheduleSilentReconnect(
        reason: String,
        sessionGen: Long,
        immediateHandover: Boolean = false
    ) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get())) return
        if (immediateHandover) {
            cancelPendingReconnectTimer()
            usingBackupUrl = false
            serverFailureReconnectCount = 0
        }
        if (!reconnectScheduled.compareAndSet(false, true)) return

        rtmpConnected = false
        awaitingFirstKeyframeOnPrimary = false
        rtmpConnectedSinceElapsedMs = 0L
        reconnectCount++
        if (!immediateHandover && !isOfflineDnsResolveFailure(reason)) {
            serverFailureReconnectCount++
        }
        DiagnosticsLogger.reconnectAttempts++
        val totalReconnects = DiagnosticsLogger.reconnectAttempts
        currentLiveStateLabel = "RECONNECTING (#$totalReconnects)..."

        if (shouldSwitchToYoutubeBackup(
                immediateHandover = immediateHandover,
                reason = reason,
                nonDnsReconnectCount = serverFailureReconnectCount,
                hasBackupUrl = !backupStreamUrl.isNullOrBlank(),
                alreadyUsingBackup = usingBackupUrl
            )
        ) {
            usingBackupUrl = true
        }
        val targetUrl = if (usingBackupUrl && !backupStreamUrl.isNullOrBlank()) backupStreamUrl!! else primaryStreamUrl
        val delayMs = if (immediateHandover) 300L else when (reconnectCount) {
            1 -> 1200L
            2 -> 2200L
            3 -> 3800L
            else -> 5500L
        }
        val targetDesc = if (usingBackupUrl) "YouTube Backup Server (b.rtmps)" else "Primary Server"
        DiagnosticsLogger.log(
            "RECONNECT",
            "Network hiccup ($reason). Auto-reconnecting (#$totalReconnects) via $targetDesc in ${delayMs / 1000.0}s while keeping game capture alive."
        )
        mainHandler.post {
            pillController?.updateTelemetry()
            notifyDashboardStateChanged()
        }

        val task = Runnable {
            pendingReconnectRunnable = null
            reconnectScheduled.set(false)
            if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get())) return@Runnable
            val oldClient = rtmpClient
            cumulativeDroppedFramesBeforeReconnect += lastDroppedTotal
            lastDroppedTotal = 0L

            parseIngestHostAndPort(targetUrl)
            val freshClient = buildConfiguredPrimaryRtmpClient(sessionGen, targetUrl)
            rtmpClient = freshClient
            lastCallbackBitrateKbps = -1
            lastCallbackBitrateElapsedMs = 0L
            SolRtmpTelemetryBridge.resetSessionByteCounter()

            if (oldClient != null) {
                Thread({
                    SolRtmpTelemetryBridge.clearCacheSafely(oldClient)
                    try { oldClient.disconnect() } catch (_: Exception) {}
                }, "SolOldRtmpClose").apply {
                    isDaemon = true
                    start()
                }
            }
            connectRtmpAsync(targetUrl, sessionGen, freshClient)
        }
        pendingReconnectRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    fun stopLiveBroadcast(reason: String = "Stopped by user", saveSyncOnDestroy: Boolean = false) {
        val wasStarting = broadcastStarting.getAndSet(false)
        val wasLive = broadcastActive
        val wasBench = benchmarkOnlyActive
        connectionSessionGen.incrementAndGet()
        cancelPendingReconnectTimer()
        cancelPendingSecurityBrbTransition()
        SolServiceNotificationHelper.cancelReconnectNotification(this)
        pillController?.dismissKillRecoveryBanner()

        if (!wasLive && !wasBench) {
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            if (wasStarting) {
                val earlyProj = mediaProjection
                mediaProjection = null
                if (earlyProj != null) {
                    Thread({ try { earlyProj.stop() } catch (_: Exception) {} }, "SolAbortProjStop").apply {
                        isDaemon = true
                        start()
                    }
                }
                val earlyWifi = wifiLock
                wifiLock = null
                SolServiceNotificationHelper.releaseWifiLockSafely(earlyWifi)
                unregisterFastNetworkHandoverWatcher()
                resetTransientSessionTrackers()
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
                DiagnosticsLogger.log("START_ABORT", "Broadcast startup cancelled mid-init ($reason).")
                notifyDashboardStateChanged()
            }
            return
        }

        DiagnosticsLogger.lockFinalMicStatusBeforeStop()
        if (wasLive) {
            DiagnosticsLogger.captureLiveAudioPolicySnapshot(this)
        }

        broadcastActive = false
        benchmarkOnlyActive = false
        CodecCapabilityProbe.isBroadcastStartingOrLive = false
        rtmpConnected = false
        awaitingFirstKeyframeOnPrimary = false
        rtmpConnectedSinceElapsedMs = 0L
        currentLiveStateLabel = "IDLE (Ready)"
        mainHandler.removeCallbacks(healthTickRunnable)
        unregisterFastNetworkHandoverWatcher()

        if (wasBench) {
            appBenchmarker.stopZeroGlFrameProfiler()
            val benchSummary = appBenchmarker.buildSummary()
            if (benchSummary.usedVirtualDisplayFps && benchSummary.frameMetrics.sessionAvgFps > 0) {
                DiagnosticsLogger.recordFpsSample(benchSummary.frameMetrics.sessionAvgFps)
                if (benchSummary.frameMetrics.onePercentLowFps > 0) {
                    DiagnosticsLogger.lastOnePercentLowFps = benchSummary.frameMetrics.onePercentLowFps
                }
            }
            DiagnosticsLogger.log("BENCH_SUMMARY", benchSummary.formatReportLine())
        }

        val liveHealth = refreshCachedHardwareSnapshot()
        DiagnosticsLogger.recordDeviceHealthFromSnapshot(this, liveHealth)
        val avgAppCpu = if (appCpuSamplesCount > 0L) (appCpuSamplesSum / appCpuSamplesCount).toInt() else lastAppCpuPercent
        val appRamMb = max(DiagnosticsLogger.peakTotalPssMb, DiagnosticsLogger.lastJavaHeapMb + DiagnosticsLogger.lastNativeHeapMb).coerceAtLeast(45)
        val totalUsedGb = (liveHealth.totalRamGb.toFloat() - liveHealth.availRamGb).coerceAtLeast(0.5f)
        val gameOsRamGb = (totalUsedGb - (appRamMb / 1024.0f)).coerceAtLeast(0.3f)

        val glAvgMs = videoPipeline?.sessionAvgGlFrameMs ?: 0f
        val glPeakMs = videoPipeline?.sessionPeakGlFrameMs ?: 0f
        val audAvgMs = audioEngine?.sessionAvgAudioMixMs ?: 0f
        val audPeakMs = audioEngine?.sessionPeakAudioMixMs ?: 0f
        val halShifts = audioEngine?.micHalShiftCount ?: 0
        val timingSuffix = if (wasLive && (glAvgMs > 0f || audAvgMs > 0f || halShifts > 0)) {
            val glPart = if (glAvgMs > 0f) String.format(Locale.US, " | GL: %.2fms avg (Peak %.2fms)", glAvgMs, glPeakMs) else ""
            val audPart = if (audAvgMs > 0f) String.format(Locale.US, " | Audio DSP: %.2fms avg (Peak %.2fms)", audAvgMs, audPeakMs) else ""
            val halPart = if (halShifts > 0) " | HAL Shifts: $halShifts" else ""
            "$glPart$audPart$halPart"
        } else ""

        DiagnosticsLogger.log(
            "RESOURCE_SPLIT",
            "Resource Telemetry: SolStream Process ~${avgAppCpu}% CPU (Peak ${peakAppCpuPercent}%) & ${appRamMb} MB RAM$timingSuffix | Android Thermal Pressure: ${liveHealth.thermalPressurePercent}% | Game + OS RAM: ${String.format(Locale.US, "%.1f", gameOsRamGb)} GB (of ${liveHealth.totalRamGb} GB)."
        )
        DiagnosticsLogger.log("SESSION_END", "Stream ended ($reason).")
        val snap = DiagnosticsLogger.finishAndSaveBenchmark(this, isGlipBaseline = wasBench)
        val fullReport = DiagnosticsLogger.buildShareableReport(this)
        val peakTempTag = if (snap.peakBatteryTempC > 0f) String.format(Locale.US, "%.1f°C", snap.peakBatteryTempC) else "N/A"
        val reportHeader = "${snap.label} (${snap.durationMinutes}m • Peak $peakTempTag)"
        val appCtx = applicationContext
        if (saveSyncOnDestroy) {
            saveReportToLocalArchive(appCtx, reportHeader, fullReport)
        } else {
            Thread({ saveReportToLocalArchive(appCtx, reportHeader, fullReport) }, "SolReportArchiveIo").apply {
                isDaemon = true
                start()
            }
        }

        cleanupResources()
        detachFloatingOverlayPill()
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifyDashboardStateChanged()
    }

    private fun cleanupResources() {
        val clientToClose = rtmpClient
        rtmpClient = null

        val auxListToClose = ArrayList(auxTargets)
        auxTargets.clear()

        val compToClose = companionTarget
        companionTarget = null
        splitEncodeSimulcastActive = false

        val audioToClose = audioEngine
        audioEngine = null
        audioToClose?.rtmpHandshakeReady = true

        val videoToClose = videoPipeline
        videoPipeline = null

        val projToClose = mediaProjection
        mediaProjection = null

        val wifiToRelease = wifiLock
        wifiLock = null

        releaseBenchmarkProjectionSafely()
        resetTransientSessionTrackers()
        videoToClose?.prepareForImmediateStop()

        for (aux in auxListToClose) {
            try { aux.stop() } catch (_: Exception) {}
        }
        try { compToClose?.stop() } catch (_: Exception) {}

        val latch = CountDownLatch(1)
        activeTeardownLatch = latch

        Thread({
            try {
                if (clientToClose != null) {
                    SolRtmpTelemetryBridge.clearCacheSafely(clientToClose)
                    try { clientToClose.disconnect() } catch (_: Exception) {}
                }
                try { audioToClose?.stopStreamingAudio() } catch (_: Exception) {}
                try { videoToClose?.stopPipeline() } catch (_: Exception) {}
                try { projToClose?.stop() } catch (_: Exception) {}
                SolServiceNotificationHelper.releaseWifiLockSafely(wifiToRelease)
            } finally {
                latch.countDown()
            }
        }, "SolAsyncStopCleanup").apply {
            isDaemon = true
            start()
        }
    }

    private fun probeIngestTcpRttIfNeeded() {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (primaryIngestHost.isBlank() || nowElapsed - lastRttProbeElapsedMs < 16_000L) return
        lastRttProbeElapsedMs = nowElapsed
        val host = primaryIngestHost
        val port = primaryIngestPort
        try {
            rttProbeExecutor.execute {
                if (!broadcastActive || !rtmpConnected) return@execute
                val sock = Socket()
                try {
                    sock.tcpNoDelay = true
                    val t0 = SystemClock.elapsedRealtime()
                    sock.connect(InetSocketAddress(host, port), 2500)
                    val rtt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    if (DiagnosticsLogger.lastRttSourceLabel != "RTMP Ping") {
                        DiagnosticsLogger.lastRttMs = rtt
                        DiagnosticsLogger.lastRttSourceLabel = "TCP Connect"
                    }
                } catch (_: Exception) {
                } finally {
                    try { sock.close() } catch (_: Exception) {}
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun maybeLogLowStorageWarning(health: LiveHardwareHealth) {
        if (lowStorageWarnedThisSession) return
        if (health.storageFreePercent in 1 until CodecCapabilityProbe.LOW_STORAGE_WARN_PERCENT) {
            lowStorageWarnedThisSession = true
            DiagnosticsLogger.log(
                "STORAGE_WARN",
                "SolStorageGuard™: Low internal storage (${health.storageFreePercent}% free / ${String.format(Locale.US, "%.1f", health.storageFreeGb)} GB) — keep >15% free to prevent UFS stutter & LMKD kills."
            )
        }
    }

    private fun scheduleSolShieldIntegrityCheckIfDue(nowElapsed: Long) {
        if (!broadcastActive || !activeSettings.solShieldEnabled) return
        if (lastSecurityCheckElapsedMs > 0L && nowElapsed - lastSecurityCheckElapsedMs < 30_000L) return
        lastSecurityCheckElapsedMs = nowElapsed
        val myGen = connectionSessionGen.get()
        val appCtx = applicationContext
        try {
            checkpointExecutor.execute {
                if (!broadcastActive || myGen != connectionSessionGen.get()) return@execute
                val report = SolSecurityShield.runSelfIntegrityCheck(appCtx)
                if (report.severity == SolSecurityShield.ThreatSeverity.CRITICAL && report.shouldTriggerBroadcastSlate) {
                    mainHandler.post {
                        if (!broadcastActive || myGen != connectionSessionGen.get()) return@post
                        val vPipe = videoPipeline ?: return@post
                        val nowMs = SystemClock.elapsedRealtime()
                        if (vPipe.activeSceneMode == "LIVE" &&
                            (lastSecurityAlertTriggeredElapsedMs == 0L || nowMs - lastSecurityAlertTriggeredElapsedMs >= 120_000L)
                        ) {
                            lastSecurityAlertTriggeredElapsedMs = nowMs
                            val detail = report.findings.firstOrNull().orEmpty()
                            DiagnosticsLogger.log("SOLSHIELD_CRIT", report.headline, detail)
                            triggerTwoStageSecurityCountermeasure(report.headline)
                        }
                    }
                } else if (report.severity == SolSecurityShield.ThreatSeverity.ADVISORY && !userCaAdvisoryLoggedThisSession) {
                    val nonSelfFinding = report.findings.firstOrNull { !it.contains("microphone session", ignoreCase = true) }
                    if (nonSelfFinding != null) {
                        userCaAdvisoryLoggedThisSession = true
                        DiagnosticsLogger.log("SOLSHIELD_INFO", nonSelfFinding)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    // === 2s PING GUARD ABR 2.0 + SOLTEMPGUARD™ 2.0 (PID dT/dt) + 10s HEALTH + 30s SOLSHIELD™ + 60s CHECKPOINT ===
    private fun runHealthAndRecoveryTick() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val pollFullHealth = shouldPollFullHardwareHealth(lastHardwareHealthPollElapsedMs, nowElapsed)
        val tempC: Float
        val reportedThermal: Int
        if (pollFullHealth) {
            lastHardwareHealthPollElapsedMs = nowElapsed
            val health = refreshCachedHardwareSnapshot()
            DiagnosticsLogger.recordDeviceHealthFromSnapshot(this, health)
            tempC = health.batteryTempC
            reportedThermal = health.thermalStatus
            tempVelocityTracker.recordSample(nowElapsed, tempC)
            if (health.powerWatts > 0.1f) {
                DiagnosticsLogger.recordPowerWattsSample(health.powerWatts)
                if (benchmarkOnlyActive) appBenchmarker.recordPowerWatts(health.powerWatts)
            }
            maybeLogLowStorageWarning(health)
            if (shouldPromoteStartPowerToBypassPd(
                    currentStartLabel = DiagnosticsLogger.startPowerSourceLabel,
                    livePowerLabel = health.powerSourceLabel,
                    elapsedSinceStartMs = nowElapsed - sessionStartedElapsedMs
                )
            ) {
                DiagnosticsLogger.startPowerSourceLabel = health.powerSourceLabel
            }
        } else {
            tempC = cachedLiveTempC
            reportedThermal = DiagnosticsLogger.readThermalStatus(this)
            if (reportedThermal > DiagnosticsLogger.worstThermalState) {
                DiagnosticsLogger.worstThermalState = reportedThermal
            }
        }
        videoPipeline?.liveHudTempC = tempC
        val headroom = DiagnosticsLogger.lastThermalHeadroom
        val thermal = SolThermalGovernor.resolveEffectiveThermalStatus(reportedThermal, headroom, deviceThermalThresholds)
        val heatingVelocity = tempVelocityTracker.lastVelocityCPerMin

        if ((broadcastActive || benchmarkOnlyActive) && nowElapsed - lastCheckpointSavedElapsedMs >= 60_000L) {
            lastCheckpointSavedElapsedMs = nowElapsed
            val appCtx = applicationContext
            try {
                checkpointExecutor.execute {
                    if (broadcastActive || benchmarkOnlyActive) DiagnosticsLogger.saveLiveCheckpoint(appCtx)
                }
            } catch (_: RejectedExecutionException) {
            }
        }

        val nowCpuMs = Process.getElapsedCpuTime()
        val deltaCpuMs = (nowCpuMs - prevProcessCpuTimeMs).coerceAtLeast(0L)
        val deltaWallMs = (nowElapsed - prevProcessSampleWallMs).coerceAtLeast(1L)
        prevProcessCpuTimeMs = nowCpuMs
        prevProcessSampleWallMs = nowElapsed
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val measuredAppCpu = ((deltaCpuMs * 100.0f) / (deltaWallMs * cores).toFloat()).roundToInt().coerceIn(1, 100)
        lastAppCpuPercent = measuredAppCpu
        if (measuredAppCpu > peakAppCpuPercent) peakAppCpuPercent = measuredAppCpu
        appCpuSamplesSum += measuredAppCpu.toLong()
        appCpuSamplesCount++

        if (broadcastActive) {
            scheduleSolShieldIntegrityCheckIfDue(nowElapsed)

            if (rtmpConnected && (reconnectCount > 0 || serverFailureReconnectCount > 0) &&
                rtmpConnectedSinceElapsedMs > 0L &&
                nowElapsed - rtmpConnectedSinceElapsedMs >= 30_000L
            ) {
                reconnectCount = 0
                serverFailureReconnectCount = 0
            }

            val client = rtmpClient
            val vPipe = videoPipeline
            if (client != null && vPipe != null) {
                val bridgeFrames = SolRtmpTelemetryBridge.readCacheItemsCount(client)
                val qFrames = if (bridgeFrames >= 0) bridgeFrames else inFlightVideoFrames.get().coerceAtLeast(0)
                val qCap = SolRtmpTelemetryBridge.readCacheSizeCapacity(client).coerceAtLeast(60)
                val bridgeBytes = SolRtmpTelemetryBridge.readSentQueueBytes(client)
                val qBytes = if (bridgeBytes >= 0L) bridgeBytes else inFlightVideoBytes.get().coerceAtLeast(0L)
                var rttMs = SolRtmpTelemetryBridge.readRttMs(client)
                val droppedVideo = SolRtmpTelemetryBridge.readDroppedVideoFrames(client)
                val sentKbps = if (nowElapsed - lastCallbackBitrateElapsedMs <= 4500L && lastCallbackBitrateKbps >= 0) {
                    lastCallbackBitrateKbps
                } else {
                    SolRtmpTelemetryBridge.readSentBitrateKbps(client)
                }

                DiagnosticsLogger.lastQueueFrames = qFrames
                DiagnosticsLogger.lastQueueCapacity = qCap
                DiagnosticsLogger.lastQueueBytes = qBytes
                DiagnosticsLogger.lastSendLatencyMs = lastVideoSendLatencyMs
                if (rttMs > 0L) {
                    DiagnosticsLogger.lastRttMs = rttMs
                    DiagnosticsLogger.lastRttSourceLabel = "RTMP Ping"
                } else {
                    probeIngestTcpRttIfNeeded()
                    rttMs = DiagnosticsLogger.lastRttMs
                }
                DiagnosticsLogger.droppedVideoFrames = (cumulativeDroppedFramesBeforeReconnect + droppedVideo).toInt()
                val droppedDelta = max(0L, droppedVideo - lastDroppedTotal)
                lastDroppedTotal = droppedVideo

                // 8.5s Connect-Timeout Watchdog
                if (!rtmpConnected && !reconnectScheduled.get() &&
                    connectAttemptStartElapsedMs > 0L &&
                    nowElapsed - connectAttemptStartElapsedMs >= 8_500L
                ) {
                    connectAttemptStartElapsedMs = nowElapsed
                    DiagnosticsLogger.log("CONN_TIMEOUT", "RTMPS handshake timed out after 8.5s; cycling to fresh socket reconnect...")
                    scheduleSilentReconnect("Handshake timeout (8.5s)", connectionSessionGen.get())
                }

                // 6s Zombie-Socket Stall Watchdog
                if (rtmpConnected && vPipe.actualEncodedFps >= 15) {
                    val zeroSentConfirmed = (sentKbps in 0..5) &&
                        ((qFrames >= 25) || (qBytes > 1_200_000L) || (droppedDelta >= 10L))
                    val severeBlockingSendStall = (lastVideoSendLatencyMs > 1200L) && (qFrames >= 20 || droppedDelta >= 8L)
                    if (zeroSentConfirmed || severeBlockingSendStall) {
                        zeroThroughputStallTicks++
                        if (zeroThroughputStallTicks >= 3) {
                            zeroThroughputStallTicks = 0
                            DiagnosticsLogger.log(
                                "ZOMBIE_SOCKET",
                                "Detected silent Wi-Fi/router stall (6s outbound socket stall with queued frames); forcing clean RTMPS reconnect.",
                                "sentKbps=$sentKbps qFrames=$qFrames qKB=${qBytes / 1024} dropsDelta=$droppedDelta enqMs=$lastVideoSendLatencyMs"
                            )
                            scheduleSilentReconnect("Silent socket stall (6s)", connectionSessionGen.get())
                        }
                    } else {
                        zeroThroughputStallTicks = 0
                    }
                } else {
                    zeroThroughputStallTicks = 0
                }

                // 3-Stage Modular SolThermalGovernor (Stage 2/3 SEVERE/CRITICAL + 43.8°C Backstop + Stage 1 PID dT/dt)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val stage2Decision = SolThermalGovernor.evaluateStage2SevereTransition(
                        state = stage2ThermalState,
                        nowElapsedMs = nowElapsed,
                        thermalStatus = thermal,
                        tempC = tempC,
                        headroomRatio = headroom,
                        thresholds = deviceThermalThresholds,
                        activeNegotiatedFps = activeNegotiatedFps,
                        maxConfiguredBitrateBps = maxConfiguredBitrateBps,
                        minAbrFloorBps = minAdaptiveBitrateBps,
                        native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                        manualCoolModeEnabled = manualCoolModeEnabled,
                        hasCompanionTarget = (companionTarget != null),
                        companionPausedByThermal = vPipe.companionPausedByThermal,
                        canAutoDisableGpuSharpen = (!userManuallyOverrodeSharp && vPipe.liveGpuSharpen)
                    )
                    stage2ThermalState = stage2Decision.nextState
                    if (stage2Decision.shouldPauseCompanion) {
                        vPipe.companionPausedByThermal = true
                        DiagnosticsLogger.log("THERMAL", "Phone reached Critical warmth; paused secondary 9:16 Companion encode to protect Primary stream.")
                    } else if (stage2Decision.shouldResumeCompanion) {
                        vPipe.companionPausedByThermal = false
                    }
                    if (stage2Decision.shouldDisableAutoGpuSharpen) {
                        vPipe.liveGpuSharpen = false
                        activeSettings = activeSettings.copy(gpuSharpen = false)
                    }
                    stage2Decision.syncPipelineCoolThrottle30?.let { vPipe.thermalThrottle30Fps = it }
                    stage2Decision.logMessage?.let { DiagnosticsLogger.log("THERMAL", it) }

                    val anyStage2CoolActive = stage2ThermalState.anyAutoStage2Active || manualCoolModeEnabled
                    val tempGuardCushionBps = SolThermalGovernor.computeThermalBitrateCeilingBps(
                        maxConfiguredBps = maxConfiguredBitrateBps,
                        minAbrFloorBps = minAdaptiveBitrateBps,
                        native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                        activeNegotiatedFps = activeNegotiatedFps,
                        coolModeActive = false,
                        tempGuardActive = true
                    )
                    val wasTempGuardActive = solTempGuardState.active
                    val nextTempGuardState = SolThermalGovernor.evaluateSolTempGuardTransition(
                        state = solTempGuardState,
                        nowElapsedMs = nowElapsed,
                        thermalStatus = thermal,
                        headroomRatio = headroom,
                        avgQp = DiagnosticsLogger.lastAverageQp,
                        severeCoolModeActive = anyStage2CoolActive,
                        isLiveScene = (vPipe.activeSceneMode == "LIVE"),
                        activeBitrateBps = activeBitrateBps,
                        cushionedCeilingBps = tempGuardCushionBps,
                        sendQueueFrames = qFrames,
                        heatingVelocityCPerMin = heatingVelocity,
                        entryHeadroomThreshold = deviceThermalThresholds.moderateEntryHeadroom,
                        exitHeadroomThreshold = deviceThermalThresholds.moderateExitHeadroom
                    )
                    solTempGuardState = nextTempGuardState
                    if (nextTempGuardState.active != wasTempGuardActive) {
                        if (nextTempGuardState.active) {
                            val cushionMbps = String.format(Locale.US, "%.1f", tempGuardCushionBps / 1_000_000.0)
                            val velTag = String.format(Locale.US, "%+.2f°C/m", heatingVelocity)
                            DiagnosticsLogger.log(
                                "TEMP_GUARD",
                                "SolTempGuard™ 2.0 cushioned saturated bitrate to $cushionMbps Mbps (-15% heat at QP ${DiagnosticsLogger.lastAverageQp}, dT/dt=$velTag) to keep 60 FPS cool."
                            )
                        } else if (!anyStage2CoolActive) {
                            DiagnosticsLogger.log("TEMP_GUARD", "SolTempGuard™ 2.0 released cushion; restored 100% target bitrate ceiling.")
                        }
                    }
                }

                val anyCoolModeActive = stage2ThermalState.anyAutoStage2Active || manualCoolModeEnabled
                val newThermalCeilingBps = SolThermalGovernor.computeThermalBitrateCeilingBps(
                    maxConfiguredBps = maxConfiguredBitrateBps,
                    minAbrFloorBps = minAdaptiveBitrateBps,
                    native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                    activeNegotiatedFps = activeNegotiatedFps,
                    coolModeActive = anyCoolModeActive,
                    tempGuardActive = solTempGuardActive
                )
                activeThermalCeilingBps = newThermalCeilingBps

                if (newThermalCeilingBps != lastAppliedThermalCeilingBps) {
                    val prevAppliedCeilingBps = lastAppliedThermalCeilingBps
                    val steppingDown = newThermalCeilingBps < prevAppliedCeilingBps
                    lastAppliedThermalCeilingBps = newThermalCeilingBps

                    val compRatio = when {
                        anyCoolModeActive && activeNegotiatedFps > 30 -> 65
                        anyCoolModeActive -> 75
                        solTempGuardActive -> 85
                        else -> 100
                    }
                    vPipe.setCompanionBitrateOnFly(max(1_200_000, (maxConfiguredCompanionBps * compRatio) / 100))

                    if (steppingDown) {
                        val nextEffective = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                            maxConfiguredBitrateBps,
                            abrTargetBitrateBps,
                            newThermalCeilingBps
                        )
                        if (nextEffective < activeBitrateBps) {
                            activeBitrateBps = nextEffective
                            if (vPipe.activeSceneMode == "LIVE") vPipe.setBitrateOnFly(activeBitrateBps)
                        }
                    } else if (SolThermalGovernor.shouldRestoreBitrateOnThermalCeilingRelease(
                            adaptiveBitrateEnabled = activeSettings.adaptiveBitrate,
                            activeBitrateBps = activeBitrateBps,
                            prevCeilingBps = prevAppliedCeilingBps,
                            droppedDelta = droppedDelta,
                            qFrames = qFrames
                        )
                    ) {
                        val nextEffective = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                            maxConfiguredBitrateBps,
                            abrTargetBitrateBps,
                            newThermalCeilingBps
                        )
                        if (nextEffective != activeBitrateBps) {
                            activeBitrateBps = nextEffective
                            if (vPipe.activeSceneMode == "LIVE") vPipe.setBitrateOnFly(activeBitrateBps)
                        }
                    }
                }

                // Queue-Aware Ping Guard ABR 2.0 (Single-Owner Arbitration)
                if (activeSettings.adaptiveBitrate && rtmpConnected && vPipe.activeSceneMode == "LIVE") {
                    val queueCongested = (qCap > 0 && qFrames > (qCap * 35) / 100) ||
                        (qFrames > 35) ||
                        (qBytes > 1_600_000L) ||
                        (droppedDelta > 2L) ||
                        (rttMs > 280L && (qFrames > 8 || droppedDelta > 0L || lastVideoSendLatencyMs > 180L))

                    val queueCalm = isQueueCalmForAbrRecovery(
                        qFrames = qFrames,
                        qBytes = qBytes,
                        droppedDelta = droppedDelta.toInt()
                    ) && (rttMs <= 0L || rttMs < 150L)

                    if (queueCongested) {
                        calmTicksCount = 0
                        val reducedAbr = max(minAdaptiveBitrateBps, (activeBitrateBps * 82) / 100)
                        abrTargetBitrateBps = min(abrTargetBitrateBps, reducedAbr)
                        val nextEffective = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                            maxConfiguredBitrateBps,
                            abrTargetBitrateBps,
                            activeThermalCeilingBps
                        )
                        if (nextEffective < activeBitrateBps) {
                            activeBitrateBps = nextEffective
                            vPipe.setBitrateOnFly(activeBitrateBps)
                            if (qFrames > 55 || droppedDelta > 8L) {
                                SolRtmpTelemetryBridge.clearCacheSafely(client)
                                vPipe.requestSyncFrame()
                            }
                            DiagnosticsLogger.log(
                                "PING_GUARD_ABR",
                                "Trimmed stream bitrate to ${String.format(Locale.US, "%.1f", activeBitrateBps / 1_000_000.0)} Mbps so game ping stays flat.",
                                "qFrames=$qFrames/$qCap qKB=${qBytes / 1024} rtt=${rttMs}ms dropsDelta=$droppedDelta"
                            )
                        }
                    } else if (queueCalm && activeBitrateBps < activeThermalCeilingBps) {
                        calmTicksCount++
                        if (calmTicksCount >= 3) {
                            calmTicksCount = 0
                            abrTargetBitrateBps = min(maxConfiguredBitrateBps, max(abrTargetBitrateBps, activeBitrateBps) + 1_500_000)
                            val nextEffective = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                                maxConfiguredBitrateBps,
                                abrTargetBitrateBps,
                                activeThermalCeilingBps
                            )
                            if (nextEffective > activeBitrateBps) {
                                activeBitrateBps = nextEffective
                                vPipe.setBitrateOnFly(activeBitrateBps)
                            }
                        }
                    }
                } else if (!activeSettings.adaptiveBitrate) {
                    abrTargetBitrateBps = maxConfiguredBitrateBps
                }
            }
        }

        pillController?.updateTelemetry()
        notifyDashboardStateChanged()
    }

    // === SOLSHIELD™ TWO-STAGE SECURITY ALERT SLATE & GHOST TOUCH-THROUGH ===

    fun triggerTwoStageSecurityCountermeasure(
        headline: String = "DEVICE INTEGRITY ALERT",
        subtitle: String = "RUNNING COUNTERMEASURES • AUTO-SAFETY INITIATING • VIEWERS PLEASE STAND BY"
    ) {
        triggerSecurityAlertSlate(headline, subtitle)
        cancelPendingSecurityBrbTransition()
        val myGen = connectionSessionGen.get()
        val brbTask = Runnable {
            pendingSecurityBrbRunnable = null
            if (broadcastActive && myGen == connectionSessionGen.get() && videoPipeline?.activeSceneMode == "SECURITY_ALERT") {
                transitionSecurityAlertToBrb()
            }
        }
        pendingSecurityBrbRunnable = brbTask
        mainHandler.postDelayed(brbTask, SolSecurityShield.STAGE1_ALERT_SLATE_DURATION_MS)
    }

    fun triggerSecurityAlertSlate(
        headline: String = "DEVICE INTEGRITY ALERT",
        subtitle: String = "RUNNING COUNTERMEASURES • AUTO-SAFETY INITIATING • VIEWERS PLEASE STAND BY"
    ) {
        val vPipe = videoPipeline ?: return
        val prevScene = vPipe.activeSceneMode
        vPipe.securityAlertHeadline = headline
        vPipe.securityAlertSubtitle = subtitle
        vPipe.setSceneMode("SECURITY_ALERT")
        audioEngine?.streamSceneIsLive = false
        val dsp = audioEngine?.micDsp
        if (dsp != null) {
            if (prevScene == "LIVE") micWasMutedBeforeSceneSwitch = dsp.streamMicMuted
            dsp.streamMicMuted = true
            vPipe.liveVoiceSpeaking = false
        }
        vPipe.setBitrateOnFly(min(activeBitrateBps, 1_500_000))
        pillController?.refreshExpandedControls()
        pillController?.updateTelemetry()
        notifyDashboardStateChanged()
    }

    fun transitionSecurityAlertToBrb() {
        val vPipe = videoPipeline ?: return
        vPipe.setSceneMode("BRB")
        audioEngine?.streamSceneIsLive = false
        audioEngine?.micDsp?.streamMicMuted = true
        vPipe.liveVoiceSpeaking = false
        vPipe.setBitrateOnFly(min(activeBitrateBps, 1_500_000))
        pillController?.refreshExpandedControls()
        pillController?.updateTelemetry()
        notifyDashboardStateChanged()
    }

    fun restoreLiveFromSecurityAlert() {
        cancelPendingSecurityBrbTransition()
        val vPipe = videoPipeline ?: return
        vPipe.setSceneMode("LIVE")
        audioEngine?.streamSceneIsLive = true
        audioEngine?.micDsp?.streamMicMuted = micWasMutedBeforeSceneSwitch
        vPipe.setBitrateOnFly(activeBitrateBps)
        pillController?.refreshExpandedControls()
        pillController?.updateTelemetry()
        notifyDashboardStateChanged()
    }

    internal fun setPillTouchThroughState(enabled: Boolean) {
        if (pillTouchThroughActive == enabled) return
        pillTouchThroughActive = enabled
        if (broadcastActive || benchmarkOnlyActive) {
            val statusLine = if (enabled) {
                "LIVE (Ghost Touch-Through ON — Tap 'Unlock Pill' below to interact)"
            } else {
                "LIVE: ${activeNegotiatedWidth}x${activeNegotiatedHeight}@${activeNegotiatedFps}"
            }
            SolServiceNotificationHelper.updateStreamNotification(this, statusLine, pillTouchThroughActive)
        }
    }

    private fun restorePillTouchFromNotification() {
        pillTouchThroughActive = false
        pillController?.setGhostTouchThrough(false)
        if (broadcastActive || benchmarkOnlyActive) {
            SolServiceNotificationHelper.updateStreamNotification(
                this,
                "LIVE: ${activeNegotiatedWidth}x${activeNegotiatedHeight}@${activeNegotiatedFps}",
                false
            )
        }
        Toast.makeText(this, "Floating Pill unlocked!", Toast.LENGTH_SHORT).show()
    }

    private fun updateEffectiveKeyboardBlurState() {
        val autoBlurWanted = activeSettings.autoBlurKeyboard && imeKeyboardVisible
        videoPipeline?.keyboardBlurActive = manualKeyboardBlurOverride || autoBlurWanted
    }

    private fun ensurePillController(): SolFloatingPillController? {
        val existing = pillController
        if (existing != null) return existing
        val wm = windowManager ?: return null
        return SolFloatingPillController(
            context = this,
            windowManager = wm,
            mainHandler = mainHandler,
            actions = actionRouter
        ).also { pillController = it }
    }

    private fun attachFloatingOverlayPill() = ensurePillController()?.attach()

    private fun detachFloatingOverlayPill() {
        val ctrl = pillController ?: return
        pillController = null
        pillTouchThroughActive = false
        ctrl.detach()
    }

    private fun buildPillSnapshot(): PillTelemetrySnapshot {
        val vPipe = videoPipeline
        val aEng = audioEngine
        val elapsedSec = if (DiagnosticsLogger.sessionStartMs > 0L) {
            max(0L, (System.currentTimeMillis() - DiagnosticsLogger.sessionStartMs) / 1000L)
        } else 0L
        val liveTemp = if (cachedLiveTempC > 0f) cachedLiveTempC else DiagnosticsLogger.startTempC
        val appRamMb = max(
            DiagnosticsLogger.peakTotalPssMb,
            DiagnosticsLogger.lastJavaHeapMb + DiagnosticsLogger.lastNativeHeapMb
        ).coerceAtLeast(45)
        val activeAuxCount = auxTargets.count { it.connected } + (if (companionTarget?.connected == true) 1 else 0)
        val benchLiveFps = if (benchmarkOnlyActive && appBenchmarker.isVirtualDisplayActive) {
            appBenchmarker.frameEngine.snapshot().liveFps
        } else 0

        return PillTelemetrySnapshot(
            isBenchmarkOnly = benchmarkOnlyActive,
            elapsedSec = elapsedSec,
            liveTempC = liveTemp,
            peakPssMb = DiagnosticsLogger.peakTotalPssMb,
            rtmpConnected = rtmpConnected,
            worstThermalState = DiagnosticsLogger.worstThermalState,
            encodedBitrateBps = vPipe?.actualEncodedBitrateBps ?: 0,
            encodedFps = if (benchmarkOnlyActive) benchLiveFps else (vPipe?.actualEncodedFps ?: 0),
            freshCaptureFps = vPipe?.actualFreshCaptureFps ?: 0,
            micMuted = aEng?.micDsp?.streamMicMuted ?: false,
            gameMuted = aEng?.gameStreamMuted ?: false,
            sceneMode = vPipe?.activeSceneMode ?: "LIVE",
            clipCount = DiagnosticsLogger.getClipHighlightCount(),
            activeSettings = activeSettings,
            shortMicPillLabel = aEng?.shortMicPillLabel ?: "Phone Studio",
            keyboardBlurActive = vPipe?.keyboardBlurActive == true,
            manualKeyboardBlurOverride = manualKeyboardBlurOverride,
            activeBitrateBps = activeBitrateBps,
            thermalThrottle30Fps = vPipe?.thermalThrottle30Fps == true,
            manual30FpsSaverEnabled = manualCoolModeEnabled,
            autoThermalNative30BitrateTrimActive = stage2ThermalState.autoNative30BitrateTrimActive || solTempGuardActive,
            thermalPressurePercent = cachedThermalPressurePct,
            queueFrames = DiagnosticsLogger.lastQueueFrames,
            enqueueLatencyMs = DiagnosticsLogger.lastSendLatencyMs,
            rttMs = DiagnosticsLogger.lastRttMs,
            rttSourceLabel = DiagnosticsLogger.lastRttSourceLabel,
            appCpuPercent = lastAppCpuPercent,
            appRamMb = appRamMb,
            totalRamGb = cachedTotalRamGb,
            availRamGb = cachedAvailRamGb,
            activeAuxCount = activeAuxCount,
            loupesPaused = vPipe?.liveShortsLoupesPaused == true,
            cinemaGradeMode = activeSettings.cinemaGradeMode
        )
    }

    // === LIVE DASHBOARD & BITRATE / COOL-MODE ARBITRATION ===

    fun applyDashboardSettingsLive(updated: StreamSettings) = saveAndPushSettings(updated)

    private fun saveAndPushSettings(updated: StreamSettings) {
        val safe = KeystoreVault.enforcePlatformLimits(updated).first
        activeSettings = safe
        KeystoreVault.saveSettings(this, safe)
        audioEngine?.updateLiveSettings(safe)

        val vPipe = videoPipeline
        vPipe?.applyLiveVisualSettings(safe)
        if (broadcastActive && vPipe != null) {
            val requestedBps = min(
                safe.targetBitrateKbps.coerceIn(500, 100_000) * 1000,
                KeystoreVault.maxVideoBitrateKbpsForDestination(safe) * 1000
            )
            if (requestedBps != maxConfiguredBitrateBps) {
                maxConfiguredBitrateBps = requestedBps
                abrTargetBitrateBps = requestedBps
                minAdaptiveBitrateBps = computeDynamicAbrFloorBps(maxConfiguredBitrateBps)
                if (maxConfiguredBitrateBps < SolThermalGovernor.MIN_TEMP_GUARD_BITRATE_BPS && solTempGuardState.active) {
                    solTempGuardState = SolThermalGovernor.TempGuardState(lastReleasedElapsedMs = SystemClock.elapsedRealtime())
                }
                val anyCoolNow = stage2ThermalState.anyAutoStage2Active || manualCoolModeEnabled
                val newCeiling = SolThermalGovernor.computeThermalBitrateCeilingBps(
                    maxConfiguredBps = maxConfiguredBitrateBps,
                    minAbrFloorBps = minAdaptiveBitrateBps,
                    native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                    activeNegotiatedFps = activeNegotiatedFps,
                    coolModeActive = anyCoolNow,
                    tempGuardActive = solTempGuardActive
                )
                activeThermalCeilingBps = newCeiling
                lastAppliedThermalCeilingBps = newCeiling
                activeBitrateBps = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                    maxConfiguredBitrateBps,
                    abrTargetBitrateBps,
                    newCeiling
                )
                if (vPipe.activeSceneMode == "LIVE") {
                    vPipe.setBitrateOnFly(activeBitrateBps)
                    activeBitrateBps = vPipe.currentBitrateBps
                }
            }
        }

        updateEffectiveKeyboardBlurState()
        DiagnosticsLogger.activeOverlaysDesc = buildActiveOverlaysSummary(safe)
        audioEngine?.let {
            DiagnosticsLogger.activeAudioDspDesc =
                "${it.micDsp.voiceGenderProfile}/${it.micDsp.voicePreset} • ${it.micDsp.activeDenoiserSummary} • ${activeAudioBitrateKbps}k AAC"
        }
        pillController?.refreshExpandedControls()
        notifyDashboardStateChanged()
    }

    private fun applySteppedLiveBitrateBps(requestedBps: Int) {
        maxConfiguredBitrateBps = requestedBps
        abrTargetBitrateBps = requestedBps
        minAdaptiveBitrateBps = computeDynamicAbrFloorBps(maxConfiguredBitrateBps)
        if (maxConfiguredBitrateBps < SolThermalGovernor.MIN_TEMP_GUARD_BITRATE_BPS && solTempGuardState.active) {
            solTempGuardState = SolThermalGovernor.TempGuardState(lastReleasedElapsedMs = SystemClock.elapsedRealtime())
        }
        val anyCoolNow = stage2ThermalState.anyAutoStage2Active || manualCoolModeEnabled
        val newCeiling = SolThermalGovernor.computeThermalBitrateCeilingBps(
            maxConfiguredBps = maxConfiguredBitrateBps,
            minAbrFloorBps = minAdaptiveBitrateBps,
            native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
            activeNegotiatedFps = activeNegotiatedFps,
            coolModeActive = anyCoolNow,
            tempGuardActive = solTempGuardActive
        )
        activeThermalCeilingBps = newCeiling
        lastAppliedThermalCeilingBps = newCeiling
        activeBitrateBps = SolThermalGovernor.arbitrateEffectiveBitrateBps(
            maxConfiguredBitrateBps,
            abrTargetBitrateBps,
            newCeiling
        )
        val vPipe = videoPipeline
        if (vPipe != null && vPipe.activeSceneMode == "LIVE") {
            vPipe.setBitrateOnFly(activeBitrateBps)
            activeBitrateBps = vPipe.currentBitrateBps
        }
        saveAndPushSettings(activeSettings.copy(targetBitrateKbps = requestedBps / 1000))
    }

    private fun toggleCoolModeLive() {
        val vPipe = videoPipeline ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!shouldAcceptManualCoolModeToggle(nowElapsed, lastManualCoolToggleElapsedMs)) {
            return
        }
        lastManualCoolToggleElapsedMs = nowElapsed

        val currentlyCooling = manualCoolModeEnabled || stage2ThermalState.anyAutoStage2Active
        val newCoolState = !currentlyCooling

        val reportedThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            DiagnosticsLogger.readThermalStatus(this)
        } else 0
        val effectiveThermal = SolThermalGovernor.resolveEffectiveThermalStatus(
            reportedThermal,
            DiagnosticsLogger.lastThermalHeadroom,
            deviceThermalThresholds
        )
        if (SolThermalGovernor.shouldBlockManual30FpsRelease(
                requestingThrottleOff = !newCoolState,
                autoThermalActive = stage2ThermalState.anyAutoStage2Active,
                currentThermalStatus = effectiveThermal
            )
        ) {
            manualCoolModeEnabled = false
            val liveTemp = if (cachedLiveTempC > 1.0f) cachedLiveTempC else DiagnosticsLogger.readBatteryTempC(this)
            val tempTag = if (liveTemp > 1.0f) String.format(Locale.US, " (%.1f°C)", liveTemp) else ""
            Toast.makeText(
                this,
                "Still in Severe warmth$tempTag — holding CFR-Safe Cool Mode until cooled.",
                Toast.LENGTH_SHORT
            ).show()
            pillController?.refreshExpandedControls()
            return
        }

        manualCoolModeEnabled = newCoolState
        if (newCoolState) {
            solTempGuardState = SolThermalGovernor.TempGuardState()
        } else {
            stage2ThermalState = SolThermalGovernor.Stage2ThermalState()
            solTempGuardState = SolThermalGovernor.TempGuardState(lastReleasedElapsedMs = nowElapsed)
        }
        vPipe.thermalThrottle30Fps = newCoolState && activeNegotiatedFps > 30

        val prevCeiling = lastAppliedThermalCeilingBps
        val newCeiling = SolThermalGovernor.computeThermalBitrateCeilingBps(
            maxConfiguredBps = maxConfiguredBitrateBps,
            minAbrFloorBps = minAdaptiveBitrateBps,
            native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
            activeNegotiatedFps = activeNegotiatedFps,
            coolModeActive = newCoolState,
            tempGuardActive = solTempGuardActive && !newCoolState
        )
        activeThermalCeilingBps = newCeiling
        lastAppliedThermalCeilingBps = newCeiling
        if (newCoolState) {
            activeBitrateBps = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                maxConfiguredBitrateBps,
                abrTargetBitrateBps,
                newCeiling
            )
        } else {
            val wasThermalCapped = activeBitrateBps >= (prevCeiling - 100_000)
            if (!activeSettings.adaptiveBitrate || wasThermalCapped) {
                activeBitrateBps = SolThermalGovernor.arbitrateEffectiveBitrateBps(
                    maxConfiguredBitrateBps,
                    abrTargetBitrateBps,
                    newCeiling
                )
            }
        }
        if (vPipe.activeSceneMode == "LIVE") vPipe.setBitrateOnFly(activeBitrateBps)

        val compRatio = when {
            newCoolState && activeNegotiatedFps > 30 -> 65
            newCoolState -> 75
            solTempGuardActive -> 85
            else -> 100
        }
        vPipe.setCompanionBitrateOnFly(max(1_200_000, (maxConfiguredCompanionBps * compRatio) / 100))

        val mbpsTag = String.format(Locale.US, "%.1f", activeBitrateBps / 1_000_000.0)
        if (newCoolState) {
            val modeTag = if (activeNegotiatedFps > 30) "locked 60 FPS CFR • 30 Hz capture • $mbpsTag Mbps" else "$mbpsTag Mbps"
            DiagnosticsLogger.log("THERMAL", "Manual CFR-Safe Cool Mode enabled from floating menu ($modeTag).")
        } else {
            DiagnosticsLogger.log("THERMAL", "Manual Cool Mode disabled from floating menu; restored full ${activeNegotiatedFps} Hz capture & $mbpsTag Mbps.")
        }
        pillController?.refreshExpandedControls()
    }

    // === PER-SESSION & PER-CLIENT GUARDED PRIMARY RTMP CALLBACK HANDLERS ===
    private fun onPrimaryConnectionStarted(sessionGen: Long, sourceClient: RtmpClient?) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) return
    }

    private fun onPrimaryConnectionSuccess(sessionGen: Long, sourceClient: RtmpClient?) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) {
            Thread({ try { sourceClient?.disconnect() } catch (_: Exception) {} }).apply {
                isDaemon = true
                start()
            }
            return
        }
        cachedSps?.let { sps ->
            try {
                sourceClient?.setVideoInfo(
                    ByteBuffer.wrap(sps),
                    cachedPps?.let { ByteBuffer.wrap(it) },
                    cachedVps?.let { ByteBuffer.wrap(it) }
                )
            } catch (_: Exception) {
            }
        }
        firstKeyframeGateEnteredElapsedMs = SystemClock.elapsedRealtime()
        awaitingFirstKeyframeOnPrimary = true
        videoPipeline?.requestSyncFrame()

        audioEngine?.rtmpHandshakeReady = true
        rtmpConnected = true
        rtmpConnectedSinceElapsedMs = SystemClock.elapsedRealtime()
        zeroThroughputStallTicks = 0
        cancelPendingReconnectTimer()
        val serverTag = if (usingBackupUrl) "Backup RTMPS (?backup=1)" else "Primary RTMPS"
        DiagnosticsLogger.log("NETWORK", "Connected to $serverTag ingest. Stream is LIVE.")
        probeIngestTcpRttIfNeeded()
        mainHandler.post {
            pillController?.updateTelemetry()
            notifyDashboardStateChanged()
        }
    }

    private fun onPrimaryNewBitrate(sessionGen: Long, sourceClient: RtmpClient?, bitrate: Long) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) return
        lastCallbackBitrateKbps = (bitrate.coerceAtLeast(0L) / 1000L).toInt()
        lastCallbackBitrateElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun onPrimaryConnectionFailed(sessionGen: Long, sourceClient: RtmpClient?, reason: String) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) return
        scheduleSilentReconnect(reason, sessionGen)
    }

    private fun onPrimaryDisconnect(sessionGen: Long, sourceClient: RtmpClient?) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) return
        rtmpConnected = false
        awaitingFirstKeyframeOnPrimary = false
        rtmpConnectedSinceElapsedMs = 0L
        mainHandler.post {
            pillController?.updateTelemetry()
            notifyDashboardStateChanged()
        }
        scheduleSilentReconnect("Disconnected from server", sessionGen)
    }

    private fun onPrimaryAuthError(sessionGen: Long, sourceClient: RtmpClient?) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) return
        rtmpConnected = false
        awaitingFirstKeyframeOnPrimary = false
        rtmpConnectedSinceElapsedMs = 0L
        DiagnosticsLogger.log("AUTH_ERR", "RTMPS server rejected the Stream Key (Auth Error).")
        mainHandler.post {
            Toast.makeText(this, "Stream Key rejected by server. Check Key Vault.", Toast.LENGTH_LONG).show()
            stopLiveBroadcast("RTMPS Auth Error")
        }
    }

    private fun onPrimaryAuthSuccess(sessionGen: Long) {}

    companion object {
        const val ACTION_START_STREAM = "com.solgaming.solstreamstudio.ACTION_START_STREAM"
        const val ACTION_STOP_STREAM = "com.solgaming.solstreamstudio.ACTION_STOP_STREAM"
        const val ACTION_START_BENCHMARK = "com.solgaming.solstreamstudio.ACTION_START_BENCHMARK"
        const val ACTION_TOGGLE_MIC_MUTE = "com.solgaming.solstreamstudio.ACTION_TOGGLE_MIC_MUTE"
        const val ACTION_TOGGLE_BRB = "com.solgaming.solstreamstudio.ACTION_TOGGLE_BRB"
        const val ACTION_MARK_CLIP = "com.solgaming.solstreamstudio.ACTION_MARK_CLIP"
        const val ACTION_RESTORE_PILL_TOUCH = "com.solgaming.solstreamstudio.ACTION_RESTORE_PILL_TOUCH"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        internal const val FIRST_KEYFRAME_GATE_TIMEOUT_MS = 2_500L
        internal const val HARDWARE_HEALTH_POLL_INTERVAL_MS = 10_000L
        internal const val BYPASS_PD_START_RECHECK_WINDOW_MS = 30_000L
        internal const val MANUAL_COOL_TOGGLE_DEBOUNCE_MS = 400L

        internal const val SOL_TEMP_GUARD_ENTRY_STREAK_TICKS = SolThermalGovernor.ENTRY_STREAK_TICKS
        internal const val SOL_TEMP_GUARD_EXIT_QP_STREAK_TICKS = SolThermalGovernor.EXIT_QP_STREAK_TICKS
        internal const val SOL_TEMP_GUARD_MIN_HOLD_MS = SolThermalGovernor.MIN_HOLD_MS
        internal const val SOL_TEMP_GUARD_MAX_ENTRY_QUEUE_FRAMES = SolThermalGovernor.MAX_ENTRY_QUEUE_FRAMES

        internal data class SolTempGuardState(
            val active: Boolean = false,
            val enteredElapsedMs: Long = 0L,
            val entryStreak: Int = 0,
            val highQpStreak: Int = 0
        )

        val MASTER_BITRATE_LADDER_KBPS = intArrayOf(
            500, 800, 1000, 1500, 2000, 3000, 4500, 6000, 8000, 10000, 12000, 14000,
            16000, 18000, 20000, 24000, 30000, 35000, 40000, 50000, 65000, 80000, 100000
        )
        val COMPANION_BITRATE_STEPS_KBPS = intArrayOf(
            2000, 3000, 4000, 6000, 8000, 10000, 12000, 15000, 18000, 20000
        )
        val SMART_ZOOM_STEPS = listOf(100, 108, 115, 125, 135, 150, 175, 200, 225, 250)
        val VAD_DUCKING_STEPS = listOf(0, 10, 15, 20, 25, 30, 35, 40, 50, 60, 70)
        val MIC_SYNC_DELAY_STEPS = listOf(0, 15, 30, 45, 60, 80, 100, 120, 150, 180, 200)
        val OVERLAY_POSITION_ORDER = listOf("FULL", "TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT")
        val CORNER_POSITION_ORDER = listOf("TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT")
        val PRIVACY_BLUR_ZONES = listOf(
            "TOP_RIGHT", "TOP_RIGHT_SMALL", "TOP_RIGHT_LARGE", "CENTER_BOX",
            "KEYBOARD", "TOP_LEFT", "BOTTOM_LEFT", "BOTTOM_RIGHT"
        )
        val MIC_GAIN_STEPS = intArrayOf(50, 75, 100, 125, 150, 175, 200, 225, 250)
        val GAME_GAIN_STEPS = intArrayOf(0, 25, 50, 75, 100, 125, 150, 175, 200, 225, 250)

        @Volatile var instance: SolStreamService? = null
        @Volatile var onStateChangedListener: (() -> Unit)? = null
        @Volatile var needsProjectionReapproval: Boolean = false
        @Volatile var currentLiveStateLabel: String = "IDLE (Ready)"

        val isBroadcastLive: Boolean
            get() = instance?.broadcastActive == true

        val isBenchmarkRunning: Boolean
            get() = instance?.benchmarkOnlyActive == true

        fun cancelReconnectPromptIfVisible(context: Context) {
            SolServiceNotificationHelper.cancelReconnectNotification(context)
            instance?.let { svc ->
                svc.mainHandler.post { svc.pillController?.dismissKillRecoveryBanner() }
            }
        }

        internal fun shouldAcceptManualCoolModeToggle(
            nowElapsedMs: Long,
            lastToggleElapsedMs: Long,
            debounceMs: Long = MANUAL_COOL_TOGGLE_DEBOUNCE_MS
        ): Boolean {
            if (lastToggleElapsedMs <= 0L) return true
            return (nowElapsedMs - lastToggleElapsedMs) >= debounceMs
        }

        internal fun resolveWeak4gAudioBitrateKbps(
            requestedAudioKbps: Int,
            videoShortSidePx: Int,
            videoBitrateKbps: Int
        ): Int {
            val safeReq = requestedAudioKbps.coerceIn(64, 320)
            if (videoShortSidePx > 480 || videoBitrateKbps >= 1500) return safeReq
            val cap = if (videoBitrateKbps < 1000) 96 else 128
            return min(safeReq, cap)
        }

        internal fun shouldPollFullHardwareHealth(
            lastPollElapsedMs: Long,
            nowElapsedMs: Long,
            intervalMs: Long = HARDWARE_HEALTH_POLL_INTERVAL_MS
        ): Boolean {
            if (lastPollElapsedMs <= 0L) return true
            return (nowElapsedMs - lastPollElapsedMs) >= intervalMs
        }

        internal fun shouldPromoteStartPowerToBypassPd(
            currentStartLabel: String,
            livePowerLabel: String,
            elapsedSinceStartMs: Long
        ): Boolean {
            if (elapsedSinceStartMs !in 0L..BYPASS_PD_START_RECHECK_WINDOW_MS) return false
            if (currentStartLabel == livePowerLabel) return false
            return currentStartLabel == "AC Fast Power" && livePowerLabel == "Bypass Charging (USB-PD)"
        }

        internal fun evaluateSolTempGuardTransition(
            state: SolTempGuardState,
            nowElapsedMs: Long,
            thermalStatus: Int,
            headroomRatio: Float,
            avgQp: Int,
            severeCoolModeActive: Boolean,
            isLiveScene: Boolean,
            activeBitrateBps: Int,
            cushionedCeilingBps: Int,
            sendQueueFrames: Int
        ): SolTempGuardState {
            val res = SolThermalGovernor.evaluateSolTempGuardTransition(
                state = SolThermalGovernor.TempGuardState(
                    active = state.active,
                    enteredElapsedMs = state.enteredElapsedMs,
                    entryStreak = state.entryStreak,
                    highQpStreak = state.highQpStreak
                ),
                nowElapsedMs = nowElapsedMs,
                thermalStatus = thermalStatus,
                headroomRatio = headroomRatio,
                avgQp = avgQp,
                severeCoolModeActive = severeCoolModeActive,
                isLiveScene = isLiveScene,
                activeBitrateBps = activeBitrateBps,
                cushionedCeilingBps = cushionedCeilingBps,
                sendQueueFrames = sendQueueFrames
            )
            return SolTempGuardState(res.active, res.enteredElapsedMs, res.entryStreak, res.highQpStreak)
        }

        internal fun shouldRestoreBitrateOnThermalCeilingRelease(
            adaptiveBitrateEnabled: Boolean,
            activeBitrateBps: Int,
            prevCeilingBps: Int,
            droppedDelta: Long,
            qFrames: Int
        ): Boolean = SolThermalGovernor.shouldRestoreBitrateOnThermalCeilingRelease(
            adaptiveBitrateEnabled, activeBitrateBps, prevCeilingBps, droppedDelta, qFrames
        )

        internal fun computeThermalBitrateCeilingBps(
            maxConfiguredBps: Int,
            minAbrFloorBps: Int,
            native30FloorBps: Int,
            activeNegotiatedFps: Int,
            coolModeActive: Boolean,
            tempGuardActive: Boolean
        ): Int = SolThermalGovernor.computeThermalBitrateCeilingBps(
            maxConfiguredBps, minAbrFloorBps, native30FloorBps, activeNegotiatedFps, coolModeActive, tempGuardActive
        )

        internal fun isOfflineDnsResolveFailure(reason: String): Boolean {
            val low = reason.lowercase(Locale.US)
            return low.contains("unable to resolve host") ||
                low.contains("no address associated with hostname") ||
                low.contains("unknownhost") ||
                low.contains("network is unreachable")
        }

        internal fun shouldSwitchToYoutubeBackup(
            immediateHandover: Boolean,
            reason: String,
            nonDnsReconnectCount: Int,
            hasBackupUrl: Boolean,
            alreadyUsingBackup: Boolean
        ): Boolean {
            if (immediateHandover || !hasBackupUrl || alreadyUsingBackup) return false
            if (isOfflineDnsResolveFailure(reason)) return false
            return nonDnsReconnectCount >= 2
        }

        internal fun shouldReleaseFirstKeyframeGate(isKeyFrame: Boolean, elapsedWaitingMs: Long): Boolean =
            isKeyFrame || elapsedWaitingMs >= FIRST_KEYFRAME_GATE_TIMEOUT_MS

        internal fun isKeyFrameByFlagOrNal(buf: ByteBuffer, info: MediaCodec.BufferInfo, codec: VideoCodec): Boolean {
            if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) return true
            if (codec != VideoCodec.H264 && codec != VideoCodec.H265) return false
            return try {
                val start = info.offset.coerceAtLeast(0)
                val end = min(buf.limit(), start + min(info.size.coerceAtLeast(0), 256))
                var i = start
                while (i + 3 < end) {
                    if (buf.get(i).toInt() == 0 && buf.get(i + 1).toInt() == 0) {
                        val nalIdx = when {
                            buf.get(i + 2).toInt() == 1 -> i + 3
                            i + 4 < end && buf.get(i + 2).toInt() == 0 && buf.get(i + 3).toInt() == 1 -> i + 4
                            else -> -1
                        }
                        if (nalIdx in start until end) {
                            val header = buf.get(nalIdx).toInt() and 0xFF
                            if (codec == VideoCodec.H264 && (header and 0x1F) == 5) return true
                            if (codec == VideoCodec.H265 && ((header shr 1) and 0x3F) in 19..21) return true
                            i = nalIdx + 1
                            continue
                        }
                    }
                    i++
                }
                false
            } catch (_: Exception) {
                false
            }
        }

        internal fun formatInitializingDimensions(width: Int, height: Int, isVertical: Boolean): String {
            val longSide = max(width, height)
            val shortSide = min(width, height)
            return if (isVertical) "${shortSide}x${longSide}" else "${longSide}x${shortSide}"
        }

        internal fun shouldBlockManual30FpsRelease(
            requestingThrottleOff: Boolean,
            autoThermalActive: Boolean,
            currentThermalStatus: Int
        ): Boolean = SolThermalGovernor.shouldBlockManual30FpsRelease(
            requestingThrottleOff, autoThermalActive, currentThermalStatus
        )

        internal fun formatCompactCornerShortTag(corner: String): String = when (corner.trim().uppercase(Locale.US)) {
            "TOP_LEFT" -> "TL"
            "BOTTOM_LEFT" -> "BL"
            "BOTTOM_RIGHT" -> "BR"
            else -> "TR"
        }

        internal fun formatCompactShortsAnchorTag(anchor: String): String =
            if (anchor.trim().equals("ABOVE_CHAT", ignoreCase = true)) "Pos:ABOVE" else "Pos:CENTER"

        internal fun formatCompactShortsMinimapLoupeTag(loupe: String, suppressedByShield: Boolean = false): String {
            val norm = loupe.trim().uppercase(Locale.US)
            if (norm == "OFF") return "MapL:OFF"
            if (suppressedByShield) return "MapL:SHIELD"
            return if (norm == "TOP_LEFT") "MapL:TL" else "MapL:TR"
        }

        internal fun formatCompactShortsScoreLoupeTag(loupe: String): String = when (loupe.trim().uppercase(Locale.US)) {
            "TOP_LEFT_FEED" -> "FeedL:TL+K"
            "TOP_LEFT" -> "FeedL:TL"
            "TOP_CENTER" -> "FeedL:TC"
            else -> "FeedL:OFF"
        }

        internal fun buildActiveOverlaysSummary(s: StreamSettings): String {
            val parts = mutableListOf<String>()
            if (s.hudTelemetryEnabled) parts.add("SolHUD (${formatCompactCornerShortTag(s.hudTelemetryCorner)})")
            if (s.qrOverlayEnabled && s.qrOverlayText.isNotBlank()) parts.add("QR (${formatCompactCornerShortTag(s.qrOverlayCorner)})")
            if (s.pngTuberEnabled) parts.add("PNGTuber (${formatCompactCornerShortTag(s.pngTuberCorner)})")
            if (s.overlayImageEnabled) parts.add(formatCompactOverlayPositionTag(true, s.overlayPosition))
            if (s.liveBannerEnabled && s.liveBannerText.isNotBlank()) parts.add("Banner (${s.liveBannerPosition})")
            if (s.minimapShieldEnabled) parts.add("MapBlur (${s.minimapShieldCorner})")
            if (s.isVertical) {
                val mapSuppressed = SolVideoPipeline.isMinimapLoupeSuppressedByShield(
                    s.shortsMinimapLoupe, s.minimapShieldEnabled, s.minimapShieldCorner
                )
                if (s.shortsMinimapLoupe != "OFF" && !mapSuppressed) {
                    parts.add("MapLoupe (${formatCompactCornerShortTag(s.shortsMinimapLoupe)})")
                }
                if (s.shortsScoreLoupe != "OFF") {
                    val scoreTag = when (s.shortsScoreLoupe.uppercase(Locale.US)) {
                        "TOP_LEFT_FEED" -> "TL+Feed"
                        "TOP_CENTER" -> "TC"
                        else -> "TL"
                    }
                    parts.add("ScoreLoupe ($scoreTag)")
                }
                if (s.shortsHeaderLayout) parts.add("ShortsHeader")
            }
            return if (parts.isEmpty()) "None" else parts.joinToString(" + ")
        }

        internal fun saveReportToLocalArchive(context: Context, header: String, body: String) =
            SolSessionReportManager.saveReport(context, header, body)

        internal fun loadLocalReportArchive(context: Context): List<Pair<String, String>> =
            SolSessionReportManager.loadReportPairs(context)

        internal fun clearLocalReportArchive(context: Context) =
            SolSessionReportManager.clearReports(context)

        internal fun resolveAdaptiveRtmpChunkSize(isWifiOrEthernet: Boolean, endpointUrl: String): Int {
            if (!isWifiOrEthernet) return 4096
            val lower = endpointUrl.lowercase(Locale.US)
            val isMajorIngest = lower.contains("youtube.com") ||
                lower.contains("twitch.tv") ||
                lower.contains("live-video.net") ||
                lower.contains("kick.com")
            return if (isMajorIngest) 65535 else 4096
        }

        internal fun formatCompactOverlayPositionTag(enabled: Boolean, position: String): String {
            if (!enabled) return "Logo:OFF"
            return when (position.uppercase(Locale.US)) {
                "TOP_LEFT" -> "Logo:TL"
                "TOP_RIGHT" -> "Logo:TR"
                "BOTTOM_LEFT" -> "Logo:BL"
                "BOTTOM_RIGHT" -> "Logo:BR"
                else -> "Logo:FULL"
            }
        }

        internal fun convertRttMicrosToMs(rawRttUs: Long): Long {
            if (rawRttUs <= 0L) return -1L
            return max(1L, (rawRttUs + 500L) / 1000L)
        }

        internal fun shouldAcceptConnectionCallback(
            isBroadcastActive: Boolean,
            callbackGen: Long,
            currentGen: Long,
            isTargetStopped: Boolean = false
        ): Boolean = isBroadcastActive && !isTargetStopped && callbackGen == currentGen

        internal fun isQueueCalmForAbrRecovery(qFrames: Int, qBytes: Long, droppedDelta: Int): Boolean {
            if (droppedDelta != 0) return false
            val hasValidMetric = (qFrames >= 0) || (qBytes >= 0L)
            if (!hasValidMetric) return false
            val framesOk = (qFrames < 0) || (qFrames <= 5)
            val bytesOk = (qBytes < 0L) || (qBytes in 0L..180_000L)
            return framesOk && bytesOk
        }

        fun isAccessibilityEnabled(context: Context): Boolean {
            return try {
                val expected = ComponentName(context, SolStreamService::class.java)
                val enabledServices = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabledServices.split(':').any {
                    ComponentName.unflattenFromString(it.trim()) == expected
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}

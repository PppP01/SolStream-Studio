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
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import com.solgaming.solstreamstudio.squad.SolSquadPrefs
import com.solgaming.solstreamstudio.squad.SolSquadVoiceEngine
import com.solgaming.solstreamstudio.squad.SquadVoiceConfig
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
import kotlin.math.abs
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

    @Volatile private var videoPipeline: SolVideoPipeline? = null
    @Volatile private var audioEngine: SolDualAudioEngine? = null
    @Volatile private var squadVoiceEngine: SolSquadVoiceEngine? = null
    @Volatile private var squadVoiceOnlyActive: Boolean = false
    private val squadVoiceOnlyStarting = AtomicBoolean(false)

    @Volatile private var mediaProjection: MediaProjection? = null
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

    // Process CPU & RAM Telemetry (tracked strictly separately from Android Thermal Pressure)
    private var prevProcessCpuTimeMs: Long = 0L
    private var prevProcessSampleWallMs: Long = 0L
    @Volatile private var lastAppCpuPercent: Int = 4
    @Volatile private var peakAppCpuPercent: Int = 4
    private var appCpuSamplesSum: Long = 0L
    private var appCpuSamplesCount: Long = 0L

    // Thermal stages: Stage 1 SolTempGuard™ (-15% QP-saturated with 6s dwell & 90s hold) + Stage 2 CFR-Safe Cool Mode (-35% + 30 Hz capture)
    private var userManuallyOverrodeSharp = false
    private var manualCoolModeEnabled = false
    private var autoThermalCoolModeActive = false
    private var autoThermalNative30BitrateTrimActive = false
    private var solTempGuardState = SolTempGuardState()
    private val solTempGuardActive: Boolean
        get() = solTempGuardState.active
    private var severeThermalEnteredElapsedMs = 0L
    private var stickySevereOverrideUntilElapsedMs = 0L

    // Preserves manual mic mute state across BRB / STARTING_SOON scene transitions
    private var micWasMutedBeforeSceneSwitch = false

    // Dual-Layer Keyboard Privacy Blur states (Auto IME detector + Manual 1-tap override)
    @Volatile private var imeKeyboardVisible = false
    @Volatile private var manualKeyboardBlurOverride = false

    @Volatile private var reconnectCount = 0
    @Volatile private var serverFailureReconnectCount = 0
    private var maxConfiguredBitrateBps = 20_000_000
    private var maxConfiguredCompanionBps = 8_000_000
    private var minAdaptiveBitrateBps = 6_000_000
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
    private var lastOverlayMicSwitchMs = 0L
    @Volatile private var lastClipMarkElapsedMs = 0L

    private var thermalListenerObj: Any? = null

    private val healthTickRunnable = object : Runnable {
        override fun run() {
            if (!broadcastActive && !benchmarkOnlyActive) return
            runHealthAndRecoveryTick()
            mainHandler.postDelayed(this, 2000L)
        }
    }

    /**
     * Per-session primary RTMP callback wrapper holding a direct reference to the exact
     * RtmpClient instance it was created for (clientRef), so a delayed callback from a stopped
     * or replaced client can only disconnect its own old socket and never the active client.
     */
    private class PrimaryRtmpCallback(
        private val sessionGen: Long,
        private val service: SolStreamService
    ) : ConnectChecker {
        @Volatile var clientRef: RtmpClient? = null

        override fun onConnectionStarted(url: String) {
            service.onPrimaryConnectionStarted(sessionGen, clientRef)
        }

        override fun onConnectionSuccess() {
            service.onPrimaryConnectionSuccess(sessionGen, clientRef)
        }

        override fun onNewBitrate(bitrate: Long) {
            service.onPrimaryNewBitrate(sessionGen, clientRef, bitrate)
        }

        override fun onConnectionFailed(reason: String) {
            service.onPrimaryConnectionFailed(sessionGen, clientRef, reason)
        }

        override fun onDisconnect() {
            service.onPrimaryDisconnect(sessionGen, clientRef)
        }

        override fun onAuthError() {
            service.onPrimaryAuthError(sessionGen, clientRef)
        }

        override fun onAuthSuccess() {
            service.onPrimaryAuthSuccess(sessionGen)
        }
    }

    private val pillActions = object : PillActions {
        override fun getSnapshot(): PillTelemetrySnapshot = buildPillSnapshot()
        override fun onLiveStateLabelChanged(label: String) {
            currentLiveStateLabel = label
        }
        override fun onImeKeyboardVisibilityChanged(visible: Boolean) {
            imeKeyboardVisible = visible
            updateEffectiveKeyboardBlurState()
        }
        override fun onToggleMicMute() = toggleMicMuteLive()
        override fun onToggleGameMute() = toggleGameAudioMuteLive()
        override fun onCycleScene() = cycleSceneLive()
        override fun onMarkClip() = saveClipMarkerLive("In-Game ★ Clip")
        override fun onCycleVoiceGender() = cycleVoiceGenderLive()
        override fun onCycleVoicePreset() = cycleVoicePresetLive()
        override fun onCycleNsMode() = cycleNsModeLive()
        override fun onCycleRnnoiseLevel() = cycleRnnoiseLive()
        override fun onCycleHpf() = cycleHpfLive()
        override fun onToggleVoiceEq() = toggleVoiceEqLive()
        override fun onToggleDeEsser() = toggleDeEsserLive()
        override fun onToggleVelvet() = toggleVelvetLive()
        override fun onToggleSlowAgc() = toggleSlowAgcLive()
        override fun onStepMicBoost(deltaPct: Int) = stepMicBoostLive(deltaPct)
        override fun onStepGameMix(deltaPct: Int) = stepGameMixLive(deltaPct)
        override fun onToggleGameCinemaWide() = toggleGameCinemaWideLive()
        override fun onToggleGameSubPunch() = toggleGameSubPunchLive()
        override fun onToggleGameFootstep() = toggleGameFootstepLive()
        override fun onToggleGameBlastTamer() = toggleGameBlastTamerLive()
        override fun onCycleDucking() = cycleDuckingLive()
        override fun onCycleMicHardware() = cycleMicHardwareLive()
        override fun onCycleUpscaler() = cycleUpscalerLive()
        override fun onCycleFramingMode() = cycleFramingModeLive()
        override fun onCycleSmartZoom() = cycleSmartZoomLive()
        override fun onToggleCinematicFilmic() = cycleCinemaGradeLive()
        override fun onToggleAmoledVivid() = toggleAmoledVividLive()
        override fun onToggleShadowBoost() = toggleShadowBoostLive()
        override fun onCycleColorTemp() = cycleColorTempLive()
        override fun onToggleLandscapeFlip() = toggleLandscapeFlipLive()
        override fun onToggleGpuSharpen() = toggleGpuSharpenLive()
        override fun onCycleOverlayPosition() = cycleOverlayPositionLive()
        override fun onToggleLiveBanner() = toggleLiveBannerLive()
        override fun onTriggerCleanScreenshot() = triggerCleanScreenshotLive()
        override fun onToggleHudTelemetry() = toggleHudTelemetryLive()
        override fun onToggleQrOverlay() = toggleQrOverlayLive()
        override fun onTogglePngTuber() = togglePngTuberLive()
        override fun onToggleMinimapShield() = toggleMinimapShieldLive()
        override fun onToggleManualKeyboardBlur() = toggleManualKeyboardBlurLive()
        override fun onCycleShortsAnchor() = cycleShortsAnchorLive()
        override fun onCycleShortsMinimapLoupe() = cycleShortsMinimapLoupeLive()
        override fun onCycleShortsScoreLoupe() = cycleShortsScoreLoupeLive()
        override fun onToggleShortsHeaderLayout() = toggleShortsHeaderLayoutLive()
        override fun onToggleLoupesPaused() = toggleLoupesPausedLive()
        override fun onStepLiveBitrate(dir: Int) = stepLiveBitrate(dir)
        override fun onToggleAbr() = toggleAbrLive()
        override fun onToggleThermal30FpsSaver() = toggleCoolModeLive()
        override fun onStopConfirmed() = stopLiveBroadcast("Stopped from floating menu")
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticsLogger.installPrivacySafeCrashHandler(applicationContext)
        instance = this
        activeSettings = KeystoreVault.loadSettings(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureNotificationChannel()
        if (!broadcastActive && !benchmarkOnlyActive && !squadVoiceOnlyActive) {
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID)
            } catch (_: Exception) {
            }
        }
        registerThermalStatusListenerIfSupported()
        notifyDashboardStateChanged()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        notifyDashboardStateChanged()
        // Wait 700ms so the Accessibility overlay token settles before checking for an unexpected OS kill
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
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startLiveBroadcast(resultCode, resultData)
                } else {
                    satisfyForegroundContractAndStopIfIdle("Screen capture permission was not granted.")
                }
            }
            ACTION_START_BENCHMARK -> startPassiveCompetitorBenchmark()
            ACTION_STOP_STREAM -> {
                if (squadVoiceOnlyActive && !broadcastActive) {
                    leaveSquadRoom(stopVoiceOnlyIfIdle = true)
                } else {
                    stopLiveBroadcast("Stopped by user")
                }
            }
            ACTION_TOGGLE_MIC_MUTE -> toggleMicMuteLive()
            ACTION_TOGGLE_BRB -> cycleSceneLive()
            ACTION_MARK_CLIP -> saveClipMarkerLive("Notification ★ Clip")
            ACTION_START_SQUAD_VOICE_ONLY -> startSquadVoiceOnlyInternal(SolSquadPrefs.load(this))
            ACTION_STOP_SQUAD_VOICE_ONLY -> leaveSquadRoom(stopVoiceOnlyIfIdle = true)
            ACTION_TOGGLE_SQUAD_FRIENDS_MUTE -> toggleSquadFriendsMuteLive()
        }
        return START_NOT_STICKY
    }

    /**
     * Mandatory Android 15 / 16 / 17 (API 35+) Foreground Service timeout handler:
     * Saves the Session Report and stops the service cleanly so Google Play Vitals never flags an ANR.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagnosticsLogger.log(
            "FGS_TIMEOUT",
            "Android OS signaled foreground service time limit (type=$fgsType); stopping stream safely."
        )
        if (squadVoiceOnlyActive && !broadcastActive) {
            leaveSquadRoom(stopVoiceOnlyIfIdle = true)
        }
        stopLiveBroadcast("Android OS Foreground Service Timeout")
        stopSelf(startId)
    }

    private fun satisfyForegroundContractAndStopIfIdle(logMsg: String) {
        broadcastStarting.set(false)
        squadVoiceOnlyStarting.set(false)
        CodecCapabilityProbe.isBroadcastStartingOrLive = false
        DiagnosticsLogger.log("START_ABORT", logMsg)
        if (!broadcastActive && !benchmarkOnlyActive && !squadVoiceOnlyActive) {
            try {
                startForeground(NOTIF_ID, buildStreamNotification("SolStream Studio Ready"))
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
        }
        notifyDashboardStateChanged()
    }

    override fun onDestroy() {
        unregisterThermalStatusListenerIfSupported()
        cancelPendingReconnectTimer()
        cancelReconnectNotification()
        pillController?.dismissKillRecoveryBanner()
        leaveSquadRoom(stopVoiceOnlyIfIdle = true)
        stopLiveBroadcast("Service destroyed")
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

    // === PRIVATE-SQUAD VOICE ROOM ENGINE CONTROLS (HOST LIVE + ANDROID VOICE-ONLY MODE) ===

    private fun createConfiguredSquadEngine(): SolSquadVoiceEngine {
        return SolSquadVoiceEngine(applicationContext).apply {
            onStateChanged = {
                mainHandler.post {
                    if (squadVoiceOnlyActive && !broadcastActive) {
                        updateVoiceOnlyNotification()
                    }
                    pillController?.refreshExpandedControls()
                    pillController?.updateTelemetry()
                    notifyDashboardStateChanged()
                }
            }
        }
    }

    /**
     * Joins a Squad voice room during an active live broadcast (attaches directly to live [audioEngine]).
     * Never opens a second mic or switches Bluetooth out of HD A2DP stereo.
     */
    fun joinSquadRoomLive(config: SquadVoiceConfig): Boolean {
        val clean = SolSquadPrefs.save(this, config)
        if (!clean.isConfigured) {
            Toast.makeText(this, "Enter your Agora Testing Mode App ID and Room Code first.", Toast.LENGTH_LONG).show()
            return false
        }
        val aEng = audioEngine
        if (!broadcastActive || aEng == null) {
            startSquadVoiceOnlyInternal(clean)
            return true
        }
        val prev = squadVoiceEngine
        if (prev != null && prev.isActive) {
            aEng.squadVoiceEngine = null
            prev.leaveRoom()
        }
        val eng = createConfiguredSquadEngine()
        val ok = eng.joinRoom(clean, useVoiceCommPlayback = false)
        if (ok) {
            squadVoiceEngine = eng
            aEng.squadVoiceEngine = eng
            notifyDashboardStateChanged()
            pillController?.refreshExpandedControls()
            Toast.makeText(this, "🎧 Joined Squad Room '${clean.roomName}'!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Could not join Squad Room (${eng.statusText}).", Toast.LENGTH_LONG).show()
        }
        return ok
    }

    /**
     * Lightweight Voice-Only Mode for Android friends (or lobby chat before going live):
     * Uses FOREGROUND_SERVICE_TYPE_MICROPHONE only (zero screen capture, zero Accessibility required,
     * zero RTMP upload), cleans mic via SolLuxe™ 3.0 Pure + Native C RNNoise, and automatically enables
     * Android Hardware AEC + speakerphone routing when no earphones are plugged in.
     */
    private fun startSquadVoiceOnlyInternal(config: SquadVoiceConfig) {
        val clean = SolSquadPrefs.save(this, config)
        if (broadcastActive) {
            joinSquadRoomLive(clean)
            return
        }
        if (benchmarkOnlyActive) {
            satisfyForegroundContractAndStopIfIdle("Squad Voice-Only aborted: Competitor Benchmark is active.")
            Toast.makeText(this, "Stop Benchmark mode first before joining Squad Voice-Only.", Toast.LENGTH_LONG).show()
            return
        }
        if (squadVoiceOnlyActive || !squadVoiceOnlyStarting.compareAndSet(false, true)) {
            return
        }
        if (!clean.isConfigured) {
            satisfyForegroundContractAndStopIfIdle("Squad Voice-Only aborted: App ID or Room Name missing.")
            Toast.makeText(this, "Paste your free Agora Testing Mode App ID and Room Code first.", Toast.LENGTH_LONG).show()
            return
        }
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            satisfyForegroundContractAndStopIfIdle("Squad Voice-Only aborted: Microphone permission missing.")
            Toast.makeText(this, "Grant Microphone permission in Card 1 first.", Toast.LENGTH_LONG).show()
            return
        }

        // Promote Foreground Service synchronously on Main Thread (microphone type only)
        val notif = buildVoiceOnlyNotification("Connecting to Squad room '${clean.roomName}'...")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            squadVoiceOnlyStarting.set(false)
            DiagnosticsLogger.log("SQUAD_ERR", "Voice-Only foreground promotion failed (${e.javaClass.simpleName}).")
            Toast.makeText(this, "Could not start Squad Voice service (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }

        val pendingLatch = activeTeardownLatch
        Thread({
            var createdAudio: SolDualAudioEngine? = null
            var createdSquad: SolSquadVoiceEngine? = null
            try {
                if (pendingLatch != null && pendingLatch.count > 0L) {
                    try { pendingLatch.await(4000L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                }
                activeSettings = KeystoreVault.loadSettings(this@SolStreamService)
                val useSpeakerAec = clean.voiceOnlySpeakerAec && !SolDualAudioEngine.hasHeadphonesConnected(this@SolStreamService)

                val sq = createConfiguredSquadEngine()
                createdSquad = sq
                if (!sq.joinRoom(clean, useVoiceCommPlayback = useSpeakerAec)) {
                    throw IllegalStateException(sq.statusText)
                }

                val aEng = SolDualAudioEngine(this@SolStreamService).apply {
                    squadVoiceEngine = sq
                    onFatalAudioError = { errMsg ->
                        mainHandler.post {
                            if (squadVoiceOnlyActive && !broadcastActive) {
                                Toast.makeText(this@SolStreamService, "Squad mic error: $errMsg", Toast.LENGTH_LONG).show()
                                leaveSquadRoom(stopVoiceOnlyIfIdle = true)
                            }
                        }
                    }
                }
                createdAudio = aEng

                val ok = aEng.startStreamingAudio(
                    settings = activeSettings,
                    mediaProjection = null,
                    originTimeUs = System.nanoTime() / 1000L,
                    onStatusChanged = { mainHandler.post { notifyDashboardStateChanged() } },
                    voiceOnly = true
                )
                if (!ok) {
                    throw IllegalStateException("Microphone initialization failed")
                }

                mainHandler.post {
                    audioEngine = aEng
                    squadVoiceEngine = sq
                    squadVoiceOnlyActive = true
                    currentLiveStateLabel = "SQUAD VOICE-ONLY (${clean.roomName})"
                    updateVoiceOnlyNotification()
                    notifyDashboardStateChanged()
                    val modeHint = if (useSpeakerAec) "Speakerphone AEC" else "HD Stereo Earphones"
                    Toast.makeText(
                        this@SolStreamService,
                        "🎧 Joined '${clean.roomName}' in Voice-Only Mode ($modeHint)!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (t: Throwable) {
                try { createdAudio?.squadVoiceEngine = null } catch (_: Exception) {}
                try { createdAudio?.stopStreamingAudio() } catch (_: Exception) {}
                try { createdSquad?.leaveRoom() } catch (_: Exception) {}
                DiagnosticsLogger.log("SQUAD_ERR", "Voice-Only startup failed (${t.message ?: t.javaClass.simpleName}).")
                mainHandler.post {
                    if (!broadcastActive && !benchmarkOnlyActive && !squadVoiceOnlyActive) {
                        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
                        Toast.makeText(
                            this@SolStreamService,
                            "Could not join Squad Voice: ${t.message ?: t.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                        notifyDashboardStateChanged()
                    }
                }
            } finally {
                squadVoiceOnlyStarting.set(false)
            }
        }, "SolSquadVoiceOnlyStart").apply {
            isDaemon = true
            start()
        }
    }

    fun leaveSquadRoom(stopVoiceOnlyIfIdle: Boolean = true) {
        val aEng = audioEngine
        val sq = squadVoiceEngine
        aEng?.squadVoiceEngine = null
        squadVoiceEngine = null
        sq?.leaveRoom()

        if (stopVoiceOnlyIfIdle && squadVoiceOnlyActive && !broadcastActive) {
            squadVoiceOnlyActive = false
            val voiceAudioToStop = audioEngine
            audioEngine = null
            currentLiveStateLabel = "IDLE (Ready)"

            val latch = CountDownLatch(1)
            activeTeardownLatch = latch
            Thread({
                try {
                    voiceAudioToStop?.stopStreamingAudio()
                } catch (_: Exception) {
                } finally {
                    latch.countDown()
                }
            }, "SolSquadVoiceOnlyStop").apply {
                isDaemon = true
                start()
            }

            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            if (!isAccessibilityEnabled(this)) {
                try { stopSelf() } catch (_: Exception) {}
            }
        }
        mainHandler.post {
            pillController?.refreshExpandedControls()
            pillController?.updateTelemetry()
            notifyDashboardStateChanged()
        }
    }

    fun toggleSquadFriendsMuteLive() {
        val sq = squadVoiceEngine ?: return
        if (!sq.isActive) return
        val muted = sq.toggleFriendsMute()
        if (squadVoiceOnlyActive && !broadcastActive) {
            updateVoiceOnlyNotification()
        }
        mainHandler.post {
            pillController?.refreshExpandedControls()
            notifyDashboardStateChanged()
            Toast.makeText(
                this,
                if (muted) "🔇 Squad Friends Muted" else "🎧 Squad Friends Unmuted",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun updateSquadFriendsMixLive(percent: Int) {
        val clamped = percent.coerceIn(0, 200)
        val cur = SolSquadPrefs.load(this)
        SolSquadPrefs.save(this, cur.copy(friendsMixPercent = clamped))
        squadVoiceEngine?.updateFriendsMixPercent(clamped)
        mainHandler.post {
            pillController?.refreshExpandedControls()
            notifyDashboardStateChanged()
        }
    }

    private fun updateVoiceOnlyNotification() {
        if (!squadVoiceOnlyActive || broadcastActive) return
        val sq = squadVoiceEngine
        val room = sq?.activeRoomName?.ifBlank { SolSquadPrefs.load(this).roomName } ?: "Squad"
        val micMuted = audioEngine?.micDsp?.streamMicMuted == true
        val friendsMuted = sq?.friendsMuted == true
        val remoteCount = sq?.remoteParticipantCount ?: 0
        val statusBits = buildList {
            add("Room: $room ($remoteCount friend${if (remoteCount == 1) "" else "s"})")
            if (micMuted) add("Mic Muted")
            if (friendsMuted) add("Friends Muted")
        }.joinToString(" • ")
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildVoiceOnlyNotification(statusBits))
        } catch (_: Exception) {
        }
    }

    private fun buildVoiceOnlyNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 10, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteMicPending = PendingIntent.getService(
            this, 31,
            Intent(this, SolStreamService::class.java).apply { action = ACTION_TOGGLE_MIC_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val muteFriendsPending = PendingIntent.getService(
            this, 32,
            Intent(this, SolStreamService::class.java).apply { action = ACTION_TOGGLE_SQUAD_FRIENDS_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val leavePending = PendingIntent.getService(
            this, 33,
            Intent(this, SolStreamService::class.java).apply { action = ACTION_STOP_SQUAD_VOICE_ONLY },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentTitle("SolStream Squad • Voice-Only")
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Mute Mic", muteMicPending).build())
            .addAction(Notification.Action.Builder(null, "Mute Squad", muteFriendsPending).build())
            .addAction(Notification.Action.Builder(null, "Leave Room", leavePending).build())
            .build()
    }

    /**
     * Archives any unfinished OS-killed 60s checkpoint (including its exact Android 11+
     * ApplicationExitInfo kill verdict) into Past History before a new or reconnected session starts,
     * so neither the killed stream's diagnosis nor the new stream's report is ever lost.
     */
    private fun archiveUnfinishedCheckpointIfPresent() {
        if (!DiagnosticsLogger.hasUnfinishedLiveCheckpoint(this)) return
        val recoveredBody = DiagnosticsLogger.getRecoveredLiveCheckpointReport(this)
        val recoveredLabel = DiagnosticsLogger.getRecoveredLiveCheckpointSummaryLabel(this)
            ?: "SolStream (OS-Killed Recovery)"
        if (!recoveredBody.isNullOrBlank()) {
            saveReportToLocalArchive(
                context = this,
                header = "⚠️ $recoveredLabel",
                body = recoveredBody
            )
        }
        DiagnosticsLogger.clearLiveCheckpoint(this)
    }

    // === OVER-GAME OS-KILL & SINGLE-APP CAPTURE RECOVERY PROMPT + BAL-SAFE NOTIFICATION ===

    private fun maybeShowKillRecoveryPrompt() {
        if (broadcastActive || benchmarkOnlyActive || broadcastStarting.get() || squadVoiceOnlyActive) return
        if (!DiagnosticsLogger.hasFreshUnfinishedLiveCheckpoint(this)) return

        val recoveredReport = DiagnosticsLogger.getRecoveredLiveCheckpointReport(this).orEmpty()
        if (recoveredReport.contains("Passive Thermal & Memory Profiler", ignoreCase = true)) {
            return
        }

        val savedSettings = KeystoreVault.loadSettings(this)
        if (KeystoreVault.buildActivePrimaryEndpoint(this, savedSettings).isNullOrBlank()) {
            return
        }

        val hint = DiagnosticsLogger.readShortOsKillBannerHint(this)
        postReconnectFallbackNotification(hint)

        val ctrl = ensurePillController() ?: return
        ctrl.showKillRecoveryBanner(
            killReasonHint = hint,
            onReconnectYes = { launchCaptureResumeOverGame(hint) },
            onDismiss = {
                cancelReconnectNotification()
                if (!broadcastActive && !benchmarkOnlyActive) {
                    detachFloatingOverlayPill()
                }
            }
        )
    }

    /**
     * Invoked STRICTLY AFTER stopLiveBroadcast() completes when MediaProjection.Callback.onStop()
     * ends a live stream (e.g., CODM closed/crashed in Single-App mode or phone locked).
     * Always posts the BAL-safe Reconnect Notification; attaches the floating over-game banner
     * only when the screen is interactive so locked-screen events wait cleanly for unlock.
     */
    private fun showProjectionStoppedReconnectPrompt(
        reasonHint: String,
        attachOverlayBanner: Boolean
    ) {
        if (broadcastActive || benchmarkOnlyActive || broadcastStarting.get()) return
        val savedSettings = KeystoreVault.loadSettings(this)
        if (KeystoreVault.buildActivePrimaryEndpoint(this, savedSettings).isNullOrBlank()) {
            return
        }
        postReconnectFallbackNotification(
            killHint = reasonHint,
            customTitle = "Screen capture stopped ($reasonHint)"
        )
        if (!attachOverlayBanner) return

        val ctrl = ensurePillController() ?: return
        ctrl.showKillRecoveryBanner(
            killReasonHint = reasonHint,
            onReconnectYes = { launchCaptureResumeOverGame(reasonHint) },
            onDismiss = {
                cancelReconnectNotification()
                if (!broadcastActive && !benchmarkOnlyActive) {
                    detachFloatingOverlayPill()
                }
            }
        )
    }

    private fun launchCaptureResumeOverGame(killHint: String?) {
        val resumeIntent = Intent(this, CaptureResumeActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }
        try {
            startActivity(resumeIntent)
        } catch (e: Exception) {
            // Strict OEM Android 15-17 BAL fallback: heads-up notification is always BAL-exempt
            DiagnosticsLogger.log(
                "RECONNECT_BAL",
                "Direct overlay activity launch blocked (${e.javaClass.simpleName}); showing 1-tap reconnect notification."
            )
            postReconnectFallbackNotification(killHint)
            Toast.makeText(
                this,
                "Tap the SolStream Reconnect notification at the top to resume live!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun postReconnectFallbackNotification(
        killHint: String?,
        customTitle: String? = null
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        try {
            val resumeIntent = Intent(this, CaptureResumeActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            val pending = PendingIntent.getActivity(
                this,
                21,
                resumeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, RECONNECT_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val hintSuffix = if (!killHint.isNullOrBlank()) " ($killHint)" else ""
            val title = customTitle ?: "Android closed SolStream$hintSuffix"
            val notif = builder
                .setSmallIcon(R.drawable.ic_stat_stream)
                .setContentTitle(title)
                .setContentText("Tap here to reconnect your live stream over the game.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(RECONNECT_NOTIF_ID, notif)
        } catch (_: Exception) {
        }
    }

    private fun cancelReconnectNotification() {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(RECONNECT_NOTIF_ID)
        } catch (_: Exception) {
        }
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
                if (status >= PowerManager.THERMAL_STATUS_LIGHT) {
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

    private fun startPassiveCompetitorBenchmark() {
        if (broadcastActive || benchmarkOnlyActive || broadcastStarting.get()) return
        if (squadVoiceOnlyActive) {
            leaveSquadRoom(stopVoiceOnlyIfIdle = true)
        }
        cancelReconnectNotification()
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

        activeSettings = KeystoreVault.loadSettings(this)
        val notif = buildStreamNotification("Competitor App Thermal & RAM Benchmark Active")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            DiagnosticsLogger.log("BENCH_ERR", "Benchmark foreground service blocked (${e.javaClass.simpleName}).")
            Toast.makeText(this, "Could not start Benchmark service (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }

        benchmarkOnlyActive = true
        needsProjectionReapproval = false
        currentLiveStateLabel = "BENCHMARK ACTIVE (Profiling Thermal & RAM)"
        userManuallyOverrodeSharp = false
        manualCoolModeEnabled = false
        autoThermalCoolModeActive = false
        autoThermalNative30BitrateTrimActive = false
        solTempGuardState = SolTempGuardState()
        severeThermalEnteredElapsedMs = 0L
        stickySevereOverrideUntilElapsedMs = 0L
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

        archiveUnfinishedCheckpointIfPresent()
        DiagnosticsLogger.startNewSession(
            this,
            "Competitor App Benchmark",
            "Passive Thermal & Memory Profiler (Zero Encoding)"
        )
        refreshCachedHardwareSnapshot()
        attachFloatingOverlayPill()
        mainHandler.removeCallbacks(healthTickRunnable)
        mainHandler.post(healthTickRunnable)
        notifyDashboardStateChanged()
        Toast.makeText(
            this,
            "Benchmark active! Open your other stream app & play for 15m, then tap Stop.",
            Toast.LENGTH_LONG
        ).show()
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

    /**
     * Builds a fresh, clean RtmpClient instance configured with TLS Hostname Verification,
     * active RTMP Ping RTT tracking, setCheckServerAlive(false) (disabling Pedro's ICMP probe),
     * Network-Adaptive RTMP write chunk sizing (65535 Wi-Fi / 4096 Cellular & Custom),
     * negotiated video resolution/FPS/codec, and cached SPS/PPS/VPS headers.
     */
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
        val sps = cachedSps
        if (sps != null) {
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

    /**
     * Synchronous Android 14–17 Foreground Service promotion + single-use MediaProjection token
     * redemption on Main Thread (<2 ms), followed by 100% off-Main-Thread hardware encoder, EGL,
     * and AudioRecord initialization (eliminating startup ANRs on budget/mid-range Android devices).
     */
    private fun startLiveBroadcast(resultCode: Int, resultData: Intent) {
        if (broadcastActive || !broadcastStarting.compareAndSet(false, true)) return
        cancelPendingReconnectTimer()
        cancelReconnectNotification()
        pillController?.dismissKillRecoveryBanner()

        if (benchmarkOnlyActive) {
            stopLiveBroadcast("Switching to Live Broadcast")
            if (!broadcastStarting.compareAndSet(false, true)) return
        }

        // Seamless Lobby Voice-Only -> Live Broadcast handoff: keep Agora connected while handing mic to live engine
        val voiceOnlyAudioToStop: SolDualAudioEngine? = if (squadVoiceOnlyActive) {
            squadVoiceOnlyActive = false
            val prev = audioEngine
            audioEngine = null
            prev?.squadVoiceEngine = null
            prev
        } else {
            null
        }

        CodecCapabilityProbe.isBroadcastStartingOrLive = true
        val mySessionGen = connectionSessionGen.incrementAndGet()

        // 1. Promote Foreground Service synchronously on Main Thread BEFORE getMediaProjection()
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notif = buildStreamNotification("Starting SolApex™ HyperStream broadcast...")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgMask = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPerm) {
                    fgMask = fgMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, notif, fgMask)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            voiceOnlyAudioToStop?.let { a -> Thread({ try { a.stopStreamingAudio() } catch (_: Exception) {} }).start() }
            broadcastStarting.set(false)
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            DiagnosticsLogger.log("FGS_ERR", "Foreground service promotion failed (${e.javaClass.simpleName}).")
            Toast.makeText(this, "Screen capture token expired. Please tap Go Live again.", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }

        // 2. Redeem single-use MediaProjection token immediately on Main Thread (<1 ms)
        val projection = try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mpm.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            DiagnosticsLogger.log("PROJ_ERR", "getMediaProjection threw ${e.javaClass.simpleName}.")
            null
        }
        if (projection == null) {
            voiceOnlyAudioToStop?.let { a -> Thread({ try { a.stopStreamingAudio() } catch (_: Exception) {} }).start() }
            broadcastStarting.set(false)
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            DiagnosticsLogger.log("PROJ_ERR", "MediaProjection returned null.")
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            Toast.makeText(this, "Screen capture token expired. Please tap Go Live again.", Toast.LENGTH_LONG).show()
            notifyDashboardStateChanged()
            return
        }
        mediaProjection = projection

        // 3. Hand off teardown wait + hardware scan + MediaCodec + EGL + AudioRecord init to background worker
        val pendingLatch = activeTeardownLatch
        Thread({
            if (voiceOnlyAudioToStop != null) {
                try { voiceOnlyAudioToStop.stopStreamingAudio() } catch (_: Exception) {}
            }
            runBroadcastStartupOnWorker(mySessionGen, projection, pendingLatch)
        }, "SolBroadcastStartWorker").apply {
            isDaemon = true
            start()
        }
    }

    private fun isStartupAborted(sessionGen: Long): Boolean {
        return !broadcastStarting.get() || sessionGen != connectionSessionGen.get()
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
            }
            aEngine?.squadVoiceEngine = null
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
                try { if (wl.isHeld) wl.release() } catch (_: Exception) {}
            }
        } finally {
            // Release startup lock ONLY after audio, video, projection & Wi-Fi lock teardown completes
            if (sessionGen == connectionSessionGen.get()) {
                broadcastStarting.set(false)
            }
        }

        mainHandler.post {
            if (sessionGen == connectionSessionGen.get() && !broadcastActive && !benchmarkOnlyActive) {
                CodecCapabilityProbe.isBroadcastStartingOrLive = false
                if (squadVoiceEngine?.isActive == true) {
                    val sq = squadVoiceEngine
                    squadVoiceEngine = null
                    sq?.leaveRoom()
                }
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
            autoThermalCoolModeActive = false
            autoThermalNative30BitrateTrimActive = false
            solTempGuardState = SolTempGuardState()
            micWasMutedBeforeSceneSwitch = false
            imeKeyboardVisible = false
            manualKeyboardBlurOverride = false
            severeThermalEnteredElapsedMs = 0L
            stickySevereOverrideUntilElapsedMs = 0L
            lastRttProbeElapsedMs = 0L
            val startupElapsedMs = SystemClock.elapsedRealtime()
            sessionStartedElapsedMs = startupElapsedMs
            lastHardwareHealthPollElapsedMs = startupElapsedMs
            lastCheckpointSavedElapsedMs = startupElapsedMs
            rtmpConnectedSinceElapsedMs = 0L
            connectAttemptStartElapsedMs = startupElapsedMs
            inFlightVideoFrames.set(0)
            inFlightVideoBytes.set(0L)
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
            cachedSps = null
            cachedPps = null
            cachedVps = null

            if (activeSettings.wifiLowLatencyLock) {
                acquireWifiLowLatencyLock()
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
                            // Show Reconnect prompt strictly AFTER stopLiveBroadcast() completes teardown!
                            showProjectionStoppedReconnectPrompt(bannerHint, attachOverlayBanner = isScreenOn)
                        }
                    }
                },
                onVideoConfig = { sps, pps, vps ->
                    if (mySessionGen != connectionSessionGen.get()) {
                        return@startPipeline
                    }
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
                        for (aux in localAuxSnapshot) {
                            aux.sendVideoHeader(spsArr, ppsArr, vpsArr)
                        }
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
                                // Guard hardware video drain loop against transient socket send races during disconnect/reconnect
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
                        for (aux in localAuxSnapshot) {
                            aux.sendVideoBuffer(bb, info)
                        }
                    }
                },
                enableDualCompanion = needSecondEncoder,
                onCompanionConfig = { sps, pps, vps ->
                    if (mySessionGen != connectionSessionGen.get()) {
                        return@startPipeline
                    }
                    val spsArr = copyToByteArray(sps)
                    val ppsArr = pps?.let { copyToByteArray(it) }
                    val vpsArr = vps?.let { copyToByteArray(it) }
                    if (splitEncodeSimulcastActive) {
                        for (aux in localAuxSnapshot) {
                            aux.sendVideoHeader(spsArr, ppsArr, vpsArr)
                        }
                    } else {
                        localCompTarget?.sendVideoHeader(spsArr, ppsArr, vpsArr)
                    }
                },
                onCompanionVideo = { bb, info ->
                    if (!shouldAcceptConnectionCallback(broadcastActive, mySessionGen, connectionSessionGen.get())) {
                        return@startPipeline
                    }
                    if (splitEncodeSimulcastActive) {
                        for (aux in localAuxSnapshot) {
                            aux.sendVideoBuffer(bb, info)
                        }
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

            val finalCompTarget = sessionCompTarget
            val audioOk = createdAudio.startStreamingAudio(
                settings = activeSettings,
                mediaProjection = projection,
                originTimeUs = originUs,
                onStatusChanged = {
                    // Event-driven AudioManager policy snapshot (replaces 4,500 redundant 2s Binder IPC polls)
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
                        try {
                            activeClient.sendAudio(aacBuf, aacInfo)
                        } catch (_: Exception) {
                            // Guard AAC drain loop against transient socket send races during disconnect/reconnect
                        }
                    }
                    val vPts = createdVideo.lastSentVideoPtsUs
                    if (vPts > 0L) {
                        DiagnosticsLogger.avDriftMs = (aacInfo.presentationTimeUs - vPts) / 1000L
                    }
                    if (localAuxSnapshot.isNotEmpty() || finalCompTarget != null) {
                        for (aux in localAuxSnapshot) {
                            aux.sendAudioBuffer(aacBuf, aacInfo)
                        }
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

            // Re-attach existing Squad session (from Lobby Voice-Only) OR auto-join if enabled
            val existingSquad = squadVoiceEngine
            if (existingSquad != null && existingSquad.isActive) {
                existingSquad.refreshPlaybackRoute(useVoiceCommPlayback = false)
                createdAudio.squadVoiceEngine = existingSquad
            } else {
                val squadCfg = SolSquadPrefs.load(this)
                if (squadCfg.isConfigured && squadCfg.autoJoinWithStream) {
                    val autoSquad = createConfiguredSquadEngine()
                    if (autoSquad.joinRoom(squadCfg, useVoiceCommPlayback = false)) {
                        squadVoiceEngine = autoSquad
                        createdAudio.squadVoiceEngine = autoSquad
                    }
                }
            }

            val hdrTag = if (videoInfo.isHdr10) " • 10-Bit HDR10" else ""
            val dualTag = when {
                videoInfo.companionActive && splitEncodeSimulcastActive -> " + Split-Encode 1080p H.264"
                videoInfo.companionActive -> " + 9:16 Companion"
                else -> ""
            }
            val pipeSummary = "${videoInfo.codecKey} (${videoInfo.encoderName}) ${videoInfo.outWidth}x${videoInfo.outHeight}@${videoInfo.fps}fps ${if (videoInfo.isVbr) "VBR" else "CBR"}$hdrTag$dualTag • ${videoInfo.glEngineLabel}"

            DiagnosticsLogger.activeAudioDspDesc =
                "${createdAudio.micDsp.voiceGenderProfile}/${createdAudio.micDsp.voicePreset} • ${createdAudio.micDsp.activeDenoiserSummary} • ${activeSettings.audioBitrateKbps}k AAC"
            DiagnosticsLogger.activeOverlaysDesc = buildActiveOverlaysSummary(activeSettings)
            DiagnosticsLogger.updateActivePipelineAndCheckpoint(this, pipeSummary)
            val initHealth = refreshCachedHardwareSnapshot()
            val readyElapsedMs = SystemClock.elapsedRealtime()
            sessionStartedElapsedMs = readyElapsedMs
            lastHardwareHealthPollElapsedMs = readyElapsedMs
            createdVideo.liveHudTempC = initHealth.batteryTempC

            // Post ALL UI / WindowManager / NetworkCallback / Live State activation cleanly onto Main Thread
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
                activeBitrateBps = createdVideo.currentBitrateBps
                activeThermalCeilingBps = maxConfiguredBitrateBps
                lastAppliedThermalCeilingBps = maxConfiguredBitrateBps
                minAdaptiveBitrateBps = computeDynamicAbrFloorBps(maxConfiguredBitrateBps)
                calmTicksCount = 0
                zeroThroughputStallTicks = 0
                lastDroppedTotal = 0L

                registerFastNetworkHandoverWatcher(mySessionGen)
                attachFloatingOverlayPill()
                updateStreamNotification("LIVE: ${videoInfo.outWidth}x${videoInfo.outHeight}@${videoInfo.fps} (${videoInfo.codecKey})")
                notifyDashboardStateChanged()

                // Capture initial active AudioRecord session once AudioService finishes registering it
                mainHandler.postDelayed({
                    if (broadcastActive && mySessionGen == connectionSessionGen.get()) {
                        DiagnosticsLogger.captureLiveAudioPolicySnapshot(this@SolStreamService)
                    }
                }, 600L)

                connectRtmpAsync(primaryStreamUrl, mySessionGen, initialClient)
                for (aux in localAuxSnapshot) {
                    aux.startAsync()
                }
                if (videoInfo.companionActive) {
                    finalCompTarget?.startAsync()
                }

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
    ): SolAuxRtmpTarget {
        return SolAuxRtmpTarget(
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
            fallbackPrimaryHeaders = {
                val s = cachedSps
                if (s != null) Triple(s, cachedPps, cachedVps) else null
            },
            postOnMain = { block -> mainHandler.post(block) },
            postDelayedOnMain = { delayMs, block -> mainHandler.postDelayed(block, delayMs) },
            onStateChanged = { pillController?.refreshExpandedControls() }
        )
    }

    /**
     * Fast Network Handover Watcher (Wi-Fi <-> Cellular):
     * Detects when Android switches default internet routes, cancels any pending slow backoff timer,
     * resets back to Primary ingest, and triggers an immediate 0.3s RTMP handover.
     */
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
        if (prev != null) {
            mainHandler.removeCallbacks(prev)
        }
        reconnectScheduled.set(false)
    }

    private fun computeDynamicAbrFloorBps(configuredMaxBps: Int): Int {
        return max(400_000, min(6_000_000, (configuredMaxBps * 35) / 100))
    }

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
            ) {
                return@Thread
            }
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
            // Cancel any pending slow backoff timer so Wi-Fi <-> 5G handover fires immediately in 0.3s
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

        val useBackupNow = shouldSwitchToYoutubeBackup(
            immediateHandover = immediateHandover,
            reason = reason,
            nonDnsReconnectCount = serverFailureReconnectCount,
            hasBackupUrl = !backupStreamUrl.isNullOrBlank(),
            alreadyUsingBackup = usingBackupUrl
        )
        if (useBackupNow) {
            usingBackupUrl = true
        }
        val targetUrl = if (usingBackupUrl && !backupStreamUrl.isNullOrBlank()) {
            backupStreamUrl!!
        } else {
            primaryStreamUrl
        }

        val delayMs = if (immediateHandover) {
            300L
        } else {
            when (reconnectCount) {
                1 -> 1200L
                2 -> 2200L
                3 -> 3800L
                else -> 5500L
            }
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
            if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get())) {
                return@Runnable
            }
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

    fun stopLiveBroadcast(reason: String = "Stopped by user") {
        // Increment session gen & clear broadcastStarting BEFORE the early idle return so Stop tapped
        // while the background startup worker is mid-init immediately aborts & releases any codec/mic/projection.
        val wasStarting = broadcastStarting.getAndSet(false)
        val wasLive = broadcastActive
        val wasBench = benchmarkOnlyActive
        connectionSessionGen.incrementAndGet()
        cancelPendingReconnectTimer()
        cancelReconnectNotification()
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
                try { if (earlyWifi?.isHeld == true) earlyWifi.release() } catch (_: Exception) {}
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
        squadVoiceOnlyActive = false
        CodecCapabilityProbe.isBroadcastStartingOrLive = false
        rtmpConnected = false
        awaitingFirstKeyframeOnPrimary = false
        rtmpConnectedSinceElapsedMs = 0L
        currentLiveStateLabel = "IDLE (Ready)"
        mainHandler.removeCallbacks(healthTickRunnable)
        unregisterFastNetworkHandoverWatcher()

        val liveHealth = refreshCachedHardwareSnapshot()
        DiagnosticsLogger.recordDeviceHealthFromSnapshot(this, liveHealth)
        val avgAppCpu = if (appCpuSamplesCount > 0L) (appCpuSamplesSum / appCpuSamplesCount).toInt() else lastAppCpuPercent
        val appRamMb = max(DiagnosticsLogger.peakTotalPssMb, DiagnosticsLogger.lastJavaHeapMb + DiagnosticsLogger.lastNativeHeapMb).coerceAtLeast(45)
        val totalUsedGb = (liveHealth.totalRamGb.toFloat() - liveHealth.availRamGb).coerceAtLeast(0.5f)
        val gameOsRamGb = (totalUsedGb - (appRamMb / 1024.0f)).coerceAtLeast(0.3f)

        DiagnosticsLogger.log(
            "RESOURCE_SPLIT",
            "Resource Telemetry: SolStream Process ~${avgAppCpu}% CPU (Peak ${peakAppCpuPercent}%) & ${appRamMb} MB RAM | Android Thermal Pressure: ${liveHealth.thermalPressurePercent}% | Game + OS RAM: ${String.format(Locale.US, "%.1f", gameOsRamGb)} GB (of ${liveHealth.totalRamGb} GB)."
        )
        DiagnosticsLogger.log("SESSION_END", "Stream ended ($reason).")
        val snap = DiagnosticsLogger.finishAndSaveBenchmark(this, isGlipBaseline = wasBench)
        val fullReport = DiagnosticsLogger.buildShareableReport(this)
        val peakTempTag = if (snap.peakBatteryTempC > 0f) {
            String.format(Locale.US, "%.1f°C", snap.peakBatteryTempC)
        } else {
            "N/A"
        }
        saveReportToLocalArchive(
            context = this,
            header = "${snap.label} (${snap.durationMinutes}m • Peak $peakTempTag)",
            body = fullReport
        )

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

        val squadToClose = squadVoiceEngine
        squadVoiceEngine = null

        val audioToClose = audioEngine
        audioEngine = null
        audioToClose?.squadVoiceEngine = null

        val videoToClose = videoPipeline
        videoPipeline = null

        val projToClose = mediaProjection
        mediaProjection = null

        val wifiToRelease = wifiLock
        wifiLock = null

        videoToClose?.prepareForImmediateStop()
        squadToClose?.leaveRoom()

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
                try {
                    if (wifiToRelease?.isHeld == true) wifiToRelease.release()
                } catch (_: Exception) {
                }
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

    // === 2s PING GUARD ABR 2.0 + SOLTEMPGUARD™ + 10s HARDWARE HEALTH CADENCE + 60s CHECKPOINT ===
    private fun runHealthAndRecoveryTick() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val pollFullHealth = shouldPollFullHardwareHealth(lastHardwareHealthPollElapsedMs, nowElapsed)
        val tempC: Float
        val thermal: Int
        if (pollFullHealth) {
            lastHardwareHealthPollElapsedMs = nowElapsed
            val health = refreshCachedHardwareSnapshot()
            DiagnosticsLogger.recordDeviceHealthFromSnapshot(this, health)
            tempC = health.batteryTempC
            thermal = health.thermalStatus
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
            thermal = DiagnosticsLogger.readThermalStatus(this)
            if (thermal > DiagnosticsLogger.worstThermalState) {
                DiagnosticsLogger.worstThermalState = thermal
            }
        }
        videoPipeline?.liveHudTempC = tempC
        val headroom = DiagnosticsLogger.lastThermalHeadroom

        // 60-second single-slot storage auto-checkpoint (survives OS memory/thermal kills without touching 9-slot history)
        if ((broadcastActive || benchmarkOnlyActive) && nowElapsed - lastCheckpointSavedElapsedMs >= 60_000L) {
            lastCheckpointSavedElapsedMs = nowElapsed
            val appCtx = applicationContext
            try {
                checkpointExecutor.execute {
                    if (broadcastActive || benchmarkOnlyActive) {
                        DiagnosticsLogger.saveLiveCheckpoint(appCtx)
                    }
                }
            } catch (_: RejectedExecutionException) {
            }
        }

        // Measure per-process SolStream Studio CPU %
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
                    DiagnosticsLogger.log(
                        "CONN_TIMEOUT",
                        "RTMPS handshake timed out after 8.5s; cycling to fresh socket reconnect..."
                    )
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

                // 3-Stage Thermal Governor:
                // Stage 1: SolTempGuard™ (MODERATE + headroom >= 0.88 + Avg QP in 1..15 for 6s -> -15% ceiling, 90s hold, sustained QP >= 22 exit)
                // Stage 2: CFR-Safe Cool Mode (SEVERE -> locked 60 FPS CFR + 30 Hz capture + 1-tap BILINEAR + -35% ceiling)
                // Stage 3: CRITICAL -> pause secondary companion first
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
                        if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL &&
                            companionTarget != null &&
                            !vPipe.companionPausedByThermal
                        ) {
                            vPipe.companionPausedByThermal = true
                            DiagnosticsLogger.log(
                                "THERMAL",
                                "Phone reached Critical warmth; paused secondary 9:16 Companion encode to protect Primary stream."
                            )
                        }
                        if (!userManuallyOverrodeSharp && vPipe.liveGpuSharpen) {
                            vPipe.liveGpuSharpen = false
                            activeSettings = activeSettings.copy(gpuSharpen = false)
                        }

                        val physicallyCooledUnderStickySevere =
                            (autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive) &&
                                severeThermalEnteredElapsedMs > 0L &&
                                (nowElapsed - severeThermalEnteredElapsedMs >= 90_000L) &&
                                tempC in 1.0f..42.6f &&
                                (headroom < 0f || headroom <= 0.88f) &&
                                thermal == PowerManager.THERMAL_STATUS_SEVERE

                        if (physicallyCooledUnderStickySevere) {
                            stickySevereOverrideUntilElapsedMs = nowElapsed + 60_000L
                            severeThermalEnteredElapsedMs = 0L
                            if (autoThermalCoolModeActive) {
                                autoThermalCoolModeActive = false
                                vPipe.thermalThrottle30Fps = manualCoolModeEnabled && activeNegotiatedFps > 30
                                if (!manualCoolModeEnabled) {
                                    DiagnosticsLogger.log(
                                        "THERMAL",
                                        "Physical temp cooled to ${String.format(Locale.US, "%.1f°C", tempC)}; restored full 60 Hz capture, Crisp-RGSS & 100% target bitrate."
                                    )
                                }
                            }
                            if (autoThermalNative30BitrateTrimActive) {
                                autoThermalNative30BitrateTrimActive = false
                                DiagnosticsLogger.log(
                                    "THERMAL",
                                    "Physical temp cooled to ${String.format(Locale.US, "%.1f°C", tempC)}; restored 100% target bitrate on 30 FPS stream."
                                )
                            }
                        } else {
                            val inStickyGrace = nowElapsed < stickySevereOverrideUntilElapsedMs &&
                                tempC <= 43.3f &&
                                (headroom < 0f || headroom <= 0.92f) &&
                                thermal == PowerManager.THERMAL_STATUS_SEVERE

                            if (!inStickyGrace) {
                                if (activeNegotiatedFps > 30) {
                                    if (!autoThermalCoolModeActive) {
                                        autoThermalCoolModeActive = true
                                        severeThermalEnteredElapsedMs = nowElapsed
                                        vPipe.thermalThrottle30Fps = true
                                        val coolTargetBps = computeThermalBitrateCeilingBps(
                                            maxConfiguredBps = maxConfiguredBitrateBps,
                                            minAbrFloorBps = minAdaptiveBitrateBps,
                                            native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                                            activeNegotiatedFps = activeNegotiatedFps,
                                            coolModeActive = true,
                                            tempGuardActive = false
                                        )
                                        val propMbps = String.format(Locale.US, "%.1f", coolTargetBps / 1_000_000.0)
                                        DiagnosticsLogger.log(
                                            "THERMAL",
                                            "Phone reached Severe warmth; engaged CFR-Safe Cool Mode (locked 60 FPS CFR • 30 Hz capture • $propMbps Mbps, zero flicker)."
                                        )
                                    }
                                } else {
                                    val safe30FloorBps = computeNative30FpsSafeThermalFloorBps()
                                    if (!autoThermalNative30BitrateTrimActive && maxConfiguredBitrateBps > safe30FloorBps) {
                                        autoThermalNative30BitrateTrimActive = true
                                        severeThermalEnteredElapsedMs = nowElapsed
                                        val trimmedBps = max(safe30FloorBps, (maxConfiguredBitrateBps * 75) / 100)
                                        val propMbps = String.format(Locale.US, "%.1f", trimmedBps / 1_000_000.0)
                                        DiagnosticsLogger.log(
                                            "THERMAL",
                                            "Phone reached Severe warmth on 30 FPS stream; trimmed high bitrate to $propMbps Mbps (-25% encoder heat)."
                                        )
                                    }
                                }
                            }
                        }
                    } else if (thermal <= PowerManager.THERMAL_STATUS_MODERATE) {
                        val minCooldownHoldMet = severeThermalEnteredElapsedMs == 0L ||
                            (nowElapsed - severeThermalEnteredElapsedMs >= 90_000L)
                        val physicallyCooled = if (tempC > 1.0f) {
                            tempC <= 42.8f && (headroom < 0f || headroom <= 0.88f)
                        } else {
                            thermal <= PowerManager.THERMAL_STATUS_LIGHT
                        }
                        val cooldownSatisfied = minCooldownHoldMet && physicallyCooled

                        if (autoThermalCoolModeActive && cooldownSatisfied) {
                            autoThermalCoolModeActive = false
                            severeThermalEnteredElapsedMs = 0L
                            vPipe.thermalThrottle30Fps = manualCoolModeEnabled && activeNegotiatedFps > 30
                            if (!manualCoolModeEnabled) {
                                DiagnosticsLogger.log(
                                    "THERMAL",
                                    "Device cooled safely (${String.format(Locale.US, "%.1f°C", tempC)}); restored full 60 Hz capture, Crisp-RGSS & 100% target bitrate."
                                )
                            }
                        }
                        if (autoThermalNative30BitrateTrimActive && cooldownSatisfied) {
                            autoThermalNative30BitrateTrimActive = false
                            severeThermalEnteredElapsedMs = 0L
                            DiagnosticsLogger.log(
                                "THERMAL",
                                "Device cooled safely (${String.format(Locale.US, "%.1f°C", tempC)}); restored 100% target bitrate on 30 FPS stream."
                            )
                        }
                        if (vPipe.companionPausedByThermal && thermal <= PowerManager.THERMAL_STATUS_LIGHT) {
                            vPipe.companionPausedByThermal = false
                        }
                    }

                    // Stage 1: SolTempGuard™ Predictive QP-Saturated Cushion (6s dwell, 90s min hold, sustained QP >= 22 exit, ABR/queue-safe)
                    val anyStage2CoolActive = autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive || manualCoolModeEnabled
                    val tempGuardCushionBps = computeThermalBitrateCeilingBps(
                        maxConfiguredBps = maxConfiguredBitrateBps,
                        minAbrFloorBps = minAdaptiveBitrateBps,
                        native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                        activeNegotiatedFps = activeNegotiatedFps,
                        coolModeActive = false,
                        tempGuardActive = true
                    )
                    val wasTempGuardActive = solTempGuardState.active
                    val nextTempGuardState = evaluateSolTempGuardTransition(
                        state = solTempGuardState,
                        nowElapsedMs = nowElapsed,
                        thermalStatus = thermal,
                        headroomRatio = headroom,
                        avgQp = DiagnosticsLogger.lastAverageQp,
                        severeCoolModeActive = anyStage2CoolActive,
                        isLiveScene = (vPipe.activeSceneMode == "LIVE"),
                        activeBitrateBps = activeBitrateBps,
                        cushionedCeilingBps = tempGuardCushionBps,
                        sendQueueFrames = qFrames
                    )
                    solTempGuardState = nextTempGuardState
                    if (nextTempGuardState.active != wasTempGuardActive) {
                        if (nextTempGuardState.active) {
                            val cushionMbps = String.format(Locale.US, "%.1f", tempGuardCushionBps / 1_000_000.0)
                            DiagnosticsLogger.log(
                                "TEMP_GUARD",
                                "SolTempGuard™ cushioned saturated bitrate to $cushionMbps Mbps (-15% heat at QP ${DiagnosticsLogger.lastAverageQp}) to keep 60 FPS cool."
                            )
                        } else if (!anyStage2CoolActive) {
                            DiagnosticsLogger.log(
                                "TEMP_GUARD",
                                "SolTempGuard™ released cushion; restored 100% target bitrate ceiling."
                            )
                        }
                    }
                }

                val anyCoolModeActive = autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive || manualCoolModeEnabled
                val newThermalCeilingBps = computeThermalBitrateCeilingBps(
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

                    if (steppingDown) {
                        if (activeBitrateBps > newThermalCeilingBps) {
                            activeBitrateBps = newThermalCeilingBps
                            if (vPipe.activeSceneMode == "LIVE") {
                                vPipe.setBitrateOnFly(activeBitrateBps)
                            }
                        }
                        val compRatio = when {
                            anyCoolModeActive && activeNegotiatedFps > 30 -> 65
                            anyCoolModeActive -> 75
                            solTempGuardActive -> 85
                            else -> 100
                        }
                        val scaledCompBps = max(1_200_000, (maxConfiguredCompanionBps * compRatio) / 100)
                        vPipe.setCompanionBitrateOnFly(scaledCompBps)
                    } else {
                        val compRatio = if (solTempGuardActive) 85 else 100
                        vPipe.setCompanionBitrateOnFly(max(1_200_000, (maxConfiguredCompanionBps * compRatio) / 100))
                        if (shouldRestoreBitrateOnThermalCeilingRelease(
                                adaptiveBitrateEnabled = activeSettings.adaptiveBitrate,
                                activeBitrateBps = activeBitrateBps,
                                prevCeilingBps = prevAppliedCeilingBps,
                                droppedDelta = droppedDelta,
                                qFrames = qFrames
                            )
                        ) {
                            activeBitrateBps = newThermalCeilingBps
                            if (vPipe.activeSceneMode == "LIVE") {
                                vPipe.setBitrateOnFly(activeBitrateBps)
                            }
                        }
                    }
                }

                // Queue-Aware Ping Guard ABR 2.0 (strictly bounded by activeThermalCeilingBps so it never fights SolTempGuard™)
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
                        val reduced = max(minAdaptiveBitrateBps, (activeBitrateBps * 82) / 100)
                        if (reduced < activeBitrateBps) {
                            activeBitrateBps = reduced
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
                            val recovered = min(activeThermalCeilingBps, activeBitrateBps + 1_500_000)
                            if (recovered > activeBitrateBps) {
                                activeBitrateBps = recovered
                                vPipe.setBitrateOnFly(activeBitrateBps)
                            }
                        }
                    }
                }
            }
        }

        pillController?.updateTelemetry()
        notifyDashboardStateChanged()
    }

    private fun updateEffectiveKeyboardBlurState() {
        val autoBlurWanted = activeSettings.autoBlurKeyboard && imeKeyboardVisible
        val shouldBlurBottomHalf = manualKeyboardBlurOverride || autoBlurWanted
        videoPipeline?.keyboardBlurActive = shouldBlurBottomHalf
    }

    private fun ensurePillController(): SolFloatingPillController? {
        val existing = pillController
        if (existing != null) return existing
        val wm = windowManager ?: return null
        return SolFloatingPillController(
            context = this,
            windowManager = wm,
            mainHandler = mainHandler,
            actions = pillActions
        ).also { pillController = it }
    }

    private fun attachFloatingOverlayPill() {
        ensurePillController()?.attach()
    }

    private fun detachFloatingOverlayPill() {
        val ctrl = pillController ?: return
        pillController = null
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

        return PillTelemetrySnapshot(
            isBenchmarkOnly = benchmarkOnlyActive,
            elapsedSec = elapsedSec,
            liveTempC = liveTemp,
            peakPssMb = DiagnosticsLogger.peakTotalPssMb,
            rtmpConnected = rtmpConnected,
            worstThermalState = DiagnosticsLogger.worstThermalState,
            encodedBitrateBps = vPipe?.actualEncodedBitrateBps ?: 0,
            encodedFps = vPipe?.actualEncodedFps ?: 0,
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
            autoThermalNative30BitrateTrimActive = autoThermalNative30BitrateTrimActive || solTempGuardActive,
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

    // === LIVE IN-GAME & DASHBOARD ACTION HANDLERS ===
    fun applyDashboardSettingsLive(updated: StreamSettings) {
        saveAndPushSettings(updated)
    }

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
                minAdaptiveBitrateBps = computeDynamicAbrFloorBps(maxConfiguredBitrateBps)
                val anyCoolNow = autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive || manualCoolModeEnabled
                val newCeiling = computeThermalBitrateCeilingBps(
                    maxConfiguredBps = maxConfiguredBitrateBps,
                    minAbrFloorBps = minAdaptiveBitrateBps,
                    native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
                    activeNegotiatedFps = activeNegotiatedFps,
                    coolModeActive = anyCoolNow,
                    tempGuardActive = solTempGuardActive
                )
                activeThermalCeilingBps = newCeiling
                lastAppliedThermalCeilingBps = newCeiling
                activeBitrateBps = min(requestedBps, newCeiling)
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
                "${it.micDsp.voiceGenderProfile}/${it.micDsp.voicePreset} • ${it.micDsp.activeDenoiserSummary} • ${safe.audioBitrateKbps}k AAC"
        }
        pillController?.refreshExpandedControls()
        notifyDashboardStateChanged()
    }

    private fun showFilterClashTipIfAny(s: StreamSettings) {
        KeystoreVault.resolveFilterClashTip(
            cinemaGradeMode = s.cinemaGradeMode,
            colorTempFilter = s.colorTempFilter,
            amoledVivid = s.amoledVivid
        )?.let { tip ->
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleMicMuteLive() {
        val dsp = audioEngine?.micDsp ?: return
        val newMuted = !dsp.streamMicMuted
        dsp.streamMicMuted = newMuted
        if (newMuted) {
            videoPipeline?.liveVoiceSpeaking = false
        }
        micWasMutedBeforeSceneSwitch = newMuted
        pillController?.refreshExpandedControls()
        pillController?.updateTelemetry()
        if (squadVoiceOnlyActive && !broadcastActive) {
            updateVoiceOnlyNotification()
        } else if (broadcastActive) {
            updateStreamNotification(if (newMuted) "LIVE (Stream Mic Muted)" else "LIVE Broadcast Active")
        }
        notifyDashboardStateChanged()
    }

    private fun toggleGameAudioMuteLive() {
        val aEng = audioEngine ?: return
        aEng.gameStreamMuted = !aEng.gameStreamMuted
        pillController?.refreshExpandedControls()
        notifyDashboardStateChanged()
    }

    private fun cycleSceneLive() {
        val vPipe = videoPipeline ?: return
        val prevScene = vPipe.activeSceneMode
        val next = when (prevScene) {
            "LIVE" -> "BRB"
            "BRB" -> "STARTING_SOON"
            else -> "LIVE"
        }
        vPipe.setSceneMode(next)
        audioEngine?.streamSceneIsLive = (next == "LIVE")
        if (activeSettings.brbMuteMicToo) {
            val dsp = audioEngine?.micDsp
            if (dsp != null) {
                if (prevScene == "LIVE" && next != "LIVE") {
                    micWasMutedBeforeSceneSwitch = dsp.streamMicMuted
                    dsp.streamMicMuted = true
                    vPipe.liveVoiceSpeaking = false
                } else if (next == "LIVE") {
                    dsp.streamMicMuted = micWasMutedBeforeSceneSwitch
                }
            }
        }
        if (next != "LIVE") {
            vPipe.setBitrateOnFly(min(activeBitrateBps, 1_500_000))
        } else {
            vPipe.setBitrateOnFly(activeBitrateBps)
        }
        pillController?.refreshExpandedControls()
        pillController?.updateTelemetry()
        notifyDashboardStateChanged()
    }

    private fun saveClipMarkerLive(label: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastClipMarkElapsedMs < 1500L) return
        lastClipMarkElapsedMs = nowElapsed

        val elapsedSec = if (DiagnosticsLogger.sessionStartMs > 0L) {
            max(0L, (System.currentTimeMillis() - DiagnosticsLogger.sessionStartMs) / 1000L)
        } else 0L
        val stamp = DiagnosticsLogger.markClipHighlight(elapsedSec, label, this)
        Toast.makeText(this, "★ Saved Clip Highlight @ $stamp!", Toast.LENGTH_SHORT).show()
        pillController?.refreshExpandedControls()
        notifyDashboardStateChanged()
    }

    private fun triggerCleanScreenshotLive() {
        val vPipe = videoPipeline
        if (vPipe == null || !broadcastActive) {
            Toast.makeText(this, "Start a live stream to capture a clean thumbnail.", Toast.LENGTH_SHORT).show()
            return
        }
        val accepted = vPipe.requestCleanScreenshot { result ->
            mainHandler.post {
                result.onSuccess { fileName ->
                    Toast.makeText(
                        this,
                        "📸 Saved clean thumbnail: Pictures/SolStream/$fileName",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        "Screenshot failed: ${err.message ?: "try again"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        if (!accepted) {
            Toast.makeText(this, "Screenshot cooling down (wait 3s)...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleHudTelemetryLive() =
        saveAndPushSettings(activeSettings.copy(hudTelemetryEnabled = !activeSettings.hudTelemetryEnabled))

    private fun toggleQrOverlayLive() {
        if (!activeSettings.qrOverlayEnabled && activeSettings.qrOverlayText.isBlank()) {
            Toast.makeText(
                this,
                "Set a YouTube, Discord, or creator link in Dashboard Card 3 first.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        saveAndPushSettings(activeSettings.copy(qrOverlayEnabled = !activeSettings.qrOverlayEnabled))
    }

    private fun togglePngTuberLive() =
        saveAndPushSettings(activeSettings.copy(pngTuberEnabled = !activeSettings.pngTuberEnabled))

    private fun cycleVoiceGenderLive() {
        val order = MicDspProcessor.GENDER_PROFILE_ORDER
        val next = order[(order.indexOf(activeSettings.voiceGenderProfile) + 1) % order.size]
        saveAndPushSettings(MicDspProcessor.applyGenderProfileToSettings(activeSettings, next))
    }

    private fun cycleVoicePresetLive() {
        val order = MicDspProcessor.VOICE_PRESET_ORDER
        val next = order[(order.indexOf(activeSettings.voicePreset) + 1) % order.size]
        saveAndPushSettings(MicDspProcessor.applyPresetToSettings(activeSettings, next))
    }

    private fun cycleNsModeLive() {
        val order = MicDspProcessor.NOISE_MODE_ORDER
        val next = order[(order.indexOf(activeSettings.noiseSuppressMode) + 1) % order.size]
        val lvl = if (next != "OFF" && activeSettings.rnnoiseLevel == 0) 2 else activeSettings.rnnoiseLevel
        saveAndPushSettings(activeSettings.copy(noiseSuppressMode = next, rnnoiseLevel = lvl))
    }

    private fun cycleRnnoiseLive() {
        val nextLvl = (activeSettings.rnnoiseLevel + 1) % 4
        val nextMode = if (nextLvl == 0) "OFF" else if (activeSettings.noiseSuppressMode == "OFF") "RNNOISE" else activeSettings.noiseSuppressMode
        saveAndPushSettings(activeSettings.copy(rnnoiseLevel = nextLvl, noiseSuppressMode = nextMode))
    }

    private fun cycleHpfLive() {
        val order = MicDspProcessor.HPF_CUTOFF_STEPS
        val curIdx = order.indexOf(activeSettings.hpfCutoffHz)
        val next = order[(curIdx + 1) % order.size]
        val profileDefault = KeystoreVault.resolveDefaultHpfForProfile(activeSettings.voiceGenderProfile)
        saveAndPushSettings(
            activeSettings.copy(
                hpfCutoffHz = next,
                hpfAutoMode = (next == profileDefault)
            )
        )
    }

    private fun toggleVoiceEqLive() = saveAndPushSettings(activeSettings.copy(voiceEqEnabled = !activeSettings.voiceEqEnabled))
    private fun toggleDeEsserLive() = saveAndPushSettings(activeSettings.copy(deEsserEnabled = !activeSettings.deEsserEnabled))
    private fun toggleVelvetLive() = saveAndPushSettings(activeSettings.copy(velvetWarmthEnabled = !activeSettings.velvetWarmthEnabled))
    private fun toggleSlowAgcLive() = saveAndPushSettings(activeSettings.copy(slowAgcEnabled = !activeSettings.slowAgcEnabled))

    private fun stepMicBoostLive(deltaPct: Int) {
        val next = (activeSettings.micGainPercent + deltaPct).coerceIn(50, 250)
        saveAndPushSettings(activeSettings.copy(micGainPercent = next))
    }

    private fun stepGameMixLive(deltaPct: Int) {
        val next = (activeSettings.gameGainPercent + deltaPct).coerceIn(0, 250)
        saveAndPushSettings(activeSettings.copy(gameGainPercent = next))
    }

    private fun toggleGameCinemaWideLive() =
        saveAndPushSettings(activeSettings.copy(gameCinemaWideEnabled = !activeSettings.gameCinemaWideEnabled))

    private fun toggleGameSubPunchLive() =
        saveAndPushSettings(activeSettings.copy(gameSubPunchEnabled = !activeSettings.gameSubPunchEnabled))

    private fun toggleGameFootstepLive() =
        saveAndPushSettings(activeSettings.copy(gameFootstepFocusEnabled = !activeSettings.gameFootstepFocusEnabled))

    private fun toggleGameBlastTamerLive() =
        saveAndPushSettings(activeSettings.copy(gameBlastTamerEnabled = !activeSettings.gameBlastTamerEnabled))

    private fun cycleDuckingLive() {
        val order = VAD_DUCKING_STEPS
        val next = order[(order.indexOf(activeSettings.vadDuckingPercent) + 1) % order.size]
        saveAndPushSettings(activeSettings.copy(vadDuckingPercent = next))
    }

    private fun cycleMicHardwareLive() {
        val now = SystemClock.uptimeMillis()
        if (now - lastOverlayMicSwitchMs < 900L) return
        lastOverlayMicSwitchMs = now

        val inputs = CodecCapabilityProbe.listAvailableMicInputs(this)
        if (inputs.isEmpty()) return
        val curIdx = inputs.indexOfFirst { it.deviceId == activeSettings.micDeviceId }
        val nextOpt = inputs[(curIdx + 1) % inputs.size]
        saveAndPushSettings(activeSettings.copy(micDeviceId = nextOpt.deviceId))
    }

    private fun cycleUpscalerLive() {
        val order = listOf("BILINEAR", "BICUBIC", "LANCZOS")
        val next = order[(order.indexOf(activeSettings.upscalerMode) + 1) % order.size]
        saveAndPushSettings(activeSettings.copy(upscalerMode = next))
    }

    private fun cycleFramingModeLive() {
        val order = listOf("FIT", "STRETCH", "SMART", "FILL")
        val next = order[(order.indexOf(activeSettings.framingMode) + 1) % order.size]
        saveAndPushSettings(activeSettings.copy(framingMode = next))
    }

    private fun cycleSmartZoomLive() {
        val order = SMART_ZOOM_STEPS
        val curIdx = order.indexOf(activeSettings.smartZoomPercent)
        val next = order[(curIdx + 1) % order.size]
        val nextFraming = if (next > 100) "SMART" else activeSettings.framingMode
        saveAndPushSettings(activeSettings.copy(smartZoomPercent = next, framingMode = nextFraming))
    }

    private fun cycleCinemaGradeLive() {
        val order = KeystoreVault.CINEMA_GRADE_ORDER
        val cur = KeystoreVault.sanitizeCinemaGradeMode(activeSettings.cinemaGradeMode)
        val curIdx = order.indexOf(cur).let { if (it < 0) 0 else it }
        val next = order[(curIdx + 1) % order.size]
        val updated = activeSettings.copy(
            cinemaGradeMode = next,
            cinematicFilmic = (next != "OFF")
        )
        saveAndPushSettings(updated)
        showFilterClashTipIfAny(updated)
    }

    private fun toggleAmoledVividLive() {
        val updated = activeSettings.copy(amoledVivid = !activeSettings.amoledVivid)
        saveAndPushSettings(updated)
        if (updated.amoledVivid) showFilterClashTipIfAny(updated)
    }

    private fun toggleShadowBoostLive() =
        saveAndPushSettings(activeSettings.copy(shadowBoost = !activeSettings.shadowBoost))

    private fun cycleColorTempLive() {
        val order = KeystoreVault.COLOR_TEMP_ORDER
        val cur = KeystoreVault.sanitizeColorTempFilter(activeSettings.colorTempFilter)
        val curIdx = order.indexOf(cur).let { if (it < 0) 2 else it }
        val next = order[(curIdx + 1) % order.size]
        val updated = activeSettings.copy(colorTempFilter = next)
        saveAndPushSettings(updated)
        showFilterClashTipIfAny(updated)
    }

    private fun toggleLandscapeFlipLive() {
        val next = if (activeSettings.landscapeFlip == 180) 0 else 180
        saveAndPushSettings(activeSettings.copy(landscapeFlip = next))
    }

    private fun toggleGpuSharpenLive() {
        userManuallyOverrodeSharp = true
        saveAndPushSettings(activeSettings.copy(gpuSharpen = !activeSettings.gpuSharpen))
    }

    private fun cycleOverlayPositionLive() {
        val order = OVERLAY_POSITION_ORDER
        if (!activeSettings.overlayImageEnabled) {
            saveAndPushSettings(activeSettings.copy(overlayImageEnabled = true, overlayPosition = order.first()))
            return
        }
        val idx = order.indexOf(activeSettings.overlayPosition)
        if (idx in 0 until order.size - 1) {
            saveAndPushSettings(activeSettings.copy(overlayImageEnabled = true, overlayPosition = order[idx + 1]))
        } else {
            saveAndPushSettings(activeSettings.copy(overlayImageEnabled = false, overlayPosition = order.first()))
        }
    }

    private fun toggleLiveBannerLive() =
        saveAndPushSettings(activeSettings.copy(liveBannerEnabled = !activeSettings.liveBannerEnabled))

    private fun toggleMinimapShieldLive() {
        if (!activeSettings.minimapShieldEnabled) {
            saveAndPushSettings(activeSettings.copy(minimapShieldEnabled = true))
        } else {
            val zones = PRIVACY_BLUR_ZONES
            val idx = zones.indexOf(activeSettings.minimapShieldCorner)
            if (idx in 0 until zones.size - 1) {
                saveAndPushSettings(activeSettings.copy(minimapShieldCorner = zones[idx + 1]))
            } else {
                saveAndPushSettings(activeSettings.copy(minimapShieldEnabled = false, minimapShieldCorner = "TOP_RIGHT"))
            }
        }
    }

    private fun toggleManualKeyboardBlurLive() {
        manualKeyboardBlurOverride = !manualKeyboardBlurOverride
        updateEffectiveKeyboardBlurState()
        pillController?.refreshExpandedControls()
    }

    private fun cycleShortsAnchorLive() {
        val order = KeystoreVault.SHORTS_ANCHOR_ORDER
        val curIdx = order.indexOf(activeSettings.shortsVerticalAnchor.uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        saveAndPushSettings(activeSettings.copy(shortsVerticalAnchor = next))
    }

    private fun cycleShortsMinimapLoupeLive() {
        val order = KeystoreVault.SHORTS_MINIMAP_LOUPE_ORDER
        val curIdx = order.indexOf(activeSettings.shortsMinimapLoupe.uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        if (!next.equals("OFF", ignoreCase = true)) {
            videoPipeline?.setLoupesPaused(false)
        }
        saveAndPushSettings(activeSettings.copy(shortsMinimapLoupe = next))
    }

    private fun cycleShortsScoreLoupeLive() {
        val order = KeystoreVault.SHORTS_SCORE_LOUPE_ORDER
        val curIdx = order.indexOf(activeSettings.shortsScoreLoupe.uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        if (!next.equals("OFF", ignoreCase = true)) {
            videoPipeline?.setLoupesPaused(false)
        }
        saveAndPushSettings(activeSettings.copy(shortsScoreLoupe = next))
    }

    private fun toggleShortsHeaderLayoutLive() =
        saveAndPushSettings(activeSettings.copy(shortsHeaderLayout = !activeSettings.shortsHeaderLayout))

    private fun toggleLoupesPausedLive() {
        val vPipe = videoPipeline ?: return
        val hasAnyLoupe = !activeSettings.shortsScoreLoupe.equals("OFF", ignoreCase = true) ||
            (!activeSettings.shortsMinimapLoupe.equals("OFF", ignoreCase = true) &&
                !SolVideoPipeline.isMinimapLoupeSuppressedByShield(
                    activeSettings.shortsMinimapLoupe,
                    activeSettings.minimapShieldEnabled,
                    activeSettings.minimapShieldCorner
                ))
        if (!hasAnyLoupe) {
            Toast.makeText(
                this,
                "Turn on FeedL or MapL first to use 1-tap Lobby Loupe Pause.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        vPipe.setLoupesPaused(!vPipe.liveShortsLoupesPaused)
        pillController?.refreshExpandedControls()
    }

    /**
     * Steps the configured target bitrate along [MASTER_BITRATE_LADDER_KBPS] while honoring
     * any active Cool Mode or SolTempGuard™ thermal ceiling (zero 2s spikes, zero double-cuts,
     * and automatic restoration to the stepped target once Cool Mode completes).
     */
    private fun stepLiveBitrate(dir: Int) {
        val destMaxKbps = KeystoreVault.maxVideoBitrateKbpsForDestination(activeSettings)
        val stepsKbps = MASTER_BITRATE_LADDER_KBPS.filter { it <= destMaxKbps }
        if (stepsKbps.isEmpty()) return

        val curTargetKbps = (maxConfiguredBitrateBps / 1000).coerceAtLeast(500)
        val closestIdx = stepsKbps.indices.minByOrNull { abs(stepsKbps[it] - curTargetKbps) } ?: 0
        val nextIdx = (closestIdx + dir).coerceIn(0, stepsKbps.lastIndex)
        val nextKbps = stepsKbps[nextIdx]
        val nextTargetBps = nextKbps * 1000

        maxConfiguredBitrateBps = nextTargetBps
        minAdaptiveBitrateBps = computeDynamicAbrFloorBps(maxConfiguredBitrateBps)
        val anyCoolNow = autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive || manualCoolModeEnabled
        val newCeiling = computeThermalBitrateCeilingBps(
            maxConfiguredBps = maxConfiguredBitrateBps,
            minAbrFloorBps = minAdaptiveBitrateBps,
            native30FloorBps = computeNative30FpsSafeThermalFloorBps(),
            activeNegotiatedFps = activeNegotiatedFps,
            coolModeActive = anyCoolNow,
            tempGuardActive = solTempGuardActive
        )
        activeThermalCeilingBps = newCeiling
        lastAppliedThermalCeilingBps = newCeiling
        val desiredLiveBps = min(nextTargetBps, newCeiling)

        val vPipe = videoPipeline
        if (vPipe != null && vPipe.activeSceneMode == "LIVE") {
            vPipe.setBitrateOnFly(desiredLiveBps)
            activeBitrateBps = vPipe.currentBitrateBps
        } else {
            activeBitrateBps = desiredLiveBps
        }
        saveAndPushSettings(activeSettings.copy(targetBitrateKbps = nextKbps))
    }

    private fun toggleAbrLive() =
        saveAndPushSettings(activeSettings.copy(adaptiveBitrate = !activeSettings.adaptiveBitrate))

    private fun toggleCoolModeLive() {
        val vPipe = videoPipeline ?: return
        val currentlyCooling = manualCoolModeEnabled || autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive
        val newCoolState = !currentlyCooling

        val liveThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            DiagnosticsLogger.readThermalStatus(this)
        } else {
            0
        }
        if (shouldBlockManual30FpsRelease(
                requestingThrottleOff = !newCoolState,
                autoThermalActive = autoThermalCoolModeActive || autoThermalNative30BitrateTrimActive,
                currentThermalStatus = liveThermal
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
            solTempGuardState = SolTempGuardState()
        } else {
            autoThermalCoolModeActive = false
            autoThermalNative30BitrateTrimActive = false
            severeThermalEnteredElapsedMs = 0L
        }
        vPipe.thermalThrottle30Fps = newCoolState && activeNegotiatedFps > 30

        val prevCeiling = lastAppliedThermalCeilingBps
        val newCeiling = computeThermalBitrateCeilingBps(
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
            activeBitrateBps = min(activeBitrateBps, newCeiling)
        } else {
            val wasThermalCapped = activeBitrateBps >= (prevCeiling - 100_000)
            if (!activeSettings.adaptiveBitrate || wasThermalCapped) {
                activeBitrateBps = newCeiling
            }
        }
        if (vPipe.activeSceneMode == "LIVE") {
            vPipe.setBitrateOnFly(activeBitrateBps)
        }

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
            DiagnosticsLogger.log(
                "THERMAL",
                "Manual CFR-Safe Cool Mode enabled from floating menu ($modeTag)."
            )
        } else {
            DiagnosticsLogger.log(
                "THERMAL",
                "Manual Cool Mode disabled from floating menu; restored full ${activeNegotiatedFps} Hz capture & $mbpsTag Mbps."
            )
        }
        pillController?.refreshExpandedControls()
    }

    // === PER-SESSION & PER-CLIENT GUARDED PRIMARY RTMP CALLBACK HANDLERS ===
    private fun onPrimaryConnectionStarted(sessionGen: Long, sourceClient: RtmpClient?) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) {
            return
        }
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
        // 1. Push SPS/PPS/VPS BEFORE flipping rtmpConnected = true
        val sps = cachedSps
        if (sps != null) {
            try {
                sourceClient?.setVideoInfo(
                    ByteBuffer.wrap(sps),
                    cachedPps?.let { ByteBuffer.wrap(it) },
                    cachedVps?.let { ByteBuffer.wrap(it) }
                )
            } catch (_: Exception) {
            }
        }
        // 2. Arm First-Keyframe Connect Gate & request an immediate IDR frame BEFORE accepting live packets
        firstKeyframeGateEnteredElapsedMs = SystemClock.elapsedRealtime()
        awaitingFirstKeyframeOnPrimary = true
        videoPipeline?.requestSyncFrame()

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
        ) {
            return
        }
        lastCallbackBitrateKbps = (bitrate.coerceAtLeast(0L) / 1000L).toInt()
        lastCallbackBitrateElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun onPrimaryConnectionFailed(sessionGen: Long, sourceClient: RtmpClient?, reason: String) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) {
            return
        }
        scheduleSilentReconnect(reason, sessionGen)
    }

    private fun onPrimaryDisconnect(sessionGen: Long, sourceClient: RtmpClient?) {
        if (!shouldAcceptConnectionCallback(broadcastActive, sessionGen, connectionSessionGen.get()) ||
            sourceClient !== rtmpClient
        ) {
            return
        }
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
        ) {
            return
        }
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

    // === NOTIFICATION & WIFI LOW-LATENCY LOCK HELPERS (ZERO PARTIAL_WAKE_LOCK FOR PLAY VITALS) ===
    private fun acquireWifiLowLatencyLock() {
        try {
            if (wifiLock?.isHeld == true) return
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "SolStreamStudio::LowLatencyWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "SolStream Live Broadcast",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active gaming live stream & quick controls"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)

            val reconnCh = NotificationChannel(
                RECONNECT_CHANNEL_ID,
                "Stream Recovery Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "1-tap reconnect alert if Android closes SolStream or stops screen capture"
                setShowBadge(false)
            }
            nm.createNotificationChannel(reconnCh)
        }
    }

    private fun buildStreamNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 10, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(this, SolStreamService::class.java).apply { action = ACTION_TOGGLE_MIC_MUTE }
        val mutePending = PendingIntent.getService(
            this, 11, muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val brbIntent = Intent(this, SolStreamService::class.java).apply { action = ACTION_TOGGLE_BRB }
        val brbPending = PendingIntent.getService(
            this, 12, brbIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val clipIntent = Intent(this, SolStreamService::class.java).apply { action = ACTION_MARK_CLIP }
        val clipPending = PendingIntent.getService(
            this, 13, clipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        // Exactly 3 safe notification actions (Mute Mic, Scene/BRB, ★ Clip) — no accidental Stop in shade
        return builder
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentTitle("SolStream Studio • ${DiagnosticsLogger.ENGINE_VERSION}")
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Mute Mic", mutePending).build())
            .addAction(Notification.Action.Builder(null, "Scene/BRB", brbPending).build())
            .addAction(Notification.Action.Builder(null, "★ Clip", clipPending).build())
            .build()
    }

    private fun updateStreamNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildStreamNotification(text))
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_START_STREAM = "com.solgaming.solstreamstudio.ACTION_START_STREAM"
        const val ACTION_STOP_STREAM = "com.solgaming.solstreamstudio.ACTION_STOP_STREAM"
        const val ACTION_START_BENCHMARK = "com.solgaming.solstreamstudio.ACTION_START_BENCHMARK"
        const val ACTION_TOGGLE_MIC_MUTE = "com.solgaming.solstreamstudio.ACTION_TOGGLE_MIC_MUTE"
        const val ACTION_TOGGLE_BRB = "com.solgaming.solstreamstudio.ACTION_TOGGLE_BRB"
        const val ACTION_MARK_CLIP = "com.solgaming.solstreamstudio.ACTION_MARK_CLIP"
        const val ACTION_START_SQUAD_VOICE_ONLY = "com.solgaming.solstreamstudio.ACTION_START_SQUAD_VOICE_ONLY"
        const val ACTION_STOP_SQUAD_VOICE_ONLY = "com.solgaming.solstreamstudio.ACTION_STOP_SQUAD_VOICE_ONLY"
        const val ACTION_TOGGLE_SQUAD_FRIENDS_MUTE = "com.solgaming.solstreamstudio.ACTION_TOGGLE_SQUAD_FRIENDS_MUTE"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "solstream_live_channel"
        private const val RECONNECT_CHANNEL_ID = "solstream_reconnect_channel"
        private const val NOTIF_ID = 1001
        private const val RECONNECT_NOTIF_ID = 1002
        internal const val FIRST_KEYFRAME_GATE_TIMEOUT_MS = 2_500L

        internal const val HARDWARE_HEALTH_POLL_INTERVAL_MS = 10_000L
        internal const val BYPASS_PD_START_RECHECK_WINDOW_MS = 30_000L

        internal const val SOL_TEMP_GUARD_ENTRY_STREAK_TICKS = 3      // 3 x 2s = 6s entry dwell
        internal const val SOL_TEMP_GUARD_EXIT_QP_STREAK_TICKS = 3    // 3 x 2s = 6s sustained QP >= 22 exit
        internal const val SOL_TEMP_GUARD_MIN_HOLD_MS = 90_000L       // 90s minimum hold once engaged (except < MODERATE)
        internal const val SOL_TEMP_GUARD_MAX_ENTRY_QUEUE_FRAMES = 20 // never engage during Wi-Fi queue buildup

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
            "TOP_RIGHT",
            "TOP_RIGHT_SMALL",
            "TOP_RIGHT_LARGE",
            "CENTER_BOX",
            "KEYBOARD",
            "TOP_LEFT",
            "BOTTOM_LEFT",
            "BOTTOM_RIGHT"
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

        val isSquadActive: Boolean
            get() = instance?.squadVoiceEngine?.isActive == true

        val isSquadVoiceOnly: Boolean
            get() = instance?.squadVoiceOnlyActive == true

        val isSquadFriendsMuted: Boolean
            get() = instance?.squadVoiceEngine?.friendsMuted == true

        val squadRemoteCount: Int
            get() = instance?.squadVoiceEngine?.remoteParticipantCount ?: 0

        val squadStatusText: String
            get() = instance?.squadVoiceEngine?.statusText ?: "Squad OFF"

        fun cancelReconnectPromptIfVisible(context: Context) {
            try {
                (context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .cancel(RECONNECT_NOTIF_ID)
            } catch (_: Exception) {
            }
            instance?.let { svc ->
                svc.mainHandler.post { svc.pillController?.dismissKillRecoveryBanner() }
            }
        }

        /**
         * 10-second full hardware health polling gate (v1.6.7+):
         * Cuts BatteryManager + ActivityManager.getMemoryInfo Binder IPCs by -80%..90% while keeping
         * network queue, Ping Guard ABR, and thermal status checks on the fast 2s cadence.
         */
        internal fun shouldPollFullHardwareHealth(
            lastPollElapsedMs: Long,
            nowElapsedMs: Long,
            intervalMs: Long = HARDWARE_HEALTH_POLL_INTERVAL_MS
        ): Boolean {
            if (lastPollElapsedMs <= 0L) return true
            return (nowElapsedMs - lastPollElapsedMs) >= intervalMs
        }

        /**
         * Corrects Samsung Game Booster's brief dashboard-foreground "AC Fast Power" reading once
         * the player switches back into their game and USB-PD Bypass Charging engages within 30s.
         * Never alters genuine "Battery" starts.
         */
        internal fun shouldPromoteStartPowerToBypassPd(
            currentStartLabel: String,
            livePowerLabel: String,
            elapsedSinceStartMs: Long
        ): Boolean {
            if (elapsedSinceStartMs !in 0L..BYPASS_PD_START_RECHECK_WINDOW_MS) return false
            if (currentStartLabel == livePowerLabel) return false
            return currentStartLabel == "AC Fast Power" &&
                livePowerLabel == "Bypass Charging (USB-PD)"
        }

        /**
         * Stage 1 SolTempGuard™ Predictive QP-Saturated Cushion (v1.6.8 anti-flap hysteresis):
         * - Immediate release if Stage 2 Cool Mode activates, thermal drops below MODERATE, or avgQp is unavailable (Android 10-12).
         * - Entry requires 3 consecutive 2s ticks (6s) of MODERATE+ && headroom >= 0.88 && avgQp in 1..15 && LIVE scene
         *   && sendQueueFrames <= 20 && activeBitrateBps > cushionedCeilingBps (never triggers while ABR is already lower).
         * - Once engaged, holds for at least 90s (except immediate < MODERATE cool release), then exits only if
         *   headroom < 0.82 or avgQp >= 22 persists for 3 consecutive 2s ticks (6s).
         */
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
            if (severeCoolModeActive || thermalStatus < PowerManager.THERMAL_STATUS_MODERATE || avgQp !in 1..63) {
                return SolTempGuardState()
            }

            if (!state.active) {
                val entryOk = isLiveScene &&
                    headroomRatio >= 0.88f &&
                    avgQp <= 15 &&
                    sendQueueFrames <= SOL_TEMP_GUARD_MAX_ENTRY_QUEUE_FRAMES &&
                    activeBitrateBps > cushionedCeilingBps
                if (!entryOk) {
                    return SolTempGuardState()
                }
                val nextStreak = state.entryStreak + 1
                return if (nextStreak >= SOL_TEMP_GUARD_ENTRY_STREAK_TICKS) {
                    SolTempGuardState(
                        active = true,
                        enteredElapsedMs = nowElapsedMs,
                        entryStreak = 0,
                        highQpStreak = 0
                    )
                } else {
                    SolTempGuardState(
                        active = false,
                        enteredElapsedMs = 0L,
                        entryStreak = nextStreak,
                        highQpStreak = 0
                    )
                }
            }

            val nextHighQpStreak = if (avgQp >= 22) state.highQpStreak + 1 else 0
            val holdElapsedMs = (nowElapsedMs - state.enteredElapsedMs).coerceAtLeast(0L)
            val minHoldMet = holdElapsedMs >= SOL_TEMP_GUARD_MIN_HOLD_MS
            val shouldRelease = minHoldMet &&
                (headroomRatio < 0.82f || nextHighQpStreak >= SOL_TEMP_GUARD_EXIT_QP_STREAK_TICKS)
            return if (shouldRelease) {
                SolTempGuardState()
            } else {
                state.copy(
                    active = true,
                    entryStreak = 0,
                    highQpStreak = nextHighQpStreak
                )
            }
        }

        /**
         * Prevents thermal ceiling release from spiking bitrate upward over an active Ping Guard ABR throttle:
         * when ABR is enabled, only restore immediately if bitrate was actually capped by the previous thermal ceiling.
         */
        internal fun shouldRestoreBitrateOnThermalCeilingRelease(
            adaptiveBitrateEnabled: Boolean,
            activeBitrateBps: Int,
            prevCeilingBps: Int,
            droppedDelta: Long,
            qFrames: Int
        ): Boolean {
            if (!adaptiveBitrateEnabled) return true
            val wasThermalCapped = activeBitrateBps >= (prevCeilingBps - 100_000)
            return wasThermalCapped && droppedDelta == 0L && qFrames <= 5
        }

        /**
         * Unified Thermal Bitrate Ceiling Calculator (v1.6.6+):
         * Routes BOTH Stage 1 SolTempGuard™ (-15%) and Stage 2 CFR-Safe Cool Mode (-35% on 60 FPS,
         * -25% on native 30 FPS) into activeThermalCeilingBps so Ping Guard ABR 2.0 never fights cooling.
         */
        internal fun computeThermalBitrateCeilingBps(
            maxConfiguredBps: Int,
            minAbrFloorBps: Int,
            native30FloorBps: Int,
            activeNegotiatedFps: Int,
            coolModeActive: Boolean,
            tempGuardActive: Boolean
        ): Int {
            return when {
                coolModeActive && activeNegotiatedFps > 30 ->
                    max(minAbrFloorBps, (maxConfiguredBps * 65) / 100)
                coolModeActive -> {
                    if (maxConfiguredBps > native30FloorBps) {
                        max(native30FloorBps, (maxConfiguredBps * 75) / 100)
                    } else {
                        maxConfiguredBps
                    }
                }
                tempGuardActive ->
                    max(minAbrFloorBps, (maxConfiguredBps * 85) / 100)
                else -> maxConfiguredBps
            }
        }

        /**
         * Distinguishes offline device DNS failures (Wi-Fi died before 5G took over) from genuine
         * YouTube Primary ingest failures so offline retries never falsely lock onto Backup Server.
         */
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

        /**
         * First-Keyframe Connect Gate release decision:
         * Opens immediately on a verified keyframe, or fails open after 2.5s so exotic/AV1
         * encoders can never stall black.
         */
        internal fun shouldReleaseFirstKeyframeGate(
            isKeyFrame: Boolean,
            elapsedWaitingMs: Long
        ): Boolean {
            return isKeyFrame || elapsedWaitingMs >= FIRST_KEYFRAME_GATE_TIMEOUT_MS
        }

        /**
         * Zero-allocation keyframe detector resilient against buggy MediaTek/OEM MediaCodec
         * drivers that omit MediaCodec.BUFFER_FLAG_KEY_FRAME: checks the flag bitmask first,
         * then peeks up to 256 bytes of Annex-B NAL headers without mutating buffer position.
         */
        internal fun isKeyFrameByFlagOrNal(
            buf: ByteBuffer,
            info: MediaCodec.BufferInfo,
            codec: VideoCodec
        ): Boolean {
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
        ): Boolean {
            return requestingThrottleOff &&
                autoThermalActive &&
                currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        }

        internal fun formatCompactCornerShortTag(corner: String): String {
            return when (corner.trim().uppercase(Locale.US)) {
                "TOP_LEFT" -> "TL"
                "BOTTOM_LEFT" -> "BL"
                "BOTTOM_RIGHT" -> "BR"
                else -> "TR"
            }
        }

        internal fun formatCompactShortsAnchorTag(anchor: String): String {
            return if (anchor.trim().equals("ABOVE_CHAT", ignoreCase = true)) "Pos:ABOVE" else "Pos:CENTER"
        }

        internal fun formatCompactShortsMinimapLoupeTag(
            loupe: String,
            suppressedByShield: Boolean = false
        ): String {
            val norm = loupe.trim().uppercase(Locale.US)
            if (norm == "OFF") return "MapL:OFF"
            if (suppressedByShield) return "MapL:SHIELD"
            return when (norm) {
                "TOP_LEFT" -> "MapL:TL"
                else -> "MapL:TR"
            }
        }

        internal fun formatCompactShortsScoreLoupeTag(loupe: String): String {
            return when (loupe.trim().uppercase(Locale.US)) {
                "TOP_LEFT_FEED" -> "FeedL:TL+K"
                "TOP_LEFT" -> "FeedL:TL"
                "TOP_CENTER" -> "FeedL:TC"
                else -> "FeedL:OFF"
            }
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
                    s.shortsMinimapLoupe,
                    s.minimapShieldEnabled,
                    s.minimapShieldCorner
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
                if (s.shortsHeaderLayout) {
                    parts.add("ShortsHeader")
                }
            }
            return if (parts.isEmpty()) "None" else parts.joinToString(" + ")
        }

        internal fun saveReportToLocalArchive(context: Context, header: String, body: String) =
            SolReportArchiveStore.saveReport(context, header, body)

        internal fun loadLocalReportArchive(context: Context): List<Pair<String, String>> =
            SolReportArchiveStore.loadReports(context)

        internal fun clearLocalReportArchive(context: Context) =
            SolReportArchiveStore.clearReports(context)

        /**
         * Network-Adaptive RTMP Write Chunk Size:
         * 65,535 bytes (64 KB) on Wi-Fi/Ethernet for major broadcast ingests (YouTube, Twitch, Kick)
         * 4,096 bytes (4 KB) on Mobile Data/Cellular AND unknown custom RTMP relays
         */
        internal fun resolveAdaptiveRtmpChunkSize(
            isWifiOrEthernet: Boolean,
            endpointUrl: String
        ): Int {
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
        ): Boolean {
            return isBroadcastActive && !isTargetStopped && callbackGen == currentGen
        }

        internal fun isQueueCalmForAbrRecovery(
            qFrames: Int,
            qBytes: Long,
            droppedDelta: Int
        ): Boolean {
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

/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

data class MicCalibrationAdvice(
    val measuredNoiseFloorDb: Int,
    val measuredSpeechRmsDb: Int,
    val measuredPeakDb: Int,
    val recommendedGainPercent: Int,
    val recommendedHpfHz: Int,
    val recommendedNoiseMode: String,
    val recommendedNoiseLevel: Int,
    val recommendedPreset: String,
    val recommendDeEsser: Boolean,
    val recommendSlowAgc: Boolean,
    val plainSummary: String
) {
    fun applyTo(base: StreamSettings): StreamSettings {
        val withPreset = MicDspProcessor.applyPresetToSettings(base, recommendedPreset)
        val defaultProfileHpf = KeystoreVault.resolveDefaultHpfForProfile(withPreset.voiceGenderProfile)
        return withPreset.copy(
            micGainPercent = recommendedGainPercent,
            hpfCutoffHz = recommendedHpfHz,
            hpfAutoMode = (recommendedHpfHz == defaultProfileHpf),
            noiseSuppressMode = recommendedNoiseMode,
            rnnoiseLevel = recommendedNoiseLevel,
            deEsserEnabled = recommendDeEsser,
            slowAgcEnabled = recommendSlowAgc
        )
    }
}

/**
 * Per-session exact-launched worker completion barrier.
 * Ensures shared AudioRecord / MicDspProcessor / AAC MediaCodec resources are released
 * strictly ONCE and ONLY after ALL launched audio workers (SolFloatAudioMixer + SolAacDrain)
 * have fully exited their finally blocks.
 */
internal class AudioWorkerBarrier {
    private var activeWorkers = 0
    private var releaseRequested = false
    private var released = false

    @Synchronized
    fun registerWorker() {
        activeWorkers++
    }

    @Synchronized
    fun onWorkerExited(): Boolean {
        if (activeWorkers > 0) activeWorkers--
        if (activeWorkers == 0 && releaseRequested && !released) {
            released = true
            return true
        }
        return false
    }

    @Synchronized
    fun requestRelease(): Boolean {
        releaseRequested = true
        if (activeWorkers == 0 && !released) {
            released = true
            return true
        }
        return false
    }

    @Synchronized
    fun activeWorkerCount(): Int = activeWorkers

    @Synchronized
    fun isReleased(): Boolean = released
}

/**
 * Zero-allocation, phase-continuous causal linear resampler for strict OEM microphone HALs
 * that reject 48 kHz capture and only expose 44.1 kHz or 16 kHz PCM_16BIT.
 */
internal class LinearMonoResampler48k(val sourceRateHz: Int) {
    val sourceSamplesPer10ms: Int = max(1, (sourceRateHz * 10) / 1000)
    val causalDelayInputSamples: Int = 1
    private var prevTailSample: Float = 0.0f
    private var initialized: Boolean = false

    fun reset() {
        prevTailSample = 0.0f
        initialized = false
    }

    fun resample10msPcm16To480Float(srcPcm16: ShortArray, validSamples: Int, dest480: FloatArray) {
        if (validSamples <= 0) {
            dest480.fill(0f)
            return
        }
        val n = sourceSamplesPer10ms.coerceAtMost(srcPcm16.size)
        val safeValid = validSamples.coerceIn(0, n)
        val invScale = 1.0f / 32768.0f
        if (!initialized) {
            prevTailSample = if (safeValid > 0) srcPcm16[0] * invScale else 0.0f
            initialized = true
        }
        val step = n.toDouble() / SolDualAudioEngine.MONO_SAMPLES_PER_10MS.toDouble()
        for (outIdx in 0 until SolDualAudioEngine.MONO_SAMPLES_PER_10MS) {
            val pos = outIdx * step
            val idx = pos.toInt().coerceIn(0, n - 1)
            val frac = (pos - idx).toFloat()
            val s0 = if (idx == 0) {
                prevTailSample
            } else if (idx - 1 < safeValid) {
                srcPcm16[idx - 1] * invScale
            } else {
                0.0f
            }
            val s1 = if (idx < safeValid) srcPcm16[idx] * invScale else 0.0f
            dest480[outIdx] = s0 + frac * (s1 - s0)
        }
        prevTailSample = if (n - 1 < safeValid) srcPcm16[n - 1] * invScale else 0.0f
    }
}

/**
 * SolSync™ Zero-Allocation Post-Mix Master Stereo FIFO & Sub-Sample Linear PLL:
 * Accepts fixed 480-stereo-frame blocks from the limiter, applies imperceptible ±1 sample
 * linear interpolation (0.104% / 1.8 cents per 960 samples, C0 boundary-continuous across frames),
 * and drains strictly aligned 480-stereo-frame (10 ms) blocks into the AAC encoder.
 */
internal class SolMasterSyncFifo {
    private val cap = 2048
    private val mask = cap - 1
    private val ringL = FloatArray(cap)
    private val ringR = FloatArray(cap)
    private var readPos = 0
    private var writePos = 0
    private var count = 0
    private var prevL = 0.0f
    private var prevR = 0.0f
    private var initialized = false

    fun reset() {
        readPos = 0
        writePos = 0
        count = 0
        prevL = 0.0f
        prevR = 0.0f
        initialized = false
    }

    fun availableFrames(): Int = count

    fun pushBlockWithSlip(inL: FloatArray, inR: FloatArray, inCount: Int, deltaSamples: Int) {
        if (inCount <= 0) return
        val safeDelta = deltaSamples.coerceIn(-1, 1)
        val outCount = (inCount + safeDelta).coerceAtLeast(1)
        if (!initialized) {
            prevL = inL[0]
            prevR = inR[0]
            initialized = true
        }

        if (safeDelta == 0) {
            for (i in 0 until inCount) {
                pushOne(inL[i], inR[i])
            }
        } else {
            val scale = inCount.toDouble() / outCount.toDouble()
            for (outIdx in 0 until outCount) {
                val pos = (outIdx + 1) * scale - 1.0
                val sL: Float
                val sR: Float
                if (pos < 0.0) {
                    val t = (pos + 1.0).toFloat().coerceIn(0.0f, 1.0f)
                    sL = prevL + t * (inL[0] - prevL)
                    sR = prevR + t * (inR[0] - prevR)
                } else {
                    val i0 = pos.toInt().coerceIn(0, inCount - 1)
                    val i1 = min(inCount - 1, i0 + 1)
                    val frac = (pos - i0).toFloat().coerceIn(0.0f, 1.0f)
                    sL = inL[i0] + frac * (inL[i1] - inL[i0])
                    sR = inR[i0] + frac * (inR[i1] - inR[i0])
                }
                pushOne(sL, sR)
            }
        }
        prevL = inL[inCount - 1]
        prevR = inR[inCount - 1]
    }

    private fun pushOne(l: Float, r: Float) {
        if (count >= cap) {
            readPos = (readPos + 1) and mask
            count--
        }
        ringL[writePos] = l
        ringR[writePos] = r
        writePos = (writePos + 1) and mask
        count++
    }

    fun popFrame480(outL: FloatArray, outR: FloatArray): Boolean {
        val n = SolDualAudioEngine.MONO_SAMPLES_PER_10MS
        if (count < n) return false
        for (i in 0 until n) {
            outL[i] = ringL[readPos]
            outR[i] = ringR[readPos]
            readPos = (readPos + 1) and mask
        }
        count -= n
        return true
    }
}

class SolDualAudioEngine(private val context: Context) {

    @Volatile var isRunning = false
        private set

    // Optional startup handshake gate (default true for backwards compatibility; Service toggles around RTMPS connect)
    @Volatile var rtmpHandshakeReady = true

    // Live-adjustable mixer & game soundstage states (Up to 250% Game & Mic Boost)
    @Volatile var gameGainLinear = 1.0f
    @Volatile var gameStreamMuted = false
    @Volatile var vadDuckingAmount = 0.0f
    @Volatile var micSyncDelayMs = 0
    @Volatile var streamSceneIsLive = true

    // Stackable Stereo Game Soundstage states (Stream-Only — never alters user earphones)
    @Volatile var gameCinemaWideEnabled = false
    @Volatile var gameSubPunchEnabled = false
    @Volatile var gameFootstepFocusEnabled = false
    @Volatile var gameBlastTamerEnabled = false

    @Volatile var gameAudioActive = false
        private set
    @Volatile var gameAudioReceivingSignal = false
        private set
    @Volatile var lastGamePeakDb: Float = -90f
        private set
    @Volatile var lastMasterLufsDb: Float = -14.0f
        private set

    // Active DSP/Mixer compute-time telemetry (excludes blocking AudioRecord.read() wait; preserved across stop)
    @Volatile var recentAudioMixMs: Float = 0f
        private set
    @Volatile var sessionAvgAudioMixMs: Float = 0f
        private set
    @Volatile var sessionPeakAudioMixMs: Float = 0f
        private set
    @Volatile var micHalShiftCount: Int = 0
        private set

    @Volatile var micStatusText = "MIC IDLE"
        private set
    @Volatile var routedMicLabel = "Auto (Phone Studio)"
        private set
    @Volatile var shortMicPillLabel = "Phone Studio"
        private set
    @Volatile var activeAcousticModeLabel = HardwareAcousticMode.PHONE_STUDIO.title
        private set

    @Volatile var onFatalAudioError: ((String) -> Unit)? = null

    val micDsp = MicDspProcessor(SAMPLE_RATE)

    private var activeMicDeviceId: Int = -1
    private var activeMicAudioSource: Int = 0
    private var activeHwNsEnabled: Boolean = false
    private var activeSpeakerAecEnabled: Boolean = false
    @Volatile private var effectiveSpeakerAecActive: Boolean = false
    @Volatile private var pendingMicRouteRefresh = false
    @Volatile private var fastBtEscapeReverifyRequested = false

    private val cleanupLock = Any()
    private val halStateLock = Any()
    private val fatalErrorReported = AtomicBoolean(false)
    @Volatile private var activeWorkerBarrier: AudioWorkerBarrier? = null

    @Volatile private var micSession: OpenedMicSession? = null
    @Volatile private var gameRecord: AudioRecord? = null
    @Volatile private var gameRecordIsPcm16: Boolean = false
    @Volatile private var aacCodec: MediaCodec? = null
    private var mixerThread: Thread? = null
    private var drainThread: Thread? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null

    // Thread-safe live HAL sample-rate & 5-minute log throttling state
    private var lastObservedHalRateHz: Int = -1
    private var lastHalShiftLogMonoMs: Long = 0L
    @Volatile private var liveCallbackSilenced: Boolean? = null

    // State deduplication for [MIC_OK] logging (zero 60-second reopen loops on 16 kHz HAL match locks)
    private var lastLoggedMicSessionId: Int = -1
    private var lastLoggedMicRoute: String = ""
    private var lastLoggedMicSilenced: Boolean? = null
    private var didClearPreferredDeviceForHalRate: Boolean = false

    private var tpdfSeed: Int = 0x6D2B79F5

    // 64-bit Stereo Biquad for Game Sub-Punch (62 Hz), Dual-Band Footstep Focus, SolPocket™ & SolLUFS™ K-Weighting
    private class StereoBiquad64 {
        var b0 = 1.0; var b1 = 0.0; var b2 = 0.0
        var a1 = 0.0; var a2 = 0.0
        var z1L = 0.0; var z2L = 0.0
        var z1R = 0.0; var z2R = 0.0

        fun configureRaw(b0In: Double, b1In: Double, b2In: Double, a1In: Double, a2In: Double) {
            b0 = b0In; b1 = b1In; b2 = b2In
            a1 = a1In; a2 = a2In
        }

        fun configurePeaking(freqHz: Double, q: Double, gainDb: Double) {
            val amp = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz / SAMPLE_RATE.toDouble()
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / amp
            if (a0 <= 1e-9) return
            b0 = (1.0 + alpha * amp) / a0
            b1 = (-2.0 * cosW) / a0
            b2 = (1.0 - alpha * amp) / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha / amp) / a0
        }

        fun configureBandPass(freqHz: Double, q: Double) {
            val w0 = 2.0 * PI * freqHz / SAMPLE_RATE.toDouble()
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            if (a0 <= 1e-9) return
            b0 = alpha / a0
            b1 = 0.0
            b2 = -alpha / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun processL(x: Float): Float {
            val xd = x.toDouble()
            var y = b0 * xd + z1L
            if (!y.isFinite() || abs(y) < 1e-24) y = 0.0
            z1L = b1 * xd - a1 * y + z2L
            z2L = b2 * xd - a2 * y
            if (!z1L.isFinite() || abs(z1L) < 1e-24) z1L = 0.0
            if (!z2L.isFinite() || abs(z2L) < 1e-24) z2L = 0.0
            return y.toFloat()
        }

        fun processR(x: Float): Float {
            val xd = x.toDouble()
            var y = b0 * xd + z1R
            if (!y.isFinite() || abs(y) < 1e-24) y = 0.0
            z1R = b1 * xd - a1 * y + z2R
            z2R = b2 * xd - a2 * y
            if (!z1R.isFinite() || abs(z1R) < 1e-24) z1R = 0.0
            if (!z2R.isFinite() || abs(z2R) < 1e-24) z2R = 0.0
            return y.toFloat()
        }

        fun reset() {
            z1L = 0.0; z2L = 0.0
            z1R = 0.0; z2R = 0.0
        }
    }

    // Phase-safe 62 Hz Sub-Bass Band-Pass (+0.42f [+3.0 dB] when silent, ducks to 0.0f when speaking)
    private val gameSubBandExtractor = StereoBiquad64().apply { configureBandPass(62.0, 0.75) }
    // Dual-Band Footstep Focus: 250 Hz indoor boot thump (+1.6 dB) + side-weighted 2,450 Hz tactical crunch + Sonar Lift
    private val gameFootstepLowThumpFilter = StereoBiquad64().apply { configurePeaking(250.0, 1.35, 1.6) }
    private val gameFootstepBandExtractor = StereoBiquad64().apply { configureBandPass(2450.0, 1.05) }
    // SolPocket™ Dynamic Vocal-Pocket Extractor (450..2800 Hz: f0 = 1122.5 Hz, Q = 0.4777)
    private val gameVocalPocketExtractor = StereoBiquad64().apply { configureBandPass(1122.5, 0.4777) }

    // SolLUFS™ Official ITU-R BS.1770-4 / BS.1770-5 48 kHz K-Weighting Cascade (Stage 1 Shelf + Stage 2 RLB HPF)
    private val kWeightPreShelf = StereoBiquad64().apply {
        configureRaw(
            b0In = 1.53512485958697,
            b1In = -2.69169618940638,
            b2In = 1.19839281085285,
            a1In = -1.69065929318241,
            a2In = 0.73248077421585
        )
    }
    private val kWeightRlbHpf = StereoBiquad64().apply {
        configureRaw(
            b0In = 1.0,
            b1In = -2.0,
            b2In = 1.0,
            a1In = -1.99004745483398,
            a2In = 0.99007225036621
        )
    }

    private var sideLowPassState = 0.0f
    private var rawGameBlastEnv = 0.0f
    private var gameBlastGain = 1.0f
    private var subPunchVoiceGainSmooth = 0.0f
    private var sonarFootstepExtraLiftSmooth = 0.0f

    // 64-sample Look-Ahead 4x Cubic Inter-Sample Peak Limiter state (-1.16 dBTP ceiling)
    private val lookAheadFrames = 64
    private val lookAheadBufL = FloatArray(lookAheadFrames)
    private val lookAheadBufR = FloatArray(lookAheadFrames)
    private var lookAheadIdx = 0
    private var prevSampleL0 = 0f; private var prevSampleL1 = 0f; private var prevSampleL2 = 0f
    private var prevSampleR0 = 0f; private var prevSampleR1 = 0f; private var prevSampleR2 = 0f
    private var limiterEnvGain = 1.0f

    // SolSync™ Post-Mix Master FIFO
    private val masterSyncFifo = SolMasterSyncFifo()

    private fun reportFatalAudioErrorOnce(msg: String) {
        if (fatalErrorReported.compareAndSet(false, true)) {
            onFatalAudioError?.invoke(msg)
        }
    }

    fun updateLiveSettings(s: StreamSettings) {
        val routedOverride = micSession?.record?.routedDevice
        val detectedMode = detectHardwareAcousticMode(context, s.micDeviceId, s.speakerAecEnabled, routedOverride)
        val newEffectiveAec = computeEffectiveSpeakerAec(context, s.speakerAecEnabled, s.micDeviceId, routedOverride)

        micDsp.applyHardwareAcousticMode(detectedMode)
        activeAcousticModeLabel = detectedMode.title
        micDsp.applySettings(s)

        gameGainLinear = (s.gameGainPercent.coerceIn(0, 250)) / 100.0f
        vadDuckingAmount = (s.vadDuckingPercent.coerceIn(0, 80)) / 100.0f
        micSyncDelayMs = s.micSyncDelayMs.coerceIn(0, 200)

        gameCinemaWideEnabled = s.gameCinemaWideEnabled
        gameSubPunchEnabled = s.gameSubPunchEnabled
        gameFootstepFocusEnabled = s.gameFootstepFocusEnabled
        gameBlastTamerEnabled = s.gameBlastTamerEnabled

        val wantHwNs = s.noiseSuppressMode.equals("HW_NS", ignoreCase = true) && s.rnnoiseLevel > 0
        if (s.micDeviceId != activeMicDeviceId ||
            s.micAudioSource != activeMicAudioSource ||
            wantHwNs != activeHwNsEnabled ||
            s.speakerAecEnabled != activeSpeakerAecEnabled ||
            newEffectiveAec != effectiveSpeakerAecActive
        ) {
            activeMicDeviceId = s.micDeviceId
            activeMicAudioSource = s.micAudioSource
            activeHwNsEnabled = wantHwNs
            activeSpeakerAecEnabled = s.speakerAecEnabled
            effectiveSpeakerAecActive = newEffectiveAec
            pendingMicRouteRefresh = true
        }
    }

    fun startStreamingAudio(
        settings: StreamSettings,
        mediaProjection: MediaProjection?,
        originTimeUs: Long,
        onStatusChanged: (() -> Unit)? = null,
        onEncodedAac: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ): Boolean {
        if (isRunning) return false
        stopOfflineMicTestIfActive()
        fatalErrorReported.set(false)
        fastBtEscapeReverifyRequested = false

        lastLoggedMicSessionId = -1
        lastLoggedMicRoute = ""
        lastLoggedMicSilenced = null
        synchronized(halStateLock) {
            lastObservedHalRateHz = -1
            lastHalShiftLogMonoMs = 0L
        }
        micHalShiftCount = 0
        recentAudioMixMs = 0f
        sessionAvgAudioMixMs = 0f
        sessionPeakAudioMixMs = 0f
        liveCallbackSilenced = null
        didClearPreferredDeviceForHalRate = false
        micDsp.activeHalSampleRateHz = SAMPLE_RATE

        val safeSettings = KeystoreVault.enforcePlatformLimits(settings).first
        activeMicDeviceId = safeSettings.micDeviceId
        activeMicAudioSource = safeSettings.micAudioSource
        activeHwNsEnabled = safeSettings.noiseSuppressMode.equals("HW_NS", ignoreCase = true) && safeSettings.rnnoiseLevel > 0
        activeSpeakerAecEnabled = safeSettings.speakerAecEnabled
        effectiveSpeakerAecActive = computeEffectiveSpeakerAec(context, activeSpeakerAecEnabled, activeMicDeviceId)
        updateLiveSettings(safeSettings)
        pendingMicRouteRefresh = false
        gameAudioReceivingSignal = false
        lastGamePeakDb = -90f
        lastMasterLufsDb = -14.0f

        val openedMic = buildMicAudioRecord(
            context = context,
            requestedSource = activeMicAudioSource,
            preferredDeviceId = activeMicDeviceId,
            enableHwNs = activeHwNsEnabled,
            effectiveSpeakerAec = effectiveSpeakerAecActive
        )
        if (openedMic == null) {
            micStatusText = "MIC ERROR"
            DiagnosticsLogger.micStatusLabel = micStatusText
            DiagnosticsLogger.log("AUDIO_ERR", "Could not initialize microphone AudioRecord (tried 48k float, 48k/44.1k/16k PCM16).")
            return false
        }
        micSession = openedMic
        micDsp.activeHalSampleRateHz = openedMic.sampleRateHz
        synchronized(halStateLock) { lastObservedHalRateHz = openedMic.sampleRateHz }
        effectiveSpeakerAecActive = computeEffectiveSpeakerAec(
            context,
            activeSpeakerAecEnabled,
            activeMicDeviceId,
            openedMic.record.routedDevice
        )
        micDsp.platformHwNsAttached = (openedMic.hwNoiseSuppressor != null)
        val initialHwMode = detectHardwareAcousticMode(
            context,
            activeMicDeviceId,
            activeSpeakerAecEnabled,
            openedMic.record.routedDevice
        )
        micDsp.applyHardwareAcousticMode(initialHwMode)
        activeAcousticModeLabel = initialHwMode.title
        micDsp.applySettings(safeSettings)

        if (mediaProjection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val builtGame = buildGameAudioRecord(mediaProjection)
            gameRecord = builtGame?.first
            gameRecordIsPcm16 = builtGame?.second ?: false
            gameAudioActive = (gameRecord != null)
        } else {
            gameRecord = null
            gameRecordIsPcm16 = false
            gameAudioActive = false
        }

        val targetAacBps = (safeSettings.audioBitrateKbps.coerceIn(64, 320)) * 1000
        val configuredAac = createAndConfigureAacEncoder(targetAacBps)
        if (configuredAac == null) {
            releaseMicSafely()
            releaseGameSafely()
            return false
        }
        aacCodec = configuredAac

        val sessionBarrier = AudioWorkerBarrier()
        activeWorkerBarrier = sessionBarrier
        isRunning = true
        registerDynamicAudioRouteWatcher()
        registerLiveRecordingConfigCallback()

        sessionBarrier.registerWorker()
        drainThread = Thread({
            runAacDrainLoop(configuredAac, sessionBarrier, onEncodedAac)
        }, "SolAacDrain").apply { start() }

        sessionBarrier.registerWorker()
        mixerThread = Thread({
            runRealtimeFloatMixLoop(
                codec = configuredAac,
                mediaProjection = mediaProjection,
                originTimeUs = originTimeUs,
                sessionBarrier = sessionBarrier,
                onStatusChanged = onStatusChanged
            )
        }, "SolFloatAudioMixer").apply { start() }

        return true
    }

    /**
     * Event-driven live AudioRecordingCallback (API 24+, zero polling):
     * Detects mid-match 48 kHz <-> 16 kHz HAL shifts (e.g., when CODM team voice chat opens)
     * in 0 ms so SolLuxe™ 3.2's Auto 16 kHz Harmonic Air Restorer engages & releases immediately,
     * and feeds OS silence flips straight into Startup Fast Mic-Reclaim.
     */
    private fun registerLiveRecordingConfigCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        unregisterLiveRecordingConfigCallback()
        try {
            val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    if (!isRunning || configs.isNullOrEmpty()) return
                    val activeSess = micSession ?: return
                    val mySessionId = try { activeSess.record.audioSessionId } catch (_: Exception) { return }
                    val mine = configs.firstOrNull { it.clientAudioSessionId == mySessionId } ?: return
                    liveCallbackSilenced = mine.isClientSilenced
                    val reportedHalRate = try { mine.format.sampleRate } catch (_: Exception) { 0 }
                    val effectiveHal = resolveEffectiveHalSampleRateHz(reportedHalRate, activeSess.sampleRateHz)
                    applyLiveHalSampleRateUpdate(effectiveHal)
                }
            }
            audioRecordingCallback = cb
            am.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }
    }

    private fun unregisterLiveRecordingConfigCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cb = audioRecordingCallback ?: return
        audioRecordingCallback = null
        try {
            val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.unregisterAudioRecordingCallback(cb)
        } catch (_: Exception) {
        }
    }

    /**
     * Hot-switches MicDspProcessor's Auto 16 kHz Air Restorer in 0 ms on every HAL shift,
     * while throttling [MIC_HAL] log lines to once per 5 minutes so Session Notes stay spotless.
     */
    private fun applyLiveHalSampleRateUpdate(effectiveHalRateHz: Int) {
        if (effectiveHalRateHz <= 0) return
        micDsp.activeHalSampleRateHz = effectiveHalRateHz
        var logMsg: String? = null
        synchronized(halStateLock) {
            val prevRate = lastObservedHalRateHz
            if (prevRate <= 0) {
                lastObservedHalRateHz = effectiveHalRateHz
                return
            }
            if (prevRate == effectiveHalRateHz) return
            lastObservedHalRateHz = effectiveHalRateHz

            val shiftedNarrow = effectiveHalRateHz in 8000..24000
            val restoredWide = (prevRate in 8000..24000) && effectiveHalRateHz >= 44100
            if (shiftedNarrow || restoredWide) {
                val shiftNum = micHalShiftCount + 1
                micHalShiftCount = shiftNum
                val nowMs = SystemClock.elapsedRealtime()
                if (shouldLogMicHalShift(nowMs, lastHalShiftLogMonoMs)) {
                    lastHalShiftLogMonoMs = nowMs
                    val countNote = if (shiftNum > 1) " (shift #$shiftNum; logs throttled to 5 min)" else ""
                    logMsg = if (shiftedNarrow) {
                        "Android audio HAL shifted to ${effectiveHalRateHz} Hz (concurrent voice chat) — Auto 16 kHz Harmonic Air Restorer armed$countNote."
                    } else {
                        "Android audio HAL restored to ${effectiveHalRateHz} Hz — full native wideband active$countNote."
                    }
                }
            }
        }
        logMsg?.let { DiagnosticsLogger.log("MIC_HAL", it) }
    }

    /**
     * Watches for hot-plugged Wired/USB-C/Bluetooth headsets AND output headphones so both
     * HardwareAcousticMode AND effectiveSpeakerAec refresh immediately without leaving hardware
     * AEC active on headphones.
     */
    private fun registerDynamicAudioRouteWatcher() {
        try {
            val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (!isRunning || addedDevices.isNullOrEmpty()) return
                    val hasExternalMic = addedDevices.any {
                        it.isSource && (it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_DEVICE)
                    }
                    val routedDev = micSession?.record?.routedDevice
                    val newMode = detectHardwareAcousticMode(context, activeMicDeviceId, activeSpeakerAecEnabled, routedDev)
                    val newEffectiveAec = computeEffectiveSpeakerAec(context, activeSpeakerAecEnabled, activeMicDeviceId, routedDev)
                    micDsp.applyHardwareAcousticMode(newMode)
                    activeAcousticModeLabel = newMode.title
                    if ((hasExternalMic && activeMicDeviceId == -1) || newEffectiveAec != effectiveSpeakerAecActive) {
                        effectiveSpeakerAecActive = newEffectiveAec
                        pendingMicRouteRefresh = true
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (!isRunning || removedDevices.isNullOrEmpty()) return
                    val routedDev = micSession?.record?.routedDevice
                    val newMode = detectHardwareAcousticMode(context, activeMicDeviceId, activeSpeakerAecEnabled, routedDev)
                    val newEffectiveAec = computeEffectiveSpeakerAec(context, activeSpeakerAecEnabled, activeMicDeviceId, routedDev)
                    micDsp.applyHardwareAcousticMode(newMode)
                    activeAcousticModeLabel = newMode.title
                    val removedSource = removedDevices.any { it.isSource }
                    if (removedSource || newEffectiveAec != effectiveSpeakerAecActive) {
                        effectiveSpeakerAecActive = newEffectiveAec
                        pendingMicRouteRefresh = true
                    }
                }
            }
            audioDeviceCallback = cb
            am.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }
    }

    private fun unregisterDynamicAudioRouteWatcher() {
        val cb = audioDeviceCallback ?: return
        audioDeviceCallback = null
        try {
            val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.unregisterAudioDeviceCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun createAndConfigureAacEncoder(bitrateBps: Int): MediaCodec? {
        val hwAacName = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                info.isEncoder &&
                    info.isHardwareAccelerated &&
                    !info.isSoftwareOnly &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }
            }?.name
        } catch (_: Exception) {
            null
        }

        val candidates = buildList {
            if (!hwAacName.isNullOrBlank()) add(hwAacName)
            add("")
        }

        for (name in candidates) {
            for (attempt in 1..2) {
                var codec: MediaCodec? = null
                try {
                    codec = if (name.isNotBlank()) {
                        MediaCodec.createByCodecName(name)
                    } else {
                        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    }
                    val effectiveBps = if (attempt == 1) bitrateBps else min(bitrateBps, 192_000)
                    val aacFormat = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC,
                        SAMPLE_RATE,
                        2
                    ).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, effectiveBps)
                        if (attempt == 1) {
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
                        }
                    }
                    codec.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    val tag = if (name.isNotBlank()) "Hardware ($name)" else "System Default"
                    DiagnosticsLogger.log("AUDIO_ENC", "Configured 48 kHz Stereo AAC-LC encoder at ${effectiveBps / 1000} kbps ($tag).")
                    return codec
                } catch (_: Exception) {
                    try { codec?.release() } catch (_: Exception) {}
                }
            }
        }
        DiagnosticsLogger.log("AUDIO_ERR", "AAC audio encoder failed to initialize.")
        return null
    }

    fun stopStreamingAudio() {
        DiagnosticsLogger.lockFinalMicStatusBeforeStop()
        isRunning = false
        rtmpHandshakeReady = true
        pendingMicRouteRefresh = false
        fastBtEscapeReverifyRequested = false
        liveCallbackSilenced = null
        unregisterLiveRecordingConfigCallback()
        unregisterDynamicAudioRouteWatcher()

        try { micSession?.record?.stop() } catch (_: Exception) {}
        try { gameRecord?.stop() } catch (_: Exception) {}

        val mixerRef = mixerThread
        val drainRef = drainThread
        try { mixerRef?.join(1500) } catch (_: Exception) {}
        try { drainRef?.join(1500) } catch (_: Exception) {}

        if (mixerRef?.isAlive == true || drainRef?.isAlive == true) {
            try { mixerRef?.interrupt() } catch (_: Exception) {}
            try { drainRef?.interrupt() } catch (_: Exception) {}
            try { mixerRef?.join(600) } catch (_: Exception) {}
            try { drainRef?.join(600) } catch (_: Exception) {}
        }

        mixerThread = null
        drainThread = null

        val barrier = activeWorkerBarrier
        if (barrier == null || barrier.requestRelease()) {
            performFinalResourceRelease(barrier)
        } else {
            DiagnosticsLogger.log(
                "AUDIO_STOP_WAIT",
                "Audio worker (${barrier.activeWorkerCount()} active) still winding down after 2.1s; deferring final release until all workers exit."
            )
        }
        micDsp.activeHalSampleRateHz = SAMPLE_RATE
        synchronized(halStateLock) { lastObservedHalRateHz = -1 }
        micStatusText = "MIC STOPPED"
        DiagnosticsLogger.micStatusLabel = micStatusText
    }

    private fun performFinalResourceRelease(barrier: AudioWorkerBarrier?) {
        synchronized(cleanupLock) {
            if (barrier != null && activeWorkerBarrier !== barrier) return
            releaseMicSafely()
            releaseGameSafely()
            micDsp.release()
            val codecRef = aacCodec
            aacCodec = null
            if (codecRef != null) {
                try { codecRef.stop() } catch (_: Exception) {}
                try { codecRef.release() } catch (_: Exception) {}
            }
            if (activeWorkerBarrier === barrier) {
                activeWorkerBarrier = null
            }
        }
    }

    private fun releaseMicSafely() {
        val sess = micSession
        micSession = null
        liveCallbackSilenced = null
        micDsp.platformHwNsAttached = false
        sess?.release()
    }

    private fun releaseGameSafely() {
        val gr = gameRecord
        gameRecord = null
        gameRecordIsPcm16 = false
        gameAudioActive = false
        gameAudioReceivingSignal = false
        try {
            gr?.stop()
            gr?.release()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildGameAudioRecord(mediaProjection: MediaProjection): Pair<AudioRecord, Boolean>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val encodings = listOf(
            AudioFormat.ENCODING_PCM_FLOAT to false,
            AudioFormat.ENCODING_PCM_16BIT to true
        )
        for ((encoding, isPcm16) in encodings) {
            var rec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    encoding
                )
                if (minBuf <= 0) continue

                val bytesPerSample = if (isPcm16) 2 else 4
                val safeMinBuf = minBuf.coerceAtLeast(SAMPLE_RATE * 2 * bytesPerSample / 10)

                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                rec = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(safeMinBuf * 3)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.startRecording()
                    val fmtTag = if (isPcm16) "48 kHz 16-bit PCM fallback" else "48 kHz 32-bit float"
                    DiagnosticsLogger.log("GAME_AUDIO", "Internal stereo game audio capture active ($fmtTag).")
                    return rec to isPcm16
                } else {
                    rec.release()
                }
            } catch (_: Exception) {
                try { rec?.release() } catch (_: Exception) {}
            }
        }
        DiagnosticsLogger.log("GAME_AUDIO_WARN", "Game audio capture unavailable; continuing with Mic.")
        return null
    }

    // === SOLLUXE™ 3.2 + SOLPOCKET™ + SOLLUFS™ (-14 LUFS) + SOLSYNC™ MASTER PLL FLOAT MIXER ===
    private fun runRealtimeFloatMixLoop(
        codec: MediaCodec,
        mediaProjection: MediaProjection?,
        originTimeUs: Long,
        sessionBarrier: AudioWorkerBarrier,
        onStatusChanged: (() -> Unit)?
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

        val appCtx = context.applicationContext ?: context
        var adpfSession: PerformanceHintManager.Session? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val phm = appCtx.getSystemService(PerformanceHintManager::class.java)
                adpfSession = phm?.createHintSession(
                    intArrayOf(Process.myTid()),
                    FRAME_DURATION_US * 1000L
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    try { adpfSession?.setPreferPowerEfficiency(true) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
            }
        }

        val audioManager = try {
            appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        } catch (_: Exception) {
            null
        }

        val micMonoBuf = FloatArray(MONO_SAMPLES_PER_10MS)
        val gamePullBuf = FloatArray(STEREO_SAMPLES_PER_10MS * 2)
        val gamePullShortBuf = ShortArray(STEREO_SAMPLES_PER_10MS * 2)
        val gameFrameBuf = FloatArray(STEREO_SAMPLES_PER_10MS)
        val masterLimitedL = FloatArray(MONO_SAMPLES_PER_10MS)
        val masterLimitedR = FloatArray(MONO_SAMPLES_PER_10MS)
        val fifoOutL = FloatArray(MONO_SAMPLES_PER_10MS)
        val fifoOutR = FloatArray(MONO_SAMPLES_PER_10MS)
        val mixedOutBytes = ByteArray(STEREO_SAMPLES_PER_10MS * 2)
        val mixedOutByteBuf = ByteBuffer.wrap(mixedOutBytes).order(ByteOrder.LITTLE_ENDIAN)

        val ringCap = STEREO_SAMPLES_PER_10MS * 16
        val gameRing = FloatArray(ringCap)
        var ringReadPos = 0
        var ringWritePos = 0
        var ringAvailable = 0

        val maxDelayFrames = 22
        val delayRing = Array(maxDelayFrames) { FloatArray(MONO_SAMPLES_PER_10MS) }
        var delayWriteIdx = 0
        var lastAppliedDelayFrames = 0

        gameSubBandExtractor.reset()
        gameFootstepLowThumpFilter.reset()
        gameFootstepBandExtractor.reset()
        gameVocalPocketExtractor.reset()
        kWeightPreShelf.reset()
        kWeightRlbHpf.reset()
        masterSyncFifo.reset()
        sideLowPassState = 0.0f
        rawGameBlastEnv = 0.0f
        gameBlastGain = 1.0f
        subPunchVoiceGainSmooth = 0.0f
        sonarFootstepExtraLiftSmooth = 0.0f
        lookAheadBufL.fill(0f)
        lookAheadBufR.fill(0f)
        lookAheadIdx = 0
        prevSampleL0 = 0f; prevSampleL1 = 0f; prevSampleL2 = 0f
        prevSampleR0 = 0f; prevSampleR1 = 0f; prevSampleR2 = 0f
        limiterEnvGain = 1.0f

        var duckGainSmooth = 1.0f
        var pocketDuckSmooth = 0.0f
        var gameMuteSmooth = 1.0f
        var wasPocketActive = false

        var lufsEnergyWindow = 0.0467
        var solLufsGainDb = 0.0f
        var solLufsGainSmooth = 1.0f

        val sessionStartMonoMs = SystemClock.elapsedRealtime()
        var hasReceivedRealMicAudio = false
        var startupReclaimAttempts = 0
        var lastStartupReclaimMonoMs = 0L
        var recoverySourceCycleIdx = 0
        var consecutiveFailedSteadyRecoveries = 0

        var consecutiveReadErrors = 0
        var consecutiveExactZeroFrames = 0
        var lastMicRecoveryMonoMs = 0L
        var cachedOsSilencedFlag: Boolean? = null

        var totalInputFramesProcessed = 0L
        var totalMasterFramesEmitted = 0L
        var handshakeGateFrames = 0L
        var smoothedWallDriftUs = 0.0
        var lastQueuedInputPtsUs = -FRAME_DURATION_US
        var inputTransientCodecErrors = 0
        var gameRebuildAttempts = 0
        var lastGameSignalMonoMs = sessionStartMonoMs
        var lastDriftCorrectionFrame = 0L
        var cachedCallMode = AudioManager.MODE_NORMAL
        var wasInPhoneCallInterruption = false
        var postCallSettleUntilMonoMs = 0L
        var consecutiveClutchFrames = 0
        var wasFootstepOn = false
        var wasSubFilterActive = false

        var audioTotalDurNs = 0L
        var audioTotalFrames = 0L
        var audioWindowDurNs = 0L
        var audioWindowFrames = 0
        var audioPeakNs = 0L

        verifyActiveMicConfiguration(micSession, forceLog = true)
        onStatusChanged?.invoke()

        try {
            while (isRunning) {
                val nowMonoMs = SystemClock.elapsedRealtime()

                // Poll AudioManager call mode at 5 Hz (every 200 ms) — cuts Binder IPC by -95% while keeping instant call mute
                if ((totalInputFramesProcessed % 20L) == 0L) {
                    cachedCallMode = try { audioManager?.mode ?: AudioManager.MODE_NORMAL } catch (_: Exception) { AudioManager.MODE_NORMAL }
                }
                val inPhoneCall = (cachedCallMode == AudioManager.MODE_IN_CALL || cachedCallMode == AudioManager.MODE_RINGTONE)
                if (inPhoneCall && !wasInPhoneCallInterruption) {
                    wasInPhoneCallInterruption = true
                    postCallSettleUntilMonoMs = 0L
                    micStatusText = "CALL PRIVACY MUTE"
                    DiagnosticsLogger.micStatusLabel = micStatusText
                    DiagnosticsLogger.log("CALL_SHIELD", "Incoming/active phone call detected — stream mic auto-muted for privacy.")
                    onStatusChanged?.invoke()
                } else if (!inPhoneCall && wasInPhoneCallInterruption) {
                    wasInPhoneCallInterruption = false
                    postCallSettleUntilMonoMs = nowMonoMs + POST_CALL_SETTLE_DELAY_MS
                    pendingMicRouteRefresh = true
                    DiagnosticsLogger.log(
                        "CALL_SHIELD",
                        "Phone call ended — waiting 1.5s for Bluetooth/audio route to settle before restoring 48 kHz studio microphone."
                    )
                }

                val inPostCallSettle = !inPhoneCall && shouldDeferPostCallMicRestore(nowMonoMs, postCallSettleUntilMonoMs)
                if (!inPostCallSettle && postCallSettleUntilMonoMs > 0L) {
                    postCallSettleUntilMonoMs = 0L
                }
                val micHoldSilent = inPhoneCall || inPostCallSettle

                if (pendingMicRouteRefresh && !micHoldSilent && isRunning) {
                    pendingMicRouteRefresh = false
                    didClearPreferredDeviceForHalRate = false
                    fastBtEscapeReverifyRequested = false
                    consecutiveReadErrors = 0
                    consecutiveExactZeroFrames = 0
                    cachedOsSilencedFlag = null
                    liveCallbackSilenced = null
                    synchronized(halStateLock) { lastObservedHalRateHz = -1 }
                    releaseMicSafely()
                    if (!isRunning) break
                    val desiredEffectiveAec = computeEffectiveSpeakerAec(context, activeSpeakerAecEnabled, activeMicDeviceId)
                    effectiveSpeakerAecActive = desiredEffectiveAec
                    val reopened = buildMicAudioRecord(
                        context = context,
                        requestedSource = activeMicAudioSource,
                        preferredDeviceId = activeMicDeviceId,
                        enableHwNs = activeHwNsEnabled,
                        effectiveSpeakerAec = desiredEffectiveAec
                    )
                    if (!isRunning) {
                        reopened?.release()
                        break
                    }
                    if (reopened != null) {
                        micSession = reopened
                        micDsp.activeHalSampleRateHz = reopened.sampleRateHz
                        synchronized(halStateLock) { lastObservedHalRateHz = reopened.sampleRateHz }
                        effectiveSpeakerAecActive = computeEffectiveSpeakerAec(
                            context,
                            activeSpeakerAecEnabled,
                            activeMicDeviceId,
                            reopened.record.routedDevice
                        )
                        micDsp.platformHwNsAttached = (reopened.hwNoiseSuppressor != null)
                        val refreshedMode = detectHardwareAcousticMode(
                            context,
                            activeMicDeviceId,
                            activeSpeakerAecEnabled,
                            reopened.record.routedDevice
                        )
                        micDsp.applyHardwareAcousticMode(refreshedMode)
                        activeAcousticModeLabel = refreshedMode.title
                        verifyActiveMicConfiguration(reopened, forceLog = true)
                    } else {
                        micStatusText = "MIC RETRYING"
                        DiagnosticsLogger.micStatusLabel = micStatusText
                    }
                    onStatusChanged?.invoke()
                }

                // 1. Read 10 ms mono 48 kHz 32-bit float frame from microphone (blocking DMA wait excluded from ADPF work timer)
                val activeMic = micSession
                val micRead = if (micHoldSilent) {
                    try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    micMonoBuf.fill(0f)
                    MONO_SAMPLES_PER_10MS
                } else {
                    activeMic?.readMono48kFrame(micMonoBuf) ?: -1
                }
                if (!isRunning) break

                var micPeakRaw = 0f
                if (micRead > 0 && !micHoldSilent) {
                    for (i in 0 until MONO_SAMPLES_PER_10MS) {
                        val a = abs(micMonoBuf[i])
                        if (a > micPeakRaw) micPeakRaw = a
                    }
                } else {
                    micMonoBuf.fill(0f)
                }

                // Smart Mic Recovery Guard + Startup Fast Mic-Reclaim Probe (event-driven + fallback probe)
                if (!micHoldSilent && isRunning) {
                    val elapsedSinceStartMs = nowMonoMs - sessionStartMonoMs
                    if (micRead <= 0) {
                        val isDeadObj = (micRead == AudioRecord.ERROR_DEAD_OBJECT || micRead == AudioRecord.ERROR_INVALID_OPERATION)
                        consecutiveReadErrors = if (isDeadObj) MIC_RECOVERY_READ_ERROR_FRAMES else (consecutiveReadErrors + 1)
                        consecutiveExactZeroFrames = 0
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    } else if (micPeakRaw == 0.0f) {
                        consecutiveReadErrors = 0
                        consecutiveExactZeroFrames++
                        val cbSilenced = liveCallbackSilenced
                        if (cbSilenced != null) {
                            cachedOsSilencedFlag = cbSilenced
                        } else {
                            val probeEveryFrames = if (!hasReceivedRealMicAudio && elapsedSinceStartMs <= STARTUP_FAST_RECLAIM_WINDOW_MS) {
                                50
                            } else {
                                100
                            }
                            if (consecutiveExactZeroFrames % probeEveryFrames == 0) {
                                val rec = activeMic?.record
                                cachedOsSilencedFlag = if (rec != null) {
                                    findOurRecordingConfiguration(rec)?.isClientSilenced
                                } else {
                                    null
                                }
                            }
                        }
                    } else {
                        hasReceivedRealMicAudio = true
                        consecutiveFailedSteadyRecoveries = 0
                        consecutiveReadErrors = 0
                        consecutiveExactZeroFrames = 0
                        cachedOsSilencedFlag = false
                        liveCallbackSilenced = false
                        if (micStatusText != "MIC OK") {
                            micStatusText = "MIC OK"
                            DiagnosticsLogger.micStatusLabel = "MIC OK ($routedMicLabel)"
                            onStatusChanged?.invoke()
                        }
                    }

                    val elapsedSinceStartupReclaim = if (lastStartupReclaimMonoMs == 0L) {
                        STARTUP_FAST_RECLAIM_COOLDOWN_MS
                    } else {
                        nowMonoMs - lastStartupReclaimMonoMs
                    }
                    val startupFastTrigger = shouldTriggerStartupFastMicReclaim(
                        elapsedSinceStartMs = elapsedSinceStartMs,
                        hasReceivedRealAudio = hasReceivedRealMicAudio,
                        consecutiveReadErrors = consecutiveReadErrors,
                        consecutiveExactZeroFrames = consecutiveExactZeroFrames,
                        osReportedSilenced = cachedOsSilencedFlag,
                        startupReclaimAttempts = startupReclaimAttempts,
                        elapsedSinceLastReclaimMs = elapsedSinceStartupReclaim
                    )

                    val effectiveSteadyCooldownMs = if (consecutiveFailedSteadyRecoveries >= STARTUP_FAST_RECLAIM_MAX_STRIKES) {
                        MIC_RECOVERY_CIRCUIT_BREAKER_COOLDOWN_MS
                    } else {
                        MIC_RECOVERY_COOLDOWN_MS
                    }
                    val elapsedSinceRecovery = if (lastMicRecoveryMonoMs == 0L) {
                        effectiveSteadyCooldownMs
                    } else {
                        nowMonoMs - lastMicRecoveryMonoMs
                    }
                    val steadyTrigger = !startupFastTrigger &&
                        (elapsedSinceRecovery >= effectiveSteadyCooldownMs) &&
                        shouldTriggerMicRecovery(
                            consecutiveReadErrors = consecutiveReadErrors,
                            consecutiveExactZeroFrames = consecutiveExactZeroFrames,
                            osReportedSilenced = cachedOsSilencedFlag,
                            elapsedSinceLastRecoveryMs = elapsedSinceRecovery
                        )

                    if (startupFastTrigger || steadyTrigger) {
                        if (startupFastTrigger) {
                            startupReclaimAttempts++
                            lastStartupReclaimMonoMs = nowMonoMs
                        } else {
                            consecutiveFailedSteadyRecoveries++
                        }
                        lastMicRecoveryMonoMs = nowMonoMs
                        val nextSrc = resolveNextRecoveryAudioSource(
                            requestedSource = activeMicAudioSource,
                            recoveryAttemptIndex = recoverySourceCycleIdx++,
                            effectiveSpeakerAec = effectiveSpeakerAecActive
                        )
                        attemptAutomaticMicRecovery(
                            reasonIsReadError = (consecutiveReadErrors >= 15),
                            overrideAudioSource = nextSrc,
                            isStartupFastReclaim = startupFastTrigger,
                            onStatusChanged = onStatusChanged
                        )
                        consecutiveReadErrors = 0
                        consecutiveExactZeroFrames = 0
                        cachedOsSilencedFlag = null
                    }
                }

                // Start active CPU work timer strictly AFTER blocking mic read & recovery (prevents false ADPF CPU boosts!)
                val dspWorkStartNs = System.nanoTime()

                micDsp.speakerBleedLevel = if (effectiveSpeakerAecActive && !gameStreamMuted) {
                    (rawGameBlastEnv * 1.4f).coerceIn(0f, 1f)
                } else {
                    0f
                }

                // 2. Run 6-Stage 32-bit Float / 64-bit Double SolLuxe™ 3.2 Voice DSP + C 48kHz RNNoise on Mic ONLY
                micDsp.processMonoFrameInPlace(micMonoBuf, MONO_SAMPLES_PER_10MS)

                // 3. Apply Bluetooth / Facecam Mic Sync Delay Ring Buffer (0 - 200 ms)
                val delayFrames = (micSyncDelayMs / 10).coerceIn(0, maxDelayFrames - 1)
                if (delayFrames != lastAppliedDelayFrames) {
                    for (slot in delayRing) slot.fill(0f)
                    delayWriteIdx = 0
                    lastAppliedDelayFrames = delayFrames
                }
                val delayedMono: FloatArray
                if (delayFrames == 0) {
                    delayedMono = micMonoBuf
                } else {
                    System.arraycopy(micMonoBuf, 0, delayRing[delayWriteIdx], 0, MONO_SAMPLES_PER_10MS)
                    val readIdx = (delayWriteIdx - delayFrames + maxDelayFrames) % maxDelayFrames
                    delayedMono = delayRing[readIdx]
                    delayWriteIdx = (delayWriteIdx + 1) % maxDelayFrames
                }

                // 4. Drain available non-blocking stereo game samples into Drift-Locked Circular Ring Buffer
                val activeGame = gameRecord
                if (activeGame != null) {
                    var pullLoops = 0
                    var gameDeadError = false
                    while (pullLoops < 3) {
                        val pulled = if (!gameRecordIsPcm16) {
                            activeGame.read(gamePullBuf, 0, gamePullBuf.size, AudioRecord.READ_NON_BLOCKING)
                        } else {
                            val n = activeGame.read(gamePullShortBuf, 0, gamePullShortBuf.size, AudioRecord.READ_NON_BLOCKING)
                            if (n > 0) {
                                val invScale = 1.0f / 32768.0f
                                for (i in 0 until n) gamePullBuf[i] = gamePullShortBuf[i] * invScale
                            }
                            n
                        }
                        if (pulled == AudioRecord.ERROR_DEAD_OBJECT || pulled == AudioRecord.ERROR_INVALID_OPERATION) {
                            gameDeadError = true
                            break
                        }
                        if (pulled <= 0) break
                        val evenPulled = pulled and 1.inv()
                        for (i in 0 until evenPulled) {
                            val v = gamePullBuf[i]
                            gameRing[ringWritePos] = if (v.isFinite()) v else 0f
                            ringWritePos = (ringWritePos + 1) % ringCap
                        }
                        ringAvailable += evenPulled
                        if (ringAvailable > ringCap) {
                            val overflow = ringAvailable - (STEREO_SAMPLES_PER_10MS * 4)
                            ringReadPos = (ringReadPos + overflow) % ringCap
                            ringAvailable = STEREO_SAMPLES_PER_10MS * 4
                        }
                        pullLoops++
                    }

                    if (gameDeadError) {
                        DiagnosticsLogger.log("GAME_AUDIO_REBUILD", "Game AudioRecord reported dead/invalid state; rebuilding capture...")
                        releaseGameSafely()
                        gameFrameBuf.fill(0f)
                    } else {
                        if (ringAvailable >= STEREO_SAMPLES_PER_10MS * 9 &&
                            totalInputFramesProcessed - lastDriftCorrectionFrame > 25L
                        ) {
                            val nextPos = (ringReadPos + 2) % ringCap
                            gameRing[nextPos] = 0.5f * (gameRing[ringReadPos] + gameRing[nextPos])
                            gameRing[(nextPos + 1) % ringCap] =
                                0.5f * (gameRing[(ringReadPos + 1) % ringCap] + gameRing[(nextPos + 1) % ringCap])
                            ringReadPos = nextPos
                            ringAvailable -= 2
                            lastDriftCorrectionFrame = totalInputFramesProcessed
                        }

                        if (ringAvailable >= STEREO_SAMPLES_PER_10MS) {
                            var peakG = 0f
                            for (i in 0 until STEREO_SAMPLES_PER_10MS) {
                                val s = gameRing[ringReadPos]
                                ringReadPos = (ringReadPos + 1) % ringCap
                                gameFrameBuf[i] = s
                                val a = abs(s)
                                if (a > peakG) peakG = a
                            }
                            ringAvailable -= STEREO_SAMPLES_PER_10MS
                            lastGamePeakDb = MicDspProcessor.linearToDb(peakG)
                            if (peakG > 0.0002f) {
                                gameRebuildAttempts = 0
                                lastGameSignalMonoMs = nowMonoMs
                                if (!gameAudioReceivingSignal) {
                                    gameAudioReceivingSignal = true
                                    onStatusChanged?.invoke()
                                }
                            } else if (nowMonoMs - lastGameSignalMonoMs > 5000L && gameAudioReceivingSignal) {
                                gameAudioReceivingSignal = false
                                onStatusChanged?.invoke()
                            }
                        } else {
                            gameFrameBuf.fill(0f)
                        }
                    }
                } else {
                    gameFrameBuf.fill(0f)
                    if (mediaProjection != null &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        totalInputFramesProcessed > 0 &&
                        (totalInputFramesProcessed % 300L) == 0L &&
                        gameRebuildAttempts < 12 &&
                        isRunning
                    ) {
                        gameRebuildAttempts++
                        val rebuilt = buildGameAudioRecord(mediaProjection)
                        if (rebuilt != null) {
                            gameRecord = rebuilt.first
                            gameRecordIsPcm16 = rebuilt.second
                            gameAudioActive = true
                            onStatusChanged?.invoke()
                        }
                    }
                }

                // 5. SolPocket™ User-Scaled Vocal-Pocket Ducking + Center-Safe Game Soundstage
                val speechNow = micDsp.vadSpeechActive
                val (broadbandDuckDepth, vocalPocketCutFactor) = computeSolPocketDuckParams(vadDuckingAmount)
                val targetDuck = if (speechNow && broadbandDuckDepth > 0.001f) {
                    (1.0f - broadbandDuckDepth).coerceIn(0.45f, 1.0f)
                } else {
                    1.0f
                }
                val duckCoeff = if (targetDuck < duckGainSmooth) 0.14f else 0.025f
                duckGainSmooth += duckCoeff * (targetDuck - duckGainSmooth)

                val targetPocketCut = if (speechNow && vocalPocketCutFactor > 0.001f) vocalPocketCutFactor else 0.0f
                val pocketCoeff = if (targetPocketCut > pocketDuckSmooth) 0.14f else 0.025f
                pocketDuckSmooth += pocketCoeff * (targetPocketCut - pocketDuckSmooth)

                val pocketActiveNow = vocalPocketCutFactor > 0.001f || pocketDuckSmooth > 0.001f
                if (wasPocketActive && !pocketActiveNow) gameVocalPocketExtractor.reset()
                wasPocketActive = pocketActiveNow

                val targetGameMute = if (gameStreamMuted) 0.0f else 1.0f
                gameMuteSmooth += 0.12f * (targetGameMute - gameMuteSmooth)

                val effectiveGameGain = gameGainLinear * duckGainSmooth * gameMuteSmooth
                val wideOn = gameCinemaWideEnabled
                val subOn = gameSubPunchEnabled
                val footOn = gameFootstepFocusEnabled
                val blastOn = gameBlastTamerEnabled

                if (!wideOn) sideLowPassState = 0.0f
                if (!blastOn) gameBlastGain = 1.0f
                if (wasFootstepOn && !footOn) {
                    gameFootstepLowThumpFilter.reset()
                    gameFootstepBandExtractor.reset()
                    sonarFootstepExtraLiftSmooth = 0.0f
                }
                wasFootstepOn = footOn

                val subFilterActiveNow = subOn || subPunchVoiceGainSmooth > 0.001f
                if (wasSubFilterActive && !subFilterActiveNow) gameSubBandExtractor.reset()
                wasSubFilterActive = subFilterActiveNow

                val targetSubVoiceGain = if (!subOn || speechNow) 0.0f else 0.42f
                val targetSonarLift = if (footOn && rawGameBlastEnv < 0.12f) {
                    ((0.12f - rawGameBlastEnv) / 0.12f).coerceIn(0.0f, 1.0f) * 0.25f
                } else {
                    0.0f
                }

                // 6. Mix Stereo Game + Mic -> SolLUFS™ (-14.0 LUFS) -> -3 dBFS Soft-Knee tanh -> 64-Sample 4x Limiter
                var kWeightSumSqL = 0.0
                var kWeightSumSqR = 0.0
                val activeLufsGainTarget = MicDspProcessor.dbToLinear(solLufsGainDb)

                for (sIdx in 0 until MONO_SAMPLES_PER_10MS) {
                    val m = delayedMono[sIdx]
                    val rawGL = gameFrameBuf[sIdx * 2]
                    val rawGR = gameFrameBuf[sIdx * 2 + 1]

                    val rawPeakG = max(abs(rawGL), abs(rawGR))
                    rawGameBlastEnv += (if (rawPeakG > rawGameBlastEnv) 0.08f else 0.0006f) * (rawPeakG - rawGameBlastEnv)

                    var gL = rawGL * effectiveGameGain
                    var gR = rawGR * effectiveGameGain

                    if (pocketActiveNow) {
                        gL -= gameVocalPocketExtractor.processL(gL) * pocketDuckSmooth
                        gR -= gameVocalPocketExtractor.processR(gR) * pocketDuckSmooth
                    }

                    val subRate = if (targetSubVoiceGain < subPunchVoiceGainSmooth) 0.015f else 0.0025f
                    subPunchVoiceGainSmooth += subRate * (targetSubVoiceGain - subPunchVoiceGainSmooth)
                    if (subOn || subPunchVoiceGainSmooth > 0.001f) {
                        gL += gameSubBandExtractor.processL(gL) * subPunchVoiceGainSmooth
                        gR += gameSubBandExtractor.processR(gR) * subPunchVoiceGainSmooth
                    }

                    if (footOn) {
                        gL = gameFootstepLowThumpFilter.processL(gL)
                        gR = gameFootstepLowThumpFilter.processR(gR)

                        val sonarRate = if (targetSonarLift < sonarFootstepExtraLiftSmooth) 0.025f else 0.003f
                        sonarFootstepExtraLiftSmooth += sonarRate * (targetSonarLift - sonarFootstepExtraLiftSmooth)
                        val totalCrunchLift = 0.29f + sonarFootstepExtraLiftSmooth
                        val footBandL = gameFootstepBandExtractor.processL(gL)
                        val footBandR = gameFootstepBandExtractor.processR(gR)
                        val footMid = 0.5f * (footBandL + footBandR) * (0.55f * totalCrunchLift)
                        val footSide = 0.5f * (footBandL - footBandR) * (1.20f * totalCrunchLift)
                        gL += footMid + footSide
                        gR += footMid - footSide
                    }

                    if (wideOn) {
                        val mid = 0.5f * (gL + gR)
                        val side = 0.5f * (gL - gR)
                        sideLowPassState += 0.026f * (side - sideLowPassState)
                        val sideHigh = side - sideLowPassState
                        val widenedSide = (sideLowPassState + (sideHigh * 1.18f)).coerceIn(-0.95f, 0.95f)
                        gL = mid + widenedSide
                        gR = mid - widenedSide
                    }

                    if (blastOn) {
                        val effectiveBlastLevel = max(rawGameBlastEnv, max(abs(gL), abs(gR)) * 0.85f)
                        val blastThresh = 0.42f
                        val targetBlast = if (effectiveBlastLevel > blastThresh) {
                            (blastThresh / effectiveBlastLevel).pow(0.60f).coerceIn(0.38f, 1.0f)
                        } else {
                            1.0f
                        }
                        val blastRate = if (targetBlast < gameBlastGain) 0.08f else 0.0006f
                        gameBlastGain += blastRate * (targetBlast - gameBlastGain)
                        gL *= gameBlastGain
                        gR *= gameBlastGain
                    }

                    val sumL = gL + m
                    val sumR = gR + m
                    val cleanL = if (sumL.isFinite()) sumL else 0.0f
                    val cleanR = if (sumR.isFinite()) sumR else 0.0f

                    val kwL = kWeightRlbHpf.processL(kWeightPreShelf.processL(cleanL))
                    val kwR = kWeightRlbHpf.processR(kWeightPreShelf.processR(cleanR))
                    kWeightSumSqL += kwL.toDouble() * kwL.toDouble()
                    kWeightSumSqR += kwR.toDouble() * kwR.toDouble()

                    solLufsGainSmooth += 0.0005f * (activeLufsGainTarget - solLufsGainSmooth)
                    val inL = applySoftKneeTanh(cleanL * solLufsGainSmooth)
                    val inR = applySoftKneeTanh(cleanR * solLufsGainSmooth)

                    val truePeakL = estimate4xTruePeak(prevSampleL0, prevSampleL1, prevSampleL2, inL)
                    val truePeakR = estimate4xTruePeak(prevSampleR0, prevSampleR1, prevSampleR2, inR)
                    prevSampleL0 = prevSampleL1; prevSampleL1 = prevSampleL2; prevSampleL2 = inL
                    prevSampleR0 = prevSampleR1; prevSampleR1 = prevSampleR2; prevSampleR2 = inR

                    val incomingPeak = max(truePeakL, truePeakR)
                    val ceiling = 0.875f
                    val reqGain = if (incomingPeak > ceiling) {
                        (ceiling / incomingPeak).coerceIn(0.15f, 1.0f)
                    } else {
                        1.0f
                    }

                    if (!limiterEnvGain.isFinite()) limiterEnvGain = 1.0f
                    if (reqGain < limiterEnvGain) {
                        limiterEnvGain += 0.25f * (reqGain - limiterEnvGain)
                    } else {
                        limiterEnvGain += 0.0018f * (1.0f - limiterEnvGain)
                    }

                    masterLimitedL[sIdx] = lookAheadBufL[lookAheadIdx] * limiterEnvGain
                    masterLimitedR[sIdx] = lookAheadBufR[lookAheadIdx] * limiterEnvGain
                    lookAheadBufL[lookAheadIdx] = inL
                    lookAheadBufR[lookAheadIdx] = inR
                    lookAheadIdx = (lookAheadIdx + 1) % lookAheadFrames
                }

                val instMeanSq = (kWeightSumSqL + kWeightSumSqR) / MONO_SAMPLES_PER_10MS.toDouble()
                val instLufs = computeKWeightedLufsDb(instMeanSq)
                val programActiveForLufs = (instLufs > LUFS_SILENCE_GATE_DB) && (speechNow || gameAudioReceivingSignal)
                if (programActiveForLufs) {
                    lufsEnergyWindow = 0.99667 * lufsEnergyWindow + 0.00333 * instMeanSq
                    val integratedLufs = computeKWeightedLufsDb(lufsEnergyWindow)
                    lastMasterLufsDb = integratedLufs
                    val errorDb = (LUFS_TARGET_DB - integratedLufs).coerceIn(-LUFS_MAX_TRIM_DB, LUFS_MAX_TRIM_DB)
                    solLufsGainDb += 0.02f * (errorDb - solLufsGainDb)
                }

                if (streamSceneIsLive && !gameStreamMuted && !micDsp.streamMicMuted &&
                    rawGameBlastEnv > 0.26f && micDsp.excitedCalloutActive
                ) {
                    consecutiveClutchFrames++
                    if (consecutiveClutchFrames == 35) {
                        val elapsedSec = max(1L, totalInputFramesProcessed / 100L)
                        DiagnosticsLogger.markAiClutchHighlight(
                            elapsedStreamSec = elapsedSec,
                            detail = "🤖 AI Auto-Clutch (Intense Gunfight + Callout)",
                            context = context
                        )
                    }
                } else {
                    consecutiveClutchFrames = max(0, consecutiveClutchFrames - 1)
                }

                // 7. SolSync™ Master Audio PLL + 480-Sample Ring FIFO (seeded to wall clock on Frame #0 for 0ms startup step)
                val nowWallUs = max(0L, (System.nanoTime() / 1000L) - originTimeUs)
                if (totalInputFramesProcessed == 0L) {
                    val initIdx = computeInitialAudioFrameIndex(nowWallUs)
                    totalMasterFramesEmitted = initIdx
                    lastQueuedInputPtsUs = (initIdx - 1L) * FRAME_DURATION_US
                    smoothedWallDriftUs = 0.0
                }
                val currentAudioPtsUs = totalMasterFramesEmitted * FRAME_DURATION_US
                val rawWallDriftUs = nowWallUs - currentAudioPtsUs
                smoothedWallDriftUs = if (totalInputFramesProcessed == 0L) {
                    0.0
                } else {
                    0.95 * smoothedWallDriftUs + 0.05 * rawWallDriftUs.toDouble()
                }

                val pllDelta = computeMasterPllDeltaSamples(
                    smoothedWallDriftUs = smoothedWallDriftUs.toLong(),
                    inputFrameIndex = totalInputFramesProcessed
                )
                masterSyncFifo.pushBlockWithSlip(masterLimitedL, masterLimitedR, MONO_SAMPLES_PER_10MS, pllDelta)
                totalInputFramesProcessed++

                if (abs(rawWallDriftUs) > MASTER_HARD_RESYNC_DRIFT_US && totalInputFramesProcessed > 20L) {
                    totalMasterFramesEmitted = max(totalMasterFramesEmitted, nowWallUs / FRAME_DURATION_US)
                    smoothedWallDriftUs = 0.0
                }

                while (masterSyncFifo.popFrame480(fifoOutL, fifoOutR)) {
                    var ptsUs = totalMasterFramesEmitted * FRAME_DURATION_US
                    if (ptsUs <= lastQueuedInputPtsUs) {
                        ptsUs = lastQueuedInputPtsUs + FRAME_DURATION_US
                    }
                    lastQueuedInputPtsUs = ptsUs
                    totalMasterFramesEmitted++

                    if (!rtmpHandshakeReady && handshakeGateFrames < 250L) {
                        handshakeGateFrames++
                        continue
                    }

                    mixedOutByteBuf.clear()
                    for (i in 0 until MONO_SAMPLES_PER_10MS) {
                        mixedOutByteBuf.putShort(floatToPcm16WithTpdfDither(fifoOutL[i]))
                        mixedOutByteBuf.putShort(floatToPcm16WithTpdfDither(fifoOutR[i]))
                    }

                    try {
                        var inIdx = codec.dequeueInputBuffer(15_000L)
                        if (inIdx < 0 && totalInputFramesProcessed <= 15L && isRunning) {
                            inIdx = codec.dequeueInputBuffer(10_000L)
                        }
                        if (inIdx >= 0) {
                            val codecBuf = codec.getInputBuffer(inIdx)
                            if (codecBuf != null) {
                                codecBuf.clear()
                                codecBuf.put(mixedOutBytes, 0, mixedOutBytes.size)
                                codec.queueInputBuffer(inIdx, 0, mixedOutBytes.size, ptsUs, 0)
                                inputTransientCodecErrors = 0
                            }
                        } else {
                            DiagnosticsLogger.droppedAudioFrames++
                            if (DiagnosticsLogger.droppedAudioFrames % 100 == 1) {
                                DiagnosticsLogger.log(
                                    "AUDIO_DROP",
                                    "AAC encoder input queue briefly full (dropped ${DiagnosticsLogger.droppedAudioFrames} 10ms audio frames)."
                                )
                            }
                        }
                    } catch (ce: MediaCodec.CodecException) {
                        if (shouldRetryTransientAacException(ce.isTransient, isRunning, inputTransientCodecErrors)) {
                            inputTransientCodecErrors++
                            DiagnosticsLogger.droppedAudioFrames++
                            DiagnosticsLogger.log(
                                "AUDIO_TRANSIENT",
                                "AAC input encoder transient stall #$inputTransientCodecErrors/$MAX_TRANSIENT_AAC_RETRIES; retrying safely.",
                                ce.diagnosticInfo
                            )
                            try { Thread.sleep(15L) } catch (_: InterruptedException) { break }
                        } else {
                            if (isRunning) {
                                val msg = "Audio AAC encoder fatal error (${ce.diagnosticInfo})"
                                DiagnosticsLogger.log("AUDIO_ERR", msg)
                                reportFatalAudioErrorOnce(msg)
                            }
                            break
                        }
                    }
                }

                // Report exact active DSP/mixing CPU work duration (never blocking DMA wait) to ADPF & telemetry
                val dspWorkDurNs = (System.nanoTime() - dspWorkStartNs).coerceAtLeast(1_000L)
                if (!micHoldSilent && micRead > 0) {
                    audioTotalDurNs += dspWorkDurNs
                    audioTotalFrames++
                    audioWindowDurNs += dspWorkDurNs
                    audioWindowFrames++
                    if (dspWorkDurNs > audioPeakNs) audioPeakNs = dspWorkDurNs
                    if (audioWindowFrames >= 100) {
                        recentAudioMixMs = (audioWindowDurNs.toDouble() / audioWindowFrames.toDouble() / 1_000_000.0).toFloat()
                        sessionAvgAudioMixMs = (audioTotalDurNs.toDouble() / audioTotalFrames.toDouble() / 1_000_000.0).toFloat()
                        sessionPeakAudioMixMs = (audioPeakNs.toDouble() / 1_000_000.0).toFloat()
                        audioWindowDurNs = 0L
                        audioWindowFrames = 0
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && adpfSession != null) {
                    try {
                        adpfSession.reportActualWorkDuration(dspWorkDurNs)
                    } catch (_: Throwable) {
                    }
                }

                val checkIntervalFrames = if (fastBtEscapeReverifyRequested) 50L else 300L
                if ((totalInputFramesProcessed % checkIntervalFrames) == 0L && !micHoldSilent && isRunning) {
                    fastBtEscapeReverifyRequested = false
                    verifyActiveMicConfiguration(micSession, forceLog = false)
                }
            }
        } catch (ce: MediaCodec.CodecException) {
            if (isRunning) {
                val msg = "Audio AAC encoder error (${ce.diagnosticInfo})"
                DiagnosticsLogger.log("AUDIO_ERR", msg)
                reportFatalAudioErrorOnce(msg)
            }
        } catch (e: Exception) {
            if (isRunning) {
                val msg = "Audio mixer interrupted (${e.javaClass.simpleName})"
                DiagnosticsLogger.log("AUDIO_ERR", msg, e.message ?: "")
                reportFatalAudioErrorOnce(msg)
            }
        } finally {
            if (audioTotalFrames > 0L) {
                sessionAvgAudioMixMs = (audioTotalDurNs.toDouble() / audioTotalFrames.toDouble() / 1_000_000.0).toFloat()
                sessionPeakAudioMixMs = (audioPeakNs.toDouble() / 1_000_000.0).toFloat()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { adpfSession?.close() } catch (_: Throwable) {}
            }
            if (sessionBarrier.onWorkerExited()) {
                performFinalResourceRelease(sessionBarrier)
            }
        }
    }

    private fun estimate4xTruePeak(xm1: Float, x0: Float, x1: Float, x2: Float): Float {
        var maxP = max(abs(x0), abs(x1))
        if (maxP < 0.55f) return maxP
        val c0 = x0
        val c1 = 0.5f * (x1 - xm1)
        val c2 = xm1 - 2.5f * x0 + 2.0f * x1 - 0.5f * x2
        val c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1)
        val p25 = abs(((c3 * 0.25f + c2) * 0.25f + c1) * 0.25f + c0)
        val p50 = abs(((c3 * 0.50f + c2) * 0.50f + c1) * 0.50f + c0)
        val p75 = abs(((c3 * 0.75f + c2) * 0.75f + c1) * 0.75f + c0)
        if (p25 > maxP) maxP = p25
        if (p50 > maxP) maxP = p50
        if (p75 > maxP) maxP = p75
        return maxP
    }

    private fun attemptAutomaticMicRecovery(
        reasonIsReadError: Boolean,
        overrideAudioSource: Int? = null,
        isStartupFastReclaim: Boolean = false,
        onStatusChanged: (() -> Unit)?
    ) {
        if (!isRunning) return
        try {
            val cur = micSession?.record
            if (cur != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val cfg = findOurRecordingConfiguration(cur)
                if (cfg != null && cfg.isClientSilenced) {
                    micStatusText = "MIC SILENCED BY ANDROID (CHECK ACCESSIBILITY)"
                    DiagnosticsLogger.micStatusLabel = micStatusText
                    DiagnosticsLogger.log(
                        if (isStartupFastReclaim) "MIC_FAST_RECLAIM" else "MIC_SILENCED",
                        if (isStartupFastReclaim) {
                            "Startup mic session silenced by concurrent game voice chat; fast-cycling audio source..."
                        } else {
                            "Android silenced the microphone session while another app used voice chat. Re-routing..."
                        }
                    )
                } else if (reasonIsReadError) {
                    DiagnosticsLogger.log(
                        "MIC_READ_ERR",
                        "Microphone AudioRecord reported read error / dead route; rebuilding microphone capture..."
                    )
                }
            }

            releaseMicSafely()
            if (!isRunning) return

            val fallbackSrc = overrideAudioSource ?: if (activeMicAudioSource == 0) {
                MediaRecorder.AudioSource.MIC
            } else {
                activeMicAudioSource
            }
            val desiredEffectiveAec = computeEffectiveSpeakerAec(context, activeSpeakerAecEnabled, activeMicDeviceId)
            effectiveSpeakerAecActive = desiredEffectiveAec
            synchronized(halStateLock) { lastObservedHalRateHz = -1 }
            val reopened = buildMicAudioRecord(
                context = context,
                requestedSource = fallbackSrc,
                preferredDeviceId = activeMicDeviceId,
                enableHwNs = activeHwNsEnabled,
                effectiveSpeakerAec = desiredEffectiveAec
            )
            if (!isRunning) {
                reopened?.release()
                return
            }
            if (reopened != null) {
                micSession = reopened
                micDsp.activeHalSampleRateHz = reopened.sampleRateHz
                synchronized(halStateLock) { lastObservedHalRateHz = reopened.sampleRateHz }
                effectiveSpeakerAecActive = computeEffectiveSpeakerAec(
                    context,
                    activeSpeakerAecEnabled,
                    activeMicDeviceId,
                    reopened.record.routedDevice
                )
                micDsp.platformHwNsAttached = (reopened.hwNoiseSuppressor != null)
                val recoveredMode = detectHardwareAcousticMode(
                    context,
                    activeMicDeviceId,
                    activeSpeakerAecEnabled,
                    reopened.record.routedDevice
                )
                micDsp.applyHardwareAcousticMode(recoveredMode)
                activeAcousticModeLabel = recoveredMode.title
                verifyActiveMicConfiguration(reopened, forceLog = true)
                DiagnosticsLogger.log(
                    "MIC_RECOVER",
                    "Automatically recovered stream microphone on $routedMicLabel (source=$fallbackSrc)."
                )
            } else {
                micStatusText = "MIC SILENCED"
                DiagnosticsLogger.micStatusLabel = micStatusText
            }
            onStatusChanged?.invoke()
        } catch (_: Exception) {
        }
    }

    private fun findOurRecordingConfiguration(rec: AudioRecord): AudioRecordingConfiguration? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        return try {
            val direct = rec.activeRecordingConfiguration
            if (direct != null && direct.clientAudioSessionId == rec.audioSessionId) {
                return direct
            }
            val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.activeRecordingConfigurations.firstOrNull {
                it.clientAudioSessionId == rec.audioSessionId
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun verifyActiveMicConfiguration(session: OpenedMicSession?, forceLog: Boolean = false) {
        val rec = session?.record ?: return
        if (!isRunning) return
        try {
            val routedDev = rec.routedDevice
            if (routedDev != null) {
                val isUnwantedBtMic = activeMicDeviceId == -1 && (
                    routedDev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        routedDev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    )
                if (isUnwantedBtMic) {
                    resolveTargetMicDevice(context, -1)?.let { studioDev ->
                        try { rec.setPreferredDevice(studioDev) } catch (_: Exception) {}
                    }
                    fastBtEscapeReverifyRequested = true
                }

                routedMicLabel = "${routedDev.productName} (${DiagnosticsLogger.audioDeviceTypeName(routedDev.type)})"
                shortMicPillLabel = when (routedDev.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone Studio"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Mic"
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-C Mic"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "BT Mic"
                    else -> "Studio Mic"
                }
                val newHwMode = detectHardwareAcousticMode(context, activeMicDeviceId, activeSpeakerAecEnabled, routedDev)
                val newEffectiveAec = computeEffectiveSpeakerAec(context, activeSpeakerAecEnabled, activeMicDeviceId, routedDev)
                micDsp.applyHardwareAcousticMode(newHwMode)
                activeAcousticModeLabel = newHwMode.title
                if (newEffectiveAec != effectiveSpeakerAecActive) {
                    effectiveSpeakerAecActive = newEffectiveAec
                    pendingMicRouteRefresh = true
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val cfg: AudioRecordingConfiguration? = findOurRecordingConfiguration(rec)
                if (cfg != null) {
                    val isSilenced = cfg.isClientSilenced
                    val sessId = rec.audioSessionId
                    val actualFmt = cfg.format
                    val clientFmt = cfg.clientFormat
                    val halRate = actualFmt.sampleRate
                    val clientRate = clientFmt.sampleRate

                    val effectiveHal = resolveEffectiveHalSampleRateHz(halRate, session.sampleRateHz)
                    applyLiveHalSampleRateUpdate(effectiveHal)

                    val isBuiltInOrWired = routedDev == null || (
                        routedDev.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                            routedDev.type != AudioDeviceInfo.TYPE_BLE_HEADSET
                        )
                    if (!isSilenced && isBuiltInOrWired && halRate in 8000..32000 && !didClearPreferredDeviceForHalRate) {
                        didClearPreferredDeviceForHalRate = true
                        if (activeMicDeviceId == -1 && routedDev?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                            try { rec.setPreferredDevice(null) } catch (_: Exception) {}
                        }
                    } else if (halRate >= 44100) {
                        didClearPreferredDeviceForHalRate = false
                    }

                    val stateChanged = forceLog ||
                        sessId != lastLoggedMicSessionId ||
                        routedMicLabel != lastLoggedMicRoute ||
                        isSilenced != lastLoggedMicSilenced

                    lastLoggedMicSessionId = sessId
                    lastLoggedMicRoute = routedMicLabel
                    lastLoggedMicSilenced = isSilenced

                    if (isSilenced) {
                        micStatusText = "MIC SILENCED BY OS"
                        DiagnosticsLogger.micStatusLabel = micStatusText
                    } else {
                        micStatusText = "MIC OK"
                        DiagnosticsLogger.micStatusLabel = "MIC OK ($routedMicLabel)"
                        if (stateChanged) {
                            val aecTag = if (session.actualHwAecEnabled) "hwAec=ON" else "hwAec=OFF"
                            val airTag = if (micDsp.activeHalSampleRateHz in 8000..24000) " solAir=AUTO" else ""
                            DiagnosticsLogger.log(
                                "MIC_OK",
                                "Stream microphone active on $routedMicLabel ($activeAcousticModeLabel).",
                                "session=$sessId capture=${session.captureLabel} client=${clientRate}Hz hal=${halRate}Hz/${actualFmt.channelCount}ch $aecTag$airTag"
                            )
                        }
                    }
                    return
                }
            }
            micStatusText = "MIC OK"
            DiagnosticsLogger.micStatusLabel = "MIC OK ($routedMicLabel)"
        } catch (_: Exception) {
        }
    }

    private fun floatToPcm16WithTpdfDither(sample: Float): Short {
        var s = sample
        if (!s.isFinite()) return 0
        if (s > 0.9999f) s = 0.9999f
        if (s < -0.9999f) s = -0.9999f

        var x = tpdfSeed
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        val r1 = (x and 0x7FFF).toFloat() / 32768.0f
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        val r2 = (x and 0x7FFF).toFloat() / 32768.0f
        tpdfSeed = x

        val dither = (r1 - r2) * 0.5f
        val scaled = (s * 32767.0f) + dither
        return scaled.roundToInt().coerceIn(-32768, 32767).toShort()
    }

    private fun runAacDrainLoop(
        codec: MediaCodec,
        sessionBarrier: AudioWorkerBarrier,
        onEncodedAac: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        val aacPool = Array(6) { ByteBuffer.allocateDirect(16384) }
        val infoPool = Array(6) { MediaCodec.BufferInfo() }
        var poolIdx = 0
        var lastSentAudioPtsUs = 0L
        var consecutiveTransientErrors = 0

        try {
            while (isRunning) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(bufferInfo, 15_000L)
                } catch (ce: MediaCodec.CodecException) {
                    if (shouldRetryTransientAacException(ce.isTransient, isRunning, consecutiveTransientErrors)) {
                        consecutiveTransientErrors++
                        DiagnosticsLogger.log(
                            "AUDIO_TRANSIENT",
                            "AAC drain transient stall #$consecutiveTransientErrors/$MAX_TRANSIENT_AAC_RETRIES; retrying safely.",
                            ce.diagnosticInfo
                        )
                        try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (isRunning) {
                        val msg = "AAC drain encoder fatal error (${ce.diagnosticInfo})"
                        DiagnosticsLogger.log("AUDIO_ERR", msg)
                        reportFatalAudioErrorOnce(msg)
                    }
                    break
                }
                if (outIdx < 0) continue

                consecutiveTransientErrors = 0
                val outBuf = codec.getOutputBuffer(outIdx)
                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                if (outBuf != null && bufferInfo.size > 0 && !isConfig) {
                    val slot = poolIdx
                    poolIdx = (poolIdx + 1) % aacPool.size

                    var copy = aacPool[slot]
                    if (bufferInfo.size > copy.capacity()) {
                        copy = ByteBuffer.allocateDirect(bufferInfo.size + 4096)
                        aacPool[slot] = copy
                    }

                    copy.clear()
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    copy.put(outBuf)
                    copy.flip()

                    var adjPtsUs = max(0L, bufferInfo.presentationTimeUs)
                    if (adjPtsUs < lastSentAudioPtsUs) {
                        adjPtsUs = lastSentAudioPtsUs + 1_000L
                    }
                    lastSentAudioPtsUs = adjPtsUs

                    val outInfo = infoPool[slot].apply {
                        set(0, bufferInfo.size, adjPtsUs, bufferInfo.flags)
                    }
                    onEncodedAac(copy, outInfo)
                }
                codec.releaseOutputBuffer(outIdx, false)
            }
        } catch (ce: MediaCodec.CodecException) {
            if (isRunning) {
                val msg = "AAC drain encoder error (${ce.diagnosticInfo})"
                DiagnosticsLogger.log("AUDIO_ERR", msg)
                reportFatalAudioErrorOnce(msg)
            }
        } catch (e: Exception) {
            if (isRunning) {
                val msg = "AAC drain loop exited unexpectedly (${e.javaClass.simpleName})"
                DiagnosticsLogger.log("AUDIO_ERR", msg, e.message ?: "")
                reportFatalAudioErrorOnce(msg)
            }
        } finally {
            if (sessionBarrier.onWorkerExited()) {
                performFinalResourceRelease(sessionBarrier)
            }
        }
    }

    private class OpenedMicSession(
        val record: AudioRecord,
        val sampleRateHz: Int,
        val encoding: Int,
        val captureLabel: String,
        val hwNoiseSuppressor: NoiseSuppressor?,
        val hwEchoCanceler: AcousticEchoCanceler?,
        val actualHwAecEnabled: Boolean
    ) {
        private val resampler = if (sampleRateHz != SAMPLE_RATE) LinearMonoResampler48k(sampleRateHz) else null
        private val pcm16Buf = if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
            ShortArray(resampler?.sourceSamplesPer10ms ?: MONO_SAMPLES_PER_10MS)
        } else {
            null
        }

        fun readMono48kFrame(dest480: FloatArray): Int {
            if (encoding == AudioFormat.ENCODING_PCM_FLOAT && sampleRateHz == SAMPLE_RATE) {
                val read = record.read(dest480, 0, MONO_SAMPLES_PER_10MS, AudioRecord.READ_BLOCKING)
                if (read > 0 && read < MONO_SAMPLES_PER_10MS) {
                    dest480.fill(0f, read, MONO_SAMPLES_PER_10MS)
                }
                return read
            }

            val sBuf = pcm16Buf ?: return -1
            val read = record.read(sBuf, 0, sBuf.size, AudioRecord.READ_BLOCKING)
            if (read <= 0) {
                dest480.fill(0f)
                return read
            }
            val rs = resampler
            if (rs != null) {
                rs.resample10msPcm16To480Float(sBuf, read, dest480)
            } else {
                val invScale = 1.0f / 32768.0f
                val count = read.coerceAtMost(MONO_SAMPLES_PER_10MS)
                for (i in 0 until count) {
                    dest480[i] = sBuf[i] * invScale
                }
                if (count < MONO_SAMPLES_PER_10MS) {
                    dest480.fill(0f, count, MONO_SAMPLES_PER_10MS)
                }
            }
            return MONO_SAMPLES_PER_10MS
        }

        fun release() {
            try { hwNoiseSuppressor?.release() } catch (_: Exception) {}
            try { hwEchoCanceler?.release() } catch (_: Exception) {}
            try {
                record.stop()
                record.release()
            } catch (_: Exception) {
            }
        }
    }

    private data class MicCaptureProfile(
        val sampleRateHz: Int,
        val encoding: Int,
        val label: String
    )

    companion object {
        const val SAMPLE_RATE = 48000
        const val MONO_SAMPLES_PER_10MS = 480
        const val STEREO_SAMPLES_PER_10MS = 960
        private const val FRAME_DURATION_US = 10_000L
        private const val TEST_PCM_FILENAME = "sol_mic_test_48k.pcm"

        internal const val MAX_TRANSIENT_AAC_RETRIES = 5
        internal const val POST_CALL_SETTLE_DELAY_MS = 1_500L
        internal const val MIC_HAL_LOG_COOLDOWN_MS = 300_000L // 5-min log throttle (0 ms DSP hot-switch stays active)
        internal const val MIC_RECOVERY_COOLDOWN_MS = 15_000L
        internal const val MIC_RECOVERY_CIRCUIT_BREAKER_COOLDOWN_MS = 60_000L
        internal const val MIC_RECOVERY_READ_ERROR_FRAMES = 30
        internal const val MIC_RECOVERY_SILENCED_FRAMES = 150
        internal const val MIC_RECOVERY_UNKNOWN_ZERO_FRAMES = 800

        internal const val STARTUP_FAST_RECLAIM_WINDOW_MS = 12_000L
        internal const val STARTUP_FAST_RECLAIM_COOLDOWN_MS = 2_000L
        internal const val STARTUP_FAST_RECLAIM_MAX_STRIKES = 3

        internal const val MASTER_PLL_DEADBAND_US = 15_000L
        internal const val MASTER_HARD_RESYNC_DRIFT_US = 250_000L
        internal const val LUFS_TARGET_DB = -14.0f
        internal const val LUFS_SILENCE_GATE_DB = -45.0f
        internal const val LUFS_MAX_TRIM_DB = 4.0f
        private const val SOFT_KNEE_THRESH = 0.7079458f
        private const val SOFT_KNEE_CEIL = 0.875f

        internal fun shouldLogMicHalShift(
            nowMonoMs: Long,
            lastLogMonoMs: Long,
            cooldownMs: Long = MIC_HAL_LOG_COOLDOWN_MS
        ): Boolean {
            if (lastLogMonoMs <= 0L) return true
            return (nowMonoMs - lastLogMonoMs) >= cooldownMs
        }

        internal fun resolveEffectiveHalSampleRateHz(
            reportedHalRateHz: Int,
            captureSampleRateHz: Int
        ): Int {
            val safeCap = if (captureSampleRateHz > 0) captureSampleRateHz else SAMPLE_RATE
            return if (reportedHalRateHz > 0) min(reportedHalRateHz, safeCap) else safeCap
        }

        internal fun computeInitialAudioFrameIndex(
            nowWallUs: Long,
            frameDurationUs: Long = FRAME_DURATION_US
        ): Long {
            if (nowWallUs <= 0L || frameDurationUs <= 0L) return 0L
            return nowWallUs / frameDurationUs
        }

        internal fun computeMasterPllDeltaSamples(
            smoothedWallDriftUs: Long,
            inputFrameIndex: Long
        ): Int {
            if (abs(smoothedWallDriftUs) <= MASTER_PLL_DEADBAND_US) return 0
            if ((inputFrameIndex and 1L) != 0L) return 0
            return if (smoothedWallDriftUs > 0L) 1 else -1
        }

        internal fun computeSolPocketDuckParams(vadDuckingAmount: Float): Pair<Float, Float> {
            val d = vadDuckingAmount.coerceIn(0.0f, 0.80f)
            if (d <= 0.01f) return 0.0f to 0.0f
            val broadbandDuck = (0.50f * d).coerceIn(0.0f, 0.45f)
            val pocketCutDb = (-5.0f * (d / 0.60f)).coerceIn(-6.5f, 0.0f)
            val pocketSubFactor = (1.0 - 10.0.pow(pocketCutDb.toDouble() / 20.0)).toFloat().coerceIn(0.0f, 0.55f)
            return broadbandDuck to pocketSubFactor
        }

        internal fun applySoftKneeTanh(x: Float): Float {
            if (!x.isFinite()) return 0.0f
            val ax = abs(x)
            if (ax <= SOFT_KNEE_THRESH) return x
            val headroom = SOFT_KNEE_CEIL - SOFT_KNEE_THRESH
            val shaped = SOFT_KNEE_THRESH + headroom * tanh(((ax - SOFT_KNEE_THRESH) / headroom).toDouble()).toFloat()
            return if (x >= 0f) shaped else -shaped
        }

        internal fun computeKWeightedLufsDb(stereoMeanSquareSum: Double): Float {
            if (!stereoMeanSquareSum.isFinite() || stereoMeanSquareSum <= 1e-10) return -90.0f
            return (-0.691 + 10.0 * log10(stereoMeanSquareSum)).toFloat().coerceIn(-90.0f, 0.0f)
        }

        internal fun shouldTriggerStartupFastMicReclaim(
            elapsedSinceStartMs: Long,
            hasReceivedRealAudio: Boolean,
            consecutiveReadErrors: Int,
            consecutiveExactZeroFrames: Int,
            osReportedSilenced: Boolean?,
            startupReclaimAttempts: Int,
            elapsedSinceLastReclaimMs: Long
        ): Boolean {
            if (hasReceivedRealAudio) return false
            if (startupReclaimAttempts >= STARTUP_FAST_RECLAIM_MAX_STRIKES) return false
            if (elapsedSinceStartMs !in 0L..STARTUP_FAST_RECLAIM_WINDOW_MS) return false
            if (elapsedSinceLastReclaimMs < STARTUP_FAST_RECLAIM_COOLDOWN_MS) return false
            if (consecutiveReadErrors >= 15) return true
            return osReportedSilenced == true && consecutiveExactZeroFrames >= 100
        }

        internal fun resolveNextRecoveryAudioSource(
            requestedSource: Int,
            recoveryAttemptIndex: Int,
            effectiveSpeakerAec: Boolean
        ): Int {
            val idx = abs(recoveryAttemptIndex) % 3
            if (effectiveSpeakerAec) {
                return when (idx) {
                    0 -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    1 -> MediaRecorder.AudioSource.MIC
                    else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
                }
            }
            if (requestedSource == 0) {
                return when (idx) {
                    0 -> MediaRecorder.AudioSource.MIC
                    1 -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
                }
            }
            return when (idx) {
                0 -> requestedSource
                1 -> if (requestedSource == MediaRecorder.AudioSource.MIC) {
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                } else {
                    MediaRecorder.AudioSource.MIC
                }
                else -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }
        }

        internal fun shouldDeferPostCallMicRestore(
            nowMonoMs: Long,
            settleUntilMonoMs: Long
        ): Boolean = settleUntilMonoMs > 0L && nowMonoMs < settleUntilMonoMs

        internal fun shouldRetryTransientAacException(
            isTransient: Boolean,
            isRunning: Boolean,
            consecutiveTransientErrors: Int
        ): Boolean = isTransient && isRunning && consecutiveTransientErrors < MAX_TRANSIENT_AAC_RETRIES

        internal fun shouldTriggerMicRecovery(
            consecutiveReadErrors: Int,
            consecutiveExactZeroFrames: Int,
            osReportedSilenced: Boolean?,
            elapsedSinceLastRecoveryMs: Long
        ): Boolean {
            if (elapsedSinceLastRecoveryMs < MIC_RECOVERY_COOLDOWN_MS) return false
            if (consecutiveReadErrors >= MIC_RECOVERY_READ_ERROR_FRAMES) return true
            if (osReportedSilenced == true && consecutiveExactZeroFrames >= MIC_RECOVERY_SILENCED_FRAMES) return true
            if (osReportedSilenced == null && consecutiveExactZeroFrames >= MIC_RECOVERY_UNKNOWN_ZERO_FRAMES) return true
            return false
        }

        private val MIC_CAPTURE_PROFILES = listOf(
            MicCaptureProfile(48000, AudioFormat.ENCODING_PCM_FLOAT, "48kHz PCM_FLOAT"),
            MicCaptureProfile(48000, AudioFormat.ENCODING_PCM_16BIT, "48kHz PCM_16BIT"),
            MicCaptureProfile(44100, AudioFormat.ENCODING_PCM_16BIT, "44.1kHz PCM_16BIT->48kHz"),
            MicCaptureProfile(16000, AudioFormat.ENCODING_PCM_16BIT, "16kHz PCM_16BIT->48kHz")
        )

        private val isCalibrationRecording = AtomicBoolean(false)
        private val isCalibrationPlaying = AtomicBoolean(false)
        @Volatile private var calibrationRecordCancelRequested = false
        @Volatile private var calibrationPlaybackCancelRequested = false
        @Volatile private var activeCalibrationTrack: AudioTrack? = null
        @Volatile private var activeCalibrationRecord: AudioRecord? = null

        @Volatile var lastCalibrationAdvice: MicCalibrationAdvice? = null

        fun stopOfflineMicTestIfActive() {
            if (isCalibrationRecording.get()) {
                calibrationRecordCancelRequested = true
                try { activeCalibrationRecord?.stop() } catch (_: Exception) {}
            }
            if (isCalibrationPlaying.get()) {
                calibrationPlaybackCancelRequested = true
                val tr = activeCalibrationTrack
                if (tr != null) {
                    try { tr.pause() } catch (_: Exception) {}
                    try { tr.flush() } catch (_: Exception) {}
                    try { tr.stop() } catch (_: Exception) {}
                }
            }
        }

        fun detectHardwareAcousticMode(
            context: Context,
            preferredDeviceId: Int,
            speakerAecEnabled: Boolean,
            routedDeviceOverride: AudioDeviceInfo? = null
        ): HardwareAcousticMode {
            val dev = routedDeviceOverride ?: resolveTargetMicDevice(context, preferredDeviceId)
            if (dev != null) {
                when (dev.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_DEVICE -> return HardwareAcousticMode.WIRED_USB_CLOSE

                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> return HardwareAcousticMode.BLUETOOTH_SCO
                }
            }
            if (speakerAecEnabled && !hasHeadphonesConnected(context)) {
                return HardwareAcousticMode.SPEAKER_AEC
            }
            return HardwareAcousticMode.PHONE_STUDIO
        }

        fun computeEffectiveSpeakerAec(
            context: Context,
            speakerAecEnabled: Boolean,
            preferredDeviceId: Int = -1,
            routedDeviceOverride: AudioDeviceInfo? = null
        ): Boolean {
            if (!speakerAecEnabled) return false
            if (hasHeadphonesConnected(context)) return false
            val mode = detectHardwareAcousticMode(context, preferredDeviceId, speakerAecEnabled, routedDeviceOverride)
            return mode == HardwareAcousticMode.SPEAKER_AEC
        }

        fun hasHeadphonesConnected(context: Context): Boolean {
            return try {
                val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { out ->
                    out.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        out.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        out.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                        out.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        out.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        out.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        out.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        out.type == AudioDeviceInfo.TYPE_USB_DEVICE
                }
            } catch (_: Exception) {
                false
            }
        }

        @SuppressLint("MissingPermission")
        fun inspectPreFlightAudioAndWifiCoexistence(context: Context): String {
            return try {
                val appCtx = context.applicationContext ?: context
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val hasBtOut = outputs.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                val hasWiredOrUsbOut = outputs.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                }

                val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val maxVol = max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                val volPct = ((curVol * 100.0f) / maxVol.toFloat()).roundToInt().coerceIn(0, 100)

                val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val freqMhz = try { wm?.connectionInfo?.frequency ?: 0 } catch (_: Exception) { 0 }
                val wifiBandTag = when {
                    freqMhz in 4900..5900 -> "5GHz Wi-Fi"
                    freqMhz in 5925..7125 -> "6GHz Wi-Fi"
                    freqMhz in 2400..2500 -> "2.4GHz Wi-Fi"
                    else -> ""
                }

                val routeSummary = when {
                    hasBtOut -> "BT Stereo + 48kHz Phone Studio Mic"
                    hasWiredOrUsbOut -> "Wired/USB-C Close-Talk Audio"
                    else -> "Phone Speaker + 48kHz Studio Mic"
                }

                val volWarning = if (volPct == 0) {
                    " • ⚠️ Media Vol: 0% (Turn up phone volume so game audio is heard!)"
                } else {
                    " • Media Vol: $volPct%"
                }

                val radioTag = when {
                    hasBtOut && wifiBandTag.startsWith("5GHz") -> " • ✅ 5GHz Wi-Fi + BT (0% Radio Clash)"
                    hasBtOut && wifiBandTag.startsWith("6GHz") -> " • ✅ 6GHz Wi-Fi + BT (0% Radio Clash)"
                    hasBtOut && wifiBandTag.startsWith("2.4GHz") -> " • ⚠️ 2.4GHz Wi-Fi + BT (Use 5GHz if ping spikes)"
                    wifiBandTag.isNotEmpty() -> " • $wifiBandTag"
                    else -> ""
                }

                "🎧 Audio: $routeSummary$volWarning$radioTag"
            } catch (_: Exception) {
                "🎧 Audio Route Ready • 48 kHz SolLuxe™ 3.2 Pure Studio Active"
            }
        }

        private fun resolveTargetMicDevice(context: Context, preferredDeviceId: Int): AudioDeviceInfo? {
            return try {
                val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource }
                if (preferredDeviceId != -1) {
                    return inputs.firstOrNull { it.id == preferredDeviceId }
                }

                val wiredOrUsb = inputs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
                if (wiredOrUsb != null) return wiredOrUsb

                val builtInMics = inputs.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                builtInMics.firstOrNull { dev ->
                    val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) dev.address else ""
                    addr.contains("bottom", ignoreCase = true) || addr.contains("primary", ignoreCase = true)
                } ?: builtInMics.firstOrNull()
            } catch (_: Exception) {
                null
            }
        }

        @SuppressLint("MissingPermission")
        private fun buildMicAudioRecord(
            context: Context,
            requestedSource: Int,
            preferredDeviceId: Int,
            enableHwNs: Boolean,
            effectiveSpeakerAec: Boolean = false
        ): OpenedMicSession? {
            val targetDevice = resolveTargetMicDevice(context, preferredDeviceId)
            val isExplicitBluetoothMic = targetDevice != null && (
                targetDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    targetDevice.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                )
            val isExternalWiredOrUsbMic = targetDevice != null && (
                targetDevice.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    targetDevice.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    targetDevice.type == AudioDeviceInfo.TYPE_USB_DEVICE
                )
            val shouldPinDeviceUpfront = (preferredDeviceId != -1) || isExternalWiredOrUsbMic

            val sourcePriority = when {
                effectiveSpeakerAec -> listOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.DEFAULT
                )
                requestedSource == 0 && !isExplicitBluetoothMic -> listOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.DEFAULT,
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                )
                requestedSource == 0 && isExplicitBluetoothMic -> listOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.DEFAULT,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                )
                else -> listOf(
                    requestedSource,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.DEFAULT
                ).distinct()
            }

            for (profile in MIC_CAPTURE_PROFILES) {
                val minBuf = AudioRecord.getMinBufferSize(
                    profile.sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    profile.encoding
                )
                if (minBuf <= 0) continue

                val bytesPerSample = if (profile.encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                val safeMinBuf = minBuf.coerceAtLeast(profile.sampleRateHz * bytesPerSample / 10)

                for (src in sourcePriority) {
                    var rec: AudioRecord? = null
                    try {
                        val format = AudioFormat.Builder()
                            .setEncoding(profile.encoding)
                            .setSampleRate(profile.sampleRateHz)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()

                        val builder = AudioRecord.Builder()
                            .setAudioSource(src)
                            .setAudioFormat(format)
                            .setBufferSizeInBytes(safeMinBuf * 3)

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            builder.setPrivacySensitive(false)
                        }

                        val created = builder.build()
                        rec = created
                        if (created.state == AudioRecord.STATE_INITIALIZED) {
                            if (targetDevice != null && shouldPinDeviceUpfront) {
                                try { created.setPreferredDevice(targetDevice) } catch (_: Exception) {}
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                targetDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
                            ) {
                                try {
                                    created.setPreferredMicrophoneDirection(AudioRecord.MIC_DIRECTION_TOWARDS_USER)
                                } catch (_: Exception) {
                                }
                            }

                            try {
                                if (AutomaticGainControl.isAvailable()) {
                                    AutomaticGainControl.create(created.audioSessionId)?.let { agc ->
                                        agc.enabled = false
                                        agc.release()
                                    }
                                }
                            } catch (_: Throwable) {
                            }

                            var attachedNs: NoiseSuppressor? = null
                            try {
                                if (NoiseSuppressor.isAvailable()) {
                                    val ns = NoiseSuppressor.create(created.audioSessionId)
                                    if (ns != null) {
                                        if (enableHwNs) {
                                            ns.enabled = true
                                            if (ns.enabled) attachedNs = ns else ns.release()
                                        } else {
                                            ns.enabled = false
                                            ns.release()
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                            }

                            var attachedAec: AcousticEchoCanceler? = null
                            var actualHwAecEnabled = false
                            try {
                                if (AcousticEchoCanceler.isAvailable()) {
                                    val aec = AcousticEchoCanceler.create(created.audioSessionId)
                                    if (aec != null) {
                                        if (effectiveSpeakerAec) {
                                            aec.enabled = true
                                            actualHwAecEnabled = aec.enabled
                                            if (actualHwAecEnabled) attachedAec = aec else aec.release()
                                        } else {
                                            aec.enabled = false
                                            actualHwAecEnabled = aec.enabled
                                            aec.release()
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                            }

                            created.startRecording()
                            if (targetDevice != null) {
                                val routed = created.routedDevice
                                val routedToBtCallMic = routed != null && (
                                    routed.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                        routed.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                                    )
                                if (shouldPinDeviceUpfront || (!isExplicitBluetoothMic && routedToBtCallMic)) {
                                    try { created.setPreferredDevice(targetDevice) } catch (_: Exception) {}
                                }
                            }
                            return OpenedMicSession(
                                record = created,
                                sampleRateHz = profile.sampleRateHz,
                                encoding = profile.encoding,
                                captureLabel = profile.label,
                                hwNoiseSuppressor = attachedNs,
                                hwEchoCanceler = attachedAec,
                                actualHwAecEnabled = actualHwAecEnabled
                            )
                        } else {
                            created.release()
                        }
                    } catch (_: Exception) {
                        try { rec?.release() } catch (_: Exception) {}
                    }
                }
            }
            return null
        }

        fun recordGuidedTenSecondMicTest(
            context: Context,
            settings: StreamSettings,
            onProgress: (String) -> Unit,
            onComplete: (Boolean, String, MicCalibrationAdvice?) -> Unit
        ) {
            if (SolStreamService.isBroadcastLive || CodecCapabilityProbe.isBroadcastStartingOrLive) {
                onComplete(false, "Cannot run 10s Mic Test while a live broadcast is active.", null)
                return
            }
            if (!isCalibrationRecording.compareAndSet(false, true)) {
                onComplete(false, "10-second voice test is already recording.", null)
                return
            }
            calibrationRecordCancelRequested = false

            val appCtx = context.applicationContext ?: context
            Thread({
                var opened: OpenedMicSession? = null
                var dsp: MicDspProcessor? = null
                try {
                    if (calibrationRecordCancelRequested) {
                        onComplete(false, "10s voice test stopped.", null)
                        return@Thread
                    }
                    val wantHwNs = settings.noiseSuppressMode.equals("HW_NS", ignoreCase = true) && settings.rnnoiseLevel > 0
                    val effectiveAec = computeEffectiveSpeakerAec(appCtx, settings.speakerAecEnabled, settings.micDeviceId)
                    opened = buildMicAudioRecord(
                        context = appCtx,
                        requestedSource = settings.micAudioSource,
                        preferredDeviceId = settings.micDeviceId,
                        enableHwNs = wantHwNs,
                        effectiveSpeakerAec = effectiveAec
                    )
                    if (opened == null) {
                        onComplete(false, "Microphone busy or permission denied.", null)
                        return@Thread
                    }
                    activeCalibrationRecord = opened.record
                    if (calibrationRecordCancelRequested) {
                        onComplete(false, "10s voice test stopped.", null)
                        return@Thread
                    }

                    val hwMode = detectHardwareAcousticMode(
                        context = appCtx,
                        preferredDeviceId = settings.micDeviceId,
                        speakerAecEnabled = settings.speakerAecEnabled,
                        routedDeviceOverride = opened.record.routedDevice
                    )
                    val activeDsp = MicDspProcessor(SAMPLE_RATE).apply {
                        platformHwNsAttached = (opened.hwNoiseSuppressor != null)
                        activeHalSampleRateHz = opened.sampleRateHz
                        applyHardwareAcousticMode(hwMode)
                        applySettings(settings)
                    }
                    dsp = activeDsp

                    val outFile = File(appCtx.cacheDir, TEST_PCM_FILENAME)
                    val floatBuf = FloatArray(MONO_SAMPLES_PER_10MS)
                    val pcmOut = ByteArray(MONO_SAMPLES_PER_10MS * 2)
                    val bb = ByteBuffer.wrap(pcmOut).order(ByteOrder.LITTLE_ENDIAN)

                    var quietEnergySum = 0.0
                    var quietCount = 0
                    var speechEnergySum = 0.0
                    var speechCount = 0
                    var maxSpeechPeakDb = -90.0f
                    var sibilanceTriggerFrames = 0
                    var abortedEarly = false

                    FileOutputStream(outFile).use { fos ->
                        val totalFrames = 1000
                        for (frame in 0 until totalFrames) {
                            if (calibrationRecordCancelRequested ||
                                SolStreamService.isBroadcastLive ||
                                CodecCapabilityProbe.isBroadcastStartingOrLive
                            ) {
                                abortedEarly = true
                                break
                            }
                            if (frame % 100 == 0) {
                                val secLeft = 10 - (frame / 100)
                                val phaseInstruction = if (frame < 300) {
                                    "Phase 1/2 (${secLeft}s) [${hwMode.title}]: Hold phone in your 2-hand grip & STAY SILENT..."
                                } else {
                                    "Phase 2/2 (${secLeft}s) [${settings.voiceGenderProfile}]: Speak normal & loud callouts ('Enemy B', 'Rush mid')!"
                                }
                                onProgress(phaseInstruction)
                            }

                            val r = opened.readMono48kFrame(floatBuf)
                            if (r <= 0 && calibrationRecordCancelRequested) {
                                abortedEarly = true
                                break
                            }
                            if (r > 0) {
                                activeDsp.processMonoFrameInPlace(floatBuf, MONO_SAMPLES_PER_10MS)

                                val frameRmsLin = MicDspProcessor.dbToLinear(activeDsp.lastRmsDb).toDouble()
                                val framePeakDb = activeDsp.lastPeakDb
                                if (frame in 30 until 290) {
                                    quietEnergySum += frameRmsLin * frameRmsLin
                                    quietCount++
                                } else if (frame >= 310 && activeDsp.vadSpeechActive) {
                                    speechEnergySum += frameRmsLin * frameRmsLin
                                    speechCount++
                                    if (framePeakDb > maxSpeechPeakDb) maxSpeechPeakDb = framePeakDb
                                    if (framePeakDb > -5.5f) sibilanceTriggerFrames++
                                }

                                bb.clear()
                                for (i in 0 until MONO_SAMPLES_PER_10MS) {
                                    val s = (floatBuf[i].coerceIn(-0.999f, 0.999f) * 32767.0f).roundToInt().toShort()
                                    bb.putShort(s)
                                }
                                fos.write(pcmOut)
                            }
                        }
                    }

                    if (abortedEarly) {
                        try { if (outFile.exists()) outFile.delete() } catch (_: Exception) {}
                        onComplete(false, "10s voice test stopped (app moved to background).", null)
                        return@Thread
                    }

                    val avgQuietDb = if (quietCount > 0) {
                        MicDspProcessor.linearToDb(sqrt(quietEnergySum / quietCount).toFloat()).roundToInt()
                    } else {
                        -62
                    }
                    val avgSpeechDb = if (speechCount > 0) {
                        MicDspProcessor.linearToDb(sqrt(speechEnergySum / speechCount).toFloat()).roundToInt()
                    } else {
                        -20
                    }
                    val peakDb = maxSpeechPeakDb.roundToInt()

                    val recGain = when {
                        speechCount < 15 -> settings.micGainPercent
                        avgSpeechDb < -25 -> min(220, settings.micGainPercent + 40)
                        avgSpeechDb < -20 -> min(190, settings.micGainPercent + 20)
                        avgSpeechDb > -10 || peakDb >= -1 -> max(80, settings.micGainPercent - 20)
                        else -> settings.micGainPercent
                    }
                    val baseGenderHpf = KeystoreVault.resolveDefaultHpfForProfile(settings.voiceGenderProfile)
                    val recHpf = if (avgQuietDb > -44) {
                        (baseGenderHpf + 15).coerceAtMost(105)
                    } else {
                        baseGenderHpf
                    }
                    val recNsLvl = when {
                        avgQuietDb > -42 -> 3
                        avgQuietDb > -54 -> 2
                        else -> 2
                    }
                    val recPreset = if (settings.voicePreset == "RAW") "SOL_LUXE" else settings.voicePreset
                    val recDeEss = sibilanceTriggerFrames >= 4 || settings.deEsserEnabled

                    val summary = buildString {
                        append("10s Studio Test Done! (${hwMode.title} • ${settings.voiceGenderProfile} • ${opened.captureLabel})\n")
                        append("Room Floor: ${avgQuietDb}dB | Voice Avg: ${avgSpeechDb}dB (Peak ${peakDb}dB)\n")
                        append("-> Advisor Recommends: Mic Boost ${recGain}% • HPF ${recHpf}Hz • C RNNoise Lv$recNsLvl • ${MicDspProcessor.presetDisplayName(recPreset)}")
                    }

                    val advice = MicCalibrationAdvice(
                        measuredNoiseFloorDb = avgQuietDb,
                        measuredSpeechRmsDb = avgSpeechDb,
                        measuredPeakDb = peakDb,
                        recommendedGainPercent = recGain,
                        recommendedHpfHz = recHpf,
                        recommendedNoiseMode = "RNNOISE",
                        recommendedNoiseLevel = recNsLvl,
                        recommendedPreset = recPreset,
                        recommendDeEsser = recDeEss,
                        recommendSlowAgc = true,
                        plainSummary = summary
                    )
                    lastCalibrationAdvice = advice
                    onComplete(true, summary, advice)
                } catch (e: Exception) {
                    if (calibrationRecordCancelRequested) {
                        onComplete(false, "10s voice test stopped.", null)
                    } else {
                        onComplete(false, "Test failed: ${e.javaClass.simpleName}", null)
                    }
                } finally {
                    activeCalibrationRecord = null
                    isCalibrationRecording.set(false)
                    try { dsp?.release() } catch (_: Exception) {}
                    try { opened?.release() } catch (_: Exception) {}
                }
            }, "SolMicGripCalibrator").start()
        }

        fun playRecordedMicTest(context: Context, onComplete: (String) -> Unit) {
            if (isCalibrationRecording.get()) {
                onComplete("Wait for the 10-second recording to finish first.")
                return
            }
            if (!isCalibrationPlaying.compareAndSet(false, true)) {
                onComplete("Test sample is already playing.")
                return
            }
            calibrationPlaybackCancelRequested = false

            val appCtx = context.applicationContext ?: context
            Thread({
                var track: AudioTrack? = null
                try {
                    if (calibrationPlaybackCancelRequested) {
                        onComplete("Playback stopped.")
                        return@Thread
                    }
                    val inFile = File(appCtx.cacheDir, TEST_PCM_FILENAME)
                    if (!inFile.exists() || inFile.length() == 0L) {
                        onComplete("Record a 10s Voice Test sample first.")
                        return@Thread
                    }

                    val minBuf = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(4096)

                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(minBuf * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    activeCalibrationTrack = track
                    if (calibrationPlaybackCancelRequested) {
                        onComplete("Playback stopped.")
                        return@Thread
                    }

                    track.play()
                    val buf = ByteArray(4096)
                    FileInputStream(inFile).use { fis ->
                        while (!calibrationPlaybackCancelRequested) {
                            if (SolStreamService.isBroadcastLive || CodecCapabilityProbe.isBroadcastStartingOrLive) break
                            val r = fis.read(buf)
                            if (r <= 0) break
                            val written = track.write(buf, 0, r)
                            if (written < 0) break
                        }
                    }
                    if (calibrationPlaybackCancelRequested) {
                        onComplete("Playback stopped (app moved to background).")
                    } else {
                        onComplete("Playback complete! Tap 'Apply Advisor' if you want the recommended gain.")
                    }
                } catch (e: Exception) {
                    if (calibrationPlaybackCancelRequested) {
                        onComplete("Playback stopped.")
                    } else {
                        onComplete("Playback error: ${e.javaClass.simpleName}")
                    }
                } finally {
                    activeCalibrationTrack = null
                    isCalibrationPlaying.set(false)
                    try { track?.stop(); track?.release() } catch (_: Exception) {}
                }
            }, "SolMicTestPlay").start()
        }

        fun deleteMicTestFile(context: Context) {
            try {
                val appCtx = context.applicationContext ?: context
                val f = File(appCtx.cacheDir, TEST_PCM_FILENAME)
                if (f.exists()) f.delete()
            } catch (_: Exception) {
            }
        }
    }
}

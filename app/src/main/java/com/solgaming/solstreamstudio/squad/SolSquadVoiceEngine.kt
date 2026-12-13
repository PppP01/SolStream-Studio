/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio (private-squad) — Agora 4.x External-Audio Squad Voice Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

package com.solgaming.solstreamstudio.squad

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.SolDualAudioEngine
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import io.agora.rtc2.audio.AudioTrackConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Isolated voice-room engine for SolStream Squad (private-squad branch).
 *
 * Key audio invariants:
 * - Zero overhead when OFF: [RtcEngine] is never created until [joinRoom] is called.
 * - Supports both Testing Mode (App ID only) and Secure Mode (on-device 007 AccessToken2 using Primary Certificate).
 * - Preserves Bluetooth HD A2DP stereo: uses External Audio Source + External Audio Sink with
 *   `publishMicrophoneTrack = false` and `enableAudioRecordingOrPlayout = false` so Agora never
 *   opens the mic or switches Android into tinny HFP call mode.
 * - Zero double-echo in Entire Screen capture: earphone playback sets `ALLOW_CAPTURE_BY_NONE`
 *   so Android's AudioPlaybackCapture never captures friends a second time alongside our direct mix.
 * - Automatic Speakerphone AEC for Voice-Only friends without earphones: switches playback to
 *   `USAGE_VOICE_COMMUNICATION` so Android's hardware AcousticEchoCanceler cancels speaker echo.
 * - Lightweight incoming voice protection: 80 Hz 64-bit HPF + smoothed Friends Mix % + -2.0 dBFS
 *   scream/mic-bump safety limiter (<0.1% CPU, zero per-frame allocations).
 */
class SolSquadVoiceEngine(private val context: Context) {

    @Volatile var isActive: Boolean = false
        private set
    @Volatile var isJoined: Boolean = false
        private set
    @Volatile var friendsMuted: Boolean = false
    @Volatile var friendsGainLinear: Float = 1.0f
    @Volatile var activeRoomName: String = ""
        private set
    @Volatile var statusText: String = "Squad OFF"
        private set
    @Volatile var remoteSpeechActive: Boolean = false
        private set
    @Volatile var lastRemoteRms: Float = 0.0f
        private set
    @Volatile var onStateChanged: (() -> Unit)? = null

    val remoteParticipantCount: Int
        get() = remoteUids.size

    private val lifecycleLock = Any()
    private val nativeCallLock = Any()
    private val playbackTrackLock = Any()

    @Volatile private var rtcEngine: RtcEngine? = null
    @Volatile private var customAudioTrackId: Int = -1
    @Volatile private var playbackTrack: AudioTrack? = null
    @Volatile private var playbackUsesVoiceComm: Boolean = false
    @Volatile private var activeAppId: String = ""
    @Volatile private var activeAppCertificate: String = ""

    private val remoteUids = ConcurrentHashMap.newKeySet<Int>()

    // Zero-allocation reusable 10 ms 48 kHz mono buffers (480 samples = 960 bytes PCM16 LE)
    private val pushBytes = ByteArray(FRAME_BYTES)
    private val pushByteBuf = ByteBuffer.wrap(pushBytes).order(ByteOrder.LITTLE_ENDIAN)
    private val pullDirectBuf: ByteBuffer = ByteBuffer.allocateDirect(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val playOutBytes = ByteArray(FRAME_BYTES)
    private val playOutByteBuf = ByteBuffer.wrap(playOutBytes).order(ByteOrder.LITTLE_ENDIAN)

    // 64-bit 80 Hz 2nd-order Butterworth HPF for incoming friends' voices (cuts desk bumps & laptop fan rumble)
    private var hpfB0 = 1.0
    private var hpfB1 = 0.0
    private var hpfB2 = 0.0
    private var hpfA1 = 0.0
    private var hpfA2 = 0.0
    private var hpfZ1 = 0.0
    private var hpfZ2 = 0.0

    // Smoothed gain, -2.0 dBFS scream limiter & speech-activity hold state
    private var friendsMuteSmooth = 1.0f
    private var friendsGainSmooth = 1.0f
    private var screamLimiterGain = 1.0f
    private var speechHoldFrames = 0

    init {
        configureIncomingHpf80Hz()
    }

    private fun configureIncomingHpf80Hz() {
        val w0 = 2.0 * PI * 80.0 / SAMPLE_RATE.toDouble()
        val cosW = cos(w0)
        val alpha = sin(w0) / sqrt(2.0)
        val a0 = 1.0 + alpha
        if (a0 <= 1e-9) return
        hpfB0 = ((1.0 + cosW) * 0.5) / a0
        hpfB1 = -(1.0 + cosW) / a0
        hpfB2 = ((1.0 + cosW) * 0.5) / a0
        hpfA1 = (-2.0 * cosW) / a0
        hpfA2 = (1.0 - alpha) / a0
    }

    private fun resetIncomingDspState() {
        hpfZ1 = 0.0
        hpfZ2 = 0.0
        friendsMuteSmooth = if (friendsMuted) 0.0f else 1.0f
        friendsGainSmooth = friendsGainLinear
        screamLimiterGain = 1.0f
        speechHoldFrames = 0
        remoteSpeechActive = false
        lastRemoteRms = 0.0f
    }

    private fun renewActiveTokenIfPossible(triggerReason: String) {
        val appId = activeAppId
        val cert = activeAppCertificate
        val room = activeRoomName
        if (!isActive || appId.isEmpty() || cert.isEmpty() || room.isEmpty()) return

        val freshToken = try {
            SolAgoraTokenBuilder.buildRtcPublisherToken(appId, cert, room, uid = 0L)
        } catch (_: Throwable) {
            null
        } ?: return

        synchronized(nativeCallLock) {
            val eng = rtcEngine ?: return
            try {
                val ret = eng.renewToken(freshToken)
                DiagnosticsLogger.log(
                    "SQUAD_VOICE",
                    "Auto-renewed Squad 007 security token ($triggerReason).",
                    "ret=$ret"
                )
            } catch (_: Throwable) {
            }
        }
    }

    private val eventHandler = object : IRtcEngineEventHandler() {
        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            isJoined = true
            statusText = "Squad LIVE: ${channel ?: activeRoomName}"
            DiagnosticsLogger.log(
                "SQUAD_VOICE",
                "Joined Squad voice room '${channel ?: activeRoomName}' (48 kHz External Audio).",
                "uid=$uid elapsedMs=$elapsed"
            )
            onStateChanged?.invoke()
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            remoteUids.add(uid)
            DiagnosticsLogger.log(
                "SQUAD_VOICE",
                "Friend joined Squad room (${remoteUids.size} connected).",
                "uid=$uid"
            )
            onStateChanged?.invoke()
        }

        override fun onUserOffline(uid: Int, reason: Int) {
            remoteUids.remove(uid)
            DiagnosticsLogger.log(
                "SQUAD_VOICE",
                "Friend left Squad room (${remoteUids.size} remaining).",
                "uid=$uid reason=$reason"
            )
            onStateChanged?.invoke()
        }

        override fun onTokenPrivilegeWillExpire(token: String?) {
            renewActiveTokenIfPossible("privilege expiring")
        }

        override fun onRequestToken() {
            renewActiveTokenIfPossible("token requested")
        }

        override fun onConnectionLost() {
            statusText = "Squad Reconnecting..."
            DiagnosticsLogger.log("SQUAD_VOICE", "Squad voice room connection lost; auto-reconnecting...")
            onStateChanged?.invoke()
        }

        override fun onConnectionStateChanged(state: Int, reason: Int) {
            if (state == Constants.CONNECTION_STATE_CONNECTED) {
                statusText = "Squad LIVE: $activeRoomName"
            } else if (state == Constants.CONNECTION_STATE_RECONNECTING) {
                statusText = "Squad Reconnecting..."
            } else if (state == Constants.CONNECTION_STATE_FAILED) {
                statusText = "Squad Failed (reason=$reason — Check App ID / Certificate)"
                DiagnosticsLogger.log("SQUAD_ERR", "Squad voice connection failed (reason=$reason).")
            }
            onStateChanged?.invoke()
        }

        override fun onError(err: Int) {
            if (err == Constants.ERR_INVALID_APP_ID ||
                err == Constants.ERR_INVALID_TOKEN ||
                err == Constants.ERR_TOKEN_EXPIRED
            ) {
                val hint = if (activeAppCertificate.isEmpty()) {
                    "Paste Primary Certificate in Squad dialog"
                } else {
                    "Verify App ID & Primary Certificate match"
                }
                statusText = "Squad Error ($err — $hint)"
                DiagnosticsLogger.log(
                    "SQUAD_ERR",
                    "Agora rejected App ID or token (err=$err). $hint."
                )
                onStateChanged?.invoke()
            }
        }
    }

    fun updateFriendsMixPercent(percent: Int) {
        friendsGainLinear = (percent.coerceIn(0, 200)) / 100.0f
    }

    fun toggleFriendsMute(): Boolean {
        friendsMuted = !friendsMuted
        onStateChanged?.invoke()
        return friendsMuted
    }

    /**
     * Joins an Agora voice room using external 48 kHz mono PCM source & sink.
     * Automatically generates a fresh 24-hour AccessToken2 ("007") on-device when [SquadVoiceConfig.appCertificate]
     * is provided; falls back to App ID-only Testing Mode when blank.
     */
    fun joinRoom(
        config: SquadVoiceConfig,
        useVoiceCommPlayback: Boolean
    ): Boolean {
        val cleanCfg = config.copy(
            appId = SolSquadPrefs.sanitizeAppId(config.appId),
            appCertificate = SolSquadPrefs.sanitizeCertificate(config.appCertificate),
            roomName = SolSquadPrefs.sanitizeRoomName(config.roomName),
            friendsMixPercent = config.friendsMixPercent.coerceIn(0, 200)
        )
        if (!cleanCfg.isConfigured) {
            statusText = "Squad Not Configured"
            DiagnosticsLogger.log("SQUAD_ERR", "Cannot join Squad room: Agora App ID or Room Name is empty.")
            onStateChanged?.invoke()
            return false
        }

        synchronized(lifecycleLock) {
            if (isActive) {
                leaveRoom()
            }

            friendsGainLinear = cleanCfg.friendsMixPercent / 100.0f
            activeAppId = cleanCfg.appId
            activeAppCertificate = cleanCfg.appCertificate
            activeRoomName = cleanCfg.roomName
            remoteUids.clear()
            resetIncomingDspState()

            val generatedToken: String? = if (cleanCfg.hasCertificate) {
                try {
                    SolAgoraTokenBuilder.buildRtcPublisherToken(
                        appId = cleanCfg.appId,
                        appCertificate = cleanCfg.appCertificate,
                        channelName = cleanCfg.roomName,
                        uid = 0L
                    )
                } catch (t: Throwable) {
                    DiagnosticsLogger.log("SQUAD_ERR", "Token generation failed (${t.javaClass.simpleName}).")
                    null
                }
            } else {
                null
            }

            val appCtx = context.applicationContext ?: context
            var createdEngine: RtcEngine? = null
            var createdTrackId = -1

            try {
                val engineCfg = RtcEngineConfig().apply {
                    mContext = appCtx
                    mAppId = cleanCfg.appId
                    mEventHandler = eventHandler
                    mChannelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
                }
                val eng = RtcEngine.create(engineCfg)
                    ?: throw IllegalStateException("RtcEngine.create returned null")
                createdEngine = eng

                eng.disableVideo()
                eng.setChannelProfile(Constants.CHANNEL_PROFILE_LIVE_BROADCASTING)
                eng.setClientRole(Constants.CLIENT_ROLE_BROADCASTER)
                eng.setAudioProfile(Constants.AUDIO_PROFILE_MUSIC_STANDARD)

                // Pull decoded remote squad voices at exact 48 kHz mono matching SolDualAudioEngine
                val sinkRet = eng.setExternalAudioSink(true, SAMPLE_RATE, CHANNELS)
                if (sinkRet != 0) {
                    DiagnosticsLogger.log("SQUAD_WARN", "setExternalAudioSink returned $sinkRet.")
                }

                // Direct custom audio track: pushes our already-cleaned SolLuxe™ 3.0 Pure mic PCM
                val trackConfig = AudioTrackConfig().apply {
                    enableLocalPlayback = false
                }
                createdTrackId = eng.createCustomAudioTrack(
                    Constants.AudioTrackType.AUDIO_TRACK_DIRECT,
                    trackConfig
                )
                if (createdTrackId < 0) {
                    throw IllegalStateException("createCustomAudioTrack failed ($createdTrackId)")
                }

                // Build earphone/speaker AudioTrack BEFORE joining so remote audio plays immediately
                rebuildPlaybackTrackLocked(useVoiceCommPlayback)

                val joinOpts = ChannelMediaOptions().apply {
                    channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
                    clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
                    autoSubscribeAudio = true
                    autoSubscribeVideo = false
                    publishMicrophoneTrack = false
                    publishCustomAudioTrack = true
                    publishCustomAudioTrackId = createdTrackId
                    enableAudioRecordingOrPlayout = false
                }

                val joinRet = eng.joinChannel(generatedToken, cleanCfg.roomName, 0, joinOpts)
                if (joinRet != 0) {
                    throw IllegalStateException("joinChannel failed ($joinRet)")
                }

                synchronized(nativeCallLock) {
                    rtcEngine = eng
                    customAudioTrackId = createdTrackId
                }
                isActive = true
                isJoined = false
                statusText = "Squad Connecting: ${cleanCfg.roomName}..."
                val routeTag = if (useVoiceCommPlayback) "Speakerphone AEC" else "HD Media A2DP (Zero-Echo)"
                val authTag = if (generatedToken != null) "007 Token" else "AppID-Only"
                DiagnosticsLogger.log(
                    "SQUAD_VOICE",
                    "Connecting to Squad voice room '${cleanCfg.roomName}' ($routeTag • $authTag)..."
                )
                onStateChanged?.invoke()
                return true
            } catch (t: Throwable) {
                releasePlaybackTrackLocked()
                val failedEng = createdEngine
                val failedTrack = createdTrackId
                if (failedEng != null) {
                    Thread({
                        try {
                            if (failedTrack >= 0) failedEng.destroyCustomAudioTrack(failedTrack)
                            failedEng.leaveChannel()
                            RtcEngine.destroy()
                        } catch (_: Throwable) {
                        }
                    }, "SolSquadAbortCleanup").apply {
                        isDaemon = true
                        start()
                    }
                }
                statusText = "Squad Start Error (${t.javaClass.simpleName})"
                DiagnosticsLogger.log(
                    "SQUAD_ERR",
                    "Failed to start Squad voice room (${t.javaClass.simpleName}: ${t.message ?: "unknown"})."
                )
                onStateChanged?.invoke()
                return false
            }
        }
    }

    /**
     * Dynamically switches playback between HD Media A2DP (headphones) and Voice Communication
     * (Voice-Only speakerphone AEC) if a friend plugs or unplugs earphones mid-call.
     */
    fun refreshPlaybackRoute(useVoiceCommPlayback: Boolean) {
        if (!isActive) return
        if (playbackUsesVoiceComm == useVoiceCommPlayback && playbackTrack != null) return
        synchronized(playbackTrackLock) {
            if (!isActive) return
            rebuildPlaybackTrackLocked(useVoiceCommPlayback)
        }
        val tag = if (useVoiceCommPlayback) "Speakerphone AEC" else "HD Media A2DP"
        DiagnosticsLogger.log("SQUAD_VOICE", "Switched Squad playback route to $tag.")
    }

    private fun rebuildPlaybackTrackLocked(useVoiceCommPlayback: Boolean) {
        releasePlaybackTrackLocked()
        playbackUsesVoiceComm = useVoiceCommPlayback
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            val usage = if (useVoiceCommPlayback) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }

            val attrsBuilder = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // CRITICAL: Prevents Entire Screen AudioPlaybackCapture from double-capturing friends!
                attrsBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            }

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrsBuilder.build())
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuf, FRAME_BYTES * 6))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.play()
                playbackTrack = track
            } else {
                track.release()
            }
        } catch (t: Throwable) {
            DiagnosticsLogger.log("SQUAD_WARN", "Could not open Squad playback AudioTrack (${t.javaClass.simpleName}).")
        }
    }

    private fun releasePlaybackTrackLocked() {
        val tr = playbackTrack
        playbackTrack = null
        if (tr != null) {
            try { tr.pause() } catch (_: Exception) {}
            try { tr.flush() } catch (_: Exception) {}
            try { tr.stop() } catch (_: Exception) {}
            try { tr.release() } catch (_: Exception) {}
        }
    }

    /**
     * Called every 10 ms from [SolDualAudioEngine]'s real-time audio thread with the post-SolLuxe™ 3.0
     * cleaned 48 kHz mono float frame (480 samples). Zero heap allocations.
     */
    fun pushLocalMicFrame(cleanedMono480: FloatArray) {
        if (!isActive || !isJoined) return
        synchronized(nativeCallLock) {
            val eng = rtcEngine ?: return
            val trackId = customAudioTrackId
            if (trackId < 0) return

            pushByteBuf.clear()
            for (i in 0 until MONO_SAMPLES_PER_10MS) {
                val raw = cleanedMono480[i]
                val safe = if (raw.isFinite()) raw.coerceIn(-0.9999f, 0.9999f) else 0.0f
                val pcm16 = (safe * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
                pushByteBuf.putShort(pcm16)
            }
            try {
                eng.pushExternalAudioFrame(
                    pushBytes,
                    SystemClock.elapsedRealtime(),
                    SAMPLE_RATE,
                    CHANNELS,
                    Constants.BytesPerSample.TWO_BYTES_PER_SAMPLE,
                    trackId
                )
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Called every 10 ms from [SolDualAudioEngine]'s real-time audio thread:
     * 1. Pulls 480 mixed remote voice samples (960 bytes PCM16 LE) from Agora's external audio sink.
     * 2. Runs 80 Hz rumble HPF, smoothed Friends Mix % / Mute, and -2.0 dBFS scream safety limiter.
     * 3. Writes processed audio non-blockingly to the local earphone/speaker AudioTrack.
     * 4. Populates [outProcessedMono480] so [SolDualAudioEngine] mixes friends cleanly into YouTube AAC.
     */
    fun pullAndPlayRemoteFrame(outProcessedMono480: FloatArray): Boolean {
        if (!isActive || !isJoined) {
            remoteSpeechActive = false
            lastRemoteRms = 0.0f
            return false
        }

        val pulledOk = synchronized(nativeCallLock) {
            val eng = rtcEngine ?: return false
            pullDirectBuf.clear()
            try {
                eng.pullPlaybackAudioFrame(pullDirectBuf, FRAME_BYTES) == 0
            } catch (_: Throwable) {
                false
            }
        }

        if (!pulledOk) {
            outProcessedMono480.fill(0f)
            if (speechHoldFrames > 0) {
                speechHoldFrames--
                remoteSpeechActive = true
            } else {
                remoteSpeechActive = false
            }
            lastRemoteRms = 0.0f
            return false
        }

        val invScale = 1.0f / 32768.0f
        val targetMute = if (friendsMuted) 0.0f else 1.0f
        val targetGain = friendsGainLinear.coerceIn(0.0f, 2.0f)

        var sumSq = 0.0f
        playOutByteBuf.clear()

        for (i in 0 until MONO_SAMPLES_PER_10MS) {
            // Absolute indexed little-endian read works regardless of whether JNI advances ByteBuffer position
            val rawSample = pullDirectBuf.getShort(i * 2) * invScale

            // 1. 80 Hz 64-bit Butterworth HPF (removes desk thumps & laptop fan rumble)
            val xd = rawSample.toDouble()
            var y = hpfB0 * xd + hpfZ1
            if (!y.isFinite() || abs(y) < 1e-24) y = 0.0
            hpfZ1 = hpfB1 * xd - hpfA1 * y + hpfZ2
            hpfZ2 = hpfB2 * xd - hpfA2 * y
            if (!hpfZ1.isFinite() || abs(hpfZ1) < 1e-24) hpfZ1 = 0.0
            if (!hpfZ2.isFinite() || abs(hpfZ2) < 1e-24) hpfZ2 = 0.0

            // 2. Smooth Friends Mix % & 1-tap Mute
            friendsMuteSmooth += 0.015f * (targetMute - friendsMuteSmooth)
            friendsGainSmooth += 0.010f * (targetGain - friendsGainSmooth)
            var s = y.toFloat() * friendsGainSmooth * friendsMuteSmooth

            // 3. -2.0 dBFS (0.794f) Scream & Mic-Bump Safety Limiter (fast attack, smooth 80 ms release)
            val absS = abs(s)
            val desiredLim = if (absS > SCREAM_CEILING_LINEAR) {
                (SCREAM_CEILING_LINEAR / absS).coerceIn(0.15f, 1.0f)
            } else {
                1.0f
            }
            if (desiredLim < screamLimiterGain) {
                screamLimiterGain += 0.35f * (desiredLim - screamLimiterGain)
            } else {
                screamLimiterGain += 0.00026f * (1.0f - screamLimiterGain)
            }
            s = (s * screamLimiterGain).coerceIn(-SCREAM_CEILING_LINEAR, SCREAM_CEILING_LINEAR)

            outProcessedMono480[i] = s
            sumSq += s * s

            val outPcm = (s * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
            playOutByteBuf.putShort(outPcm)
        }

        val frameRms = sqrt(sumSq / MONO_SAMPLES_PER_10MS.toFloat())
        lastRemoteRms = frameRms
        if (frameRms > REMOTE_SPEECH_RMS_THRESHOLD) {
            speechHoldFrames = REMOTE_SPEECH_HOLD_FRAMES
            remoteSpeechActive = true
        } else if (speechHoldFrames > 0) {
            speechHoldFrames--
            remoteSpeechActive = true
        } else {
            remoteSpeechActive = false
        }

        // Write non-blockingly to local earphone/speaker AudioTrack so the 10 ms mixer thread never stalls
        val tr = playbackTrack
        if (tr != null) {
            try {
                tr.write(playOutBytes, 0, FRAME_BYTES, AudioTrack.WRITE_NON_BLOCKING)
            } catch (_: Throwable) {
            }
        }
        return true
    }

    fun leaveRoom() {
        val engToDestroy: RtcEngine?
        val trackToDestroy: Int
        val roomLabel: String

        synchronized(lifecycleLock) {
            if (!isActive && rtcEngine == null) return
            isActive = false
            isJoined = false
            remoteSpeechActive = false
            lastRemoteRms = 0.0f
            roomLabel = activeRoomName
            activeRoomName = ""
            activeAppId = ""
            activeAppCertificate = ""
            remoteUids.clear()

            synchronized(nativeCallLock) {
                engToDestroy = rtcEngine
                trackToDestroy = customAudioTrackId
                rtcEngine = null
                customAudioTrackId = -1
            }

            synchronized(playbackTrackLock) {
                releasePlaybackTrackLocked()
            }

            statusText = "Squad OFF"
            onStateChanged?.invoke()
        }

        if (roomLabel.isNotBlank()) {
            DiagnosticsLogger.log("SQUAD_VOICE", "Left Squad voice room '$roomLabel'.")
        }

        if (engToDestroy != null) {
            // Agora recommends destroying RtcEngine off callback/UI threads
            Thread({
                synchronized(nativeCallLock) {
                    try {
                        if (trackToDestroy >= 0) {
                            engToDestroy.destroyCustomAudioTrack(trackToDestroy)
                        }
                    } catch (_: Throwable) {
                    }
                    try {
                        engToDestroy.leaveChannel()
                    } catch (_: Throwable) {
                    }
                    try {
                        RtcEngine.destroy()
                    } catch (_: Throwable) {
                    }
                }
            }, "SolSquadDestroy").apply {
                isDaemon = true
                start()
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = SolDualAudioEngine.SAMPLE_RATE // 48,000 Hz
        const val CHANNELS = 1
        const val MONO_SAMPLES_PER_10MS = SolDualAudioEngine.MONO_SAMPLES_PER_10MS // 480 samples
        const val FRAME_BYTES = MONO_SAMPLES_PER_10MS * 2 * CHANNELS // 960 bytes PCM16 LE
        private const val SCREAM_CEILING_LINEAR = 0.794f // -2.0 dBFS safety ceiling
        private const val REMOTE_SPEECH_RMS_THRESHOLD = 0.012f
        private const val REMOTE_SPEECH_HOLD_FRAMES = 25 // 250 ms hold for smooth game ducking
    }
}

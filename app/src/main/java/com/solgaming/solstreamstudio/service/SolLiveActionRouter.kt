/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.service

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.widget.Toast
import com.solgaming.solstreamstudio.CodecCapabilityProbe
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.KeystoreVault
import com.solgaming.solstreamstudio.MicDspProcessor
import com.solgaming.solstreamstudio.PillActions
import com.solgaming.solstreamstudio.PillTelemetrySnapshot
import com.solgaming.solstreamstudio.SolDualAudioEngine
import com.solgaming.solstreamstudio.SolStreamService
import com.solgaming.solstreamstudio.SolVideoPipeline
import com.solgaming.solstreamstudio.StreamSettings
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Live In-Game Floating Pill & Notification Action Router (v1.7.1):
 * Handles all 50 real-time Audio DSP, SolClarity™ 3.0 Video Filter, SolShorts™ Loupe, Pro Overlay,
 * Privacy Blur, Scene, Clip, and Screenshot actions cleanly out of SolStreamService.kt.
 */
internal class SolLiveActionRouter(
    private val context: Context,
    private val mainHandler: Handler,
    private val host: Host
) : PillActions {

    interface Host {
        fun buildPillSnapshot(): PillTelemetrySnapshot
        fun getActiveSettings(): StreamSettings
        fun getVideoPipeline(): SolVideoPipeline?
        fun getAudioEngine(): SolDualAudioEngine?
        fun isBroadcastActive(): Boolean
        fun getActiveBitrateBps(): Int
        fun getMicWasMutedBeforeSceneSwitch(): Boolean
        fun setMicWasMutedBeforeSceneSwitch(muted: Boolean)
        fun setUserManuallyOverrodeSharp(overrode: Boolean)
        fun isManualKeyboardBlurOverride(): Boolean
        fun setManualKeyboardBlurOverride(enabled: Boolean)
        fun onLiveStateLabelChanged(label: String)
        fun onImeKeyboardVisibilityChanged(visible: Boolean)
        fun updateEffectiveKeyboardBlurState()
        fun cancelPendingSecurityBrbTransition()
        fun saveAndPushSettings(updated: StreamSettings)
        fun refreshPillAndDashboard(updateTelemetryToo: Boolean)
        fun updateNotificationStatus(text: String)
        fun onStepLiveBitrateBpsRequested(requestedBps: Int)
        fun onToggleCoolModeRequested()
        fun onStopConfirmed()
    }

    private var lastOverlayMicSwitchMs = 0L
    @Volatile private var lastClipMarkElapsedMs = 0L

    override fun getSnapshot(): PillTelemetrySnapshot = host.buildPillSnapshot()

    override fun onLiveStateLabelChanged(label: String) = host.onLiveStateLabelChanged(label)

    override fun onImeKeyboardVisibilityChanged(visible: Boolean) = host.onImeKeyboardVisibilityChanged(visible)

    override fun onToggleMicMute() {
        val dsp = host.getAudioEngine()?.micDsp ?: return
        val newMuted = !dsp.streamMicMuted
        dsp.streamMicMuted = newMuted
        if (newMuted) {
            host.getVideoPipeline()?.liveVoiceSpeaking = false
        }
        host.setMicWasMutedBeforeSceneSwitch(newMuted)
        host.refreshPillAndDashboard(updateTelemetryToo = true)
        host.updateNotificationStatus(if (newMuted) "LIVE (Stream Mic Muted)" else "LIVE Broadcast Active")
    }

    override fun onToggleGameMute() {
        val aEng = host.getAudioEngine() ?: return
        aEng.gameStreamMuted = !aEng.gameStreamMuted
        host.refreshPillAndDashboard(updateTelemetryToo = false)
    }

    override fun onCycleScene() {
        val vPipe = host.getVideoPipeline() ?: return
        host.cancelPendingSecurityBrbTransition()
        val prevScene = vPipe.activeSceneMode
        val next = when (prevScene) {
            "LIVE" -> "BRB"
            "BRB" -> "STARTING_SOON"
            else -> "LIVE"
        }
        vPipe.setSceneMode(next)
        host.getAudioEngine()?.streamSceneIsLive = (next == "LIVE")
        val settings = host.getActiveSettings()
        if (settings.brbMuteMicToo || prevScene == "SECURITY_ALERT") {
            val dsp = host.getAudioEngine()?.micDsp
            if (dsp != null) {
                if (prevScene == "LIVE" && next != "LIVE") {
                    host.setMicWasMutedBeforeSceneSwitch(dsp.streamMicMuted)
                    dsp.streamMicMuted = true
                    vPipe.liveVoiceSpeaking = false
                } else if (next == "LIVE") {
                    dsp.streamMicMuted = host.getMicWasMutedBeforeSceneSwitch()
                }
            }
        }
        val activeBps = host.getActiveBitrateBps()
        if (next != "LIVE") {
            vPipe.setBitrateOnFly(min(activeBps, 1_500_000))
        } else {
            vPipe.setBitrateOnFly(activeBps)
        }
        host.refreshPillAndDashboard(updateTelemetryToo = true)
    }

    override fun onMarkClip() = saveClipMarkerLive("In-Game ★ Clip")

    fun saveClipMarkerLive(label: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastClipMarkElapsedMs < 1500L) return
        lastClipMarkElapsedMs = nowElapsed

        val elapsedSec = if (DiagnosticsLogger.sessionStartMs > 0L) {
            max(0L, (System.currentTimeMillis() - DiagnosticsLogger.sessionStartMs) / 1000L)
        } else 0L
        val stamp = DiagnosticsLogger.markClipHighlight(elapsedSec, label, context)
        Toast.makeText(context, "★ Saved Clip Highlight @ $stamp!", Toast.LENGTH_SHORT).show()
        host.refreshPillAndDashboard(updateTelemetryToo = false)
    }

    override fun onTriggerCleanScreenshot() {
        val vPipe = host.getVideoPipeline()
        if (vPipe == null || !host.isBroadcastActive()) {
            Toast.makeText(context, "Start a live stream to capture a clean thumbnail.", Toast.LENGTH_SHORT).show()
            return
        }
        val accepted = vPipe.requestCleanScreenshot { result ->
            mainHandler.post {
                result.onSuccess { fileName ->
                    Toast.makeText(
                        context,
                        "📸 Saved clean thumbnail: Pictures/SolStream/$fileName",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        context,
                        "Screenshot failed: ${err.message ?: "try again"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        if (!accepted) {
            Toast.makeText(context, "Screenshot cooling down (wait 3s)...", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onToggleHudTelemetry() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(hudTelemetryEnabled = !s.hudTelemetryEnabled))
    }

    override fun onToggleQrOverlay() {
        val s = host.getActiveSettings()
        if (!s.qrOverlayEnabled && s.qrOverlayText.isBlank()) {
            Toast.makeText(
                context,
                "Set a YouTube, Discord, or creator link in Dashboard Card 3 first.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        host.saveAndPushSettings(s.copy(qrOverlayEnabled = !s.qrOverlayEnabled))
    }

    override fun onTogglePngTuber() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(pngTuberEnabled = !s.pngTuberEnabled))
    }

    override fun onCycleVoiceGender() {
        val s = host.getActiveSettings()
        val order = MicDspProcessor.GENDER_PROFILE_ORDER
        val curIdx = order.indexOf(s.voiceGenderProfile.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        host.saveAndPushSettings(MicDspProcessor.applyGenderProfileToSettings(s, next))
    }

    override fun onCycleVoicePreset() {
        val s = host.getActiveSettings()
        val order = MicDspProcessor.VOICE_PRESET_ORDER
        val curIdx = order.indexOf(s.voicePreset.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        host.saveAndPushSettings(MicDspProcessor.applyPresetToSettings(s, next))
    }

    override fun onCycleNsMode() {
        val s = host.getActiveSettings()
        val order = MicDspProcessor.NOISE_MODE_ORDER
        val curIdx = order.indexOf(s.noiseSuppressMode.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        val lvl = if (next != "OFF" && s.rnnoiseLevel == 0) 2 else s.rnnoiseLevel
        host.saveAndPushSettings(s.copy(noiseSuppressMode = next, rnnoiseLevel = lvl))
    }

    override fun onCycleRnnoiseLevel() {
        val s = host.getActiveSettings()
        val nextLvl = (s.rnnoiseLevel + 1) % 4
        val nextMode = if (nextLvl == 0) "OFF" else if (s.noiseSuppressMode == "OFF") "RNNOISE" else s.noiseSuppressMode
        host.saveAndPushSettings(s.copy(rnnoiseLevel = nextLvl, noiseSuppressMode = nextMode))
    }

    override fun onCycleHpf() {
        val s = host.getActiveSettings()
        val order = MicDspProcessor.HPF_CUTOFF_STEPS
        val curIdx = order.indexOf(s.hpfCutoffHz)
        val next = order[(curIdx + 1) % order.size]
        val profileDefault = KeystoreVault.resolveDefaultHpfForProfile(s.voiceGenderProfile)
        host.saveAndPushSettings(s.copy(hpfCutoffHz = next, hpfAutoMode = (next == profileDefault)))
    }

    override fun onToggleVoiceEq() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(voiceEqEnabled = !s.voiceEqEnabled))
    }

    override fun onToggleDeEsser() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(deEsserEnabled = !s.deEsserEnabled))
    }

    override fun onToggleVelvet() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(velvetWarmthEnabled = !s.velvetWarmthEnabled))
    }

    override fun onToggleSlowAgc() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(slowAgcEnabled = !s.slowAgcEnabled))
    }

    override fun onStepMicBoost(deltaPct: Int) {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(micGainPercent = (s.micGainPercent + deltaPct).coerceIn(50, 250)))
    }

    override fun onStepGameMix(deltaPct: Int) {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(gameGainPercent = (s.gameGainPercent + deltaPct).coerceIn(0, 250)))
    }

    override fun onToggleGameCinemaWide() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(gameCinemaWideEnabled = !s.gameCinemaWideEnabled))
    }

    override fun onToggleGameSubPunch() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(gameSubPunchEnabled = !s.gameSubPunchEnabled))
    }

    override fun onToggleGameFootstep() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(gameFootstepFocusEnabled = !s.gameFootstepFocusEnabled))
    }

    override fun onToggleGameBlastTamer() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(gameBlastTamerEnabled = !s.gameBlastTamerEnabled))
    }

    override fun onCycleDucking() {
        val s = host.getActiveSettings()
        val order = SolStreamService.VAD_DUCKING_STEPS
        val next = order[(order.indexOf(s.vadDuckingPercent) + 1) % order.size]
        host.saveAndPushSettings(s.copy(vadDuckingPercent = next))
    }

    override fun onCycleMicHardware() {
        val now = SystemClock.uptimeMillis()
        if (now - lastOverlayMicSwitchMs < 900L) return
        lastOverlayMicSwitchMs = now

        val inputs = CodecCapabilityProbe.listAvailableMicInputs(context)
        if (inputs.isEmpty()) return
        val s = host.getActiveSettings()
        val curIdx = inputs.indexOfFirst { it.deviceId == s.micDeviceId }
        val nextOpt = inputs[(curIdx + 1) % inputs.size]
        host.saveAndPushSettings(s.copy(micDeviceId = nextOpt.deviceId))
    }

    override fun onCycleUpscaler() {
        val s = host.getActiveSettings()
        val order = listOf("BILINEAR", "BICUBIC", "LANCZOS")
        val curIdx = order.indexOf(s.upscalerMode.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        host.saveAndPushSettings(s.copy(upscalerMode = next))
    }

    override fun onCycleFramingMode() {
        val s = host.getActiveSettings()
        val order = listOf("FIT", "STRETCH", "SMART", "FILL")
        val curIdx = order.indexOf(s.framingMode.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        host.saveAndPushSettings(s.copy(framingMode = next))
    }

    override fun onCycleSmartZoom() {
        val s = host.getActiveSettings()
        val order = SolStreamService.SMART_ZOOM_STEPS
        val curIdx = order.indexOf(s.smartZoomPercent)
        val next = order[(curIdx + 1) % order.size]
        val nextFraming = if (next > 100) "SMART" else s.framingMode
        host.saveAndPushSettings(s.copy(smartZoomPercent = next, framingMode = nextFraming))
    }

    override fun onToggleCinematicFilmic() {
        val s = host.getActiveSettings()
        val order = KeystoreVault.CINEMA_GRADE_ORDER
        val cur = KeystoreVault.sanitizeCinemaGradeMode(s.cinemaGradeMode)
        val curIdx = order.indexOf(cur).let { if (it < 0) 0 else it }
        val next = order[(curIdx + 1) % order.size]
        val updated = s.copy(cinemaGradeMode = next, cinematicFilmic = (next != "OFF"))
        host.saveAndPushSettings(updated)
        showFilterClashTipIfAny(updated)
    }

    override fun onToggleAmoledVivid() {
        val s = host.getActiveSettings()
        val updated = s.copy(amoledVivid = !s.amoledVivid)
        host.saveAndPushSettings(updated)
        if (updated.amoledVivid) showFilterClashTipIfAny(updated)
    }

    override fun onToggleShadowBoost() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(shadowBoost = !s.shadowBoost))
    }

    override fun onCycleColorTemp() {
        val s = host.getActiveSettings()
        val order = KeystoreVault.COLOR_TEMP_ORDER
        val cur = KeystoreVault.sanitizeColorTempFilter(s.colorTempFilter)
        val curIdx = order.indexOf(cur).let { if (it < 0) 2 else it }
        val next = order[(curIdx + 1) % order.size]
        val updated = s.copy(colorTempFilter = next)
        host.saveAndPushSettings(updated)
        showFilterClashTipIfAny(updated)
    }

    override fun onToggleLandscapeFlip() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(landscapeFlip = if (s.landscapeFlip == 180) 0 else 180))
    }

    override fun onToggleGpuSharpen() {
        host.setUserManuallyOverrodeSharp(true)
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(gpuSharpen = !s.gpuSharpen))
    }

    override fun onCycleOverlayPosition() {
        val s = host.getActiveSettings()
        val order = SolStreamService.OVERLAY_POSITION_ORDER
        if (!s.overlayImageEnabled) {
            host.saveAndPushSettings(s.copy(overlayImageEnabled = true, overlayPosition = order.first()))
            return
        }
        val idx = order.indexOf(s.overlayPosition.trim().uppercase(Locale.US))
        if (idx in 0 until order.size - 1) {
            host.saveAndPushSettings(s.copy(overlayImageEnabled = true, overlayPosition = order[idx + 1]))
        } else {
            host.saveAndPushSettings(s.copy(overlayImageEnabled = false, overlayPosition = order.first()))
        }
    }

    override fun onToggleLiveBanner() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(liveBannerEnabled = !s.liveBannerEnabled))
    }

    override fun onToggleMinimapShield() {
        val s = host.getActiveSettings()
        if (!s.minimapShieldEnabled) {
            host.saveAndPushSettings(s.copy(minimapShieldEnabled = true))
        } else {
            val zones = SolStreamService.PRIVACY_BLUR_ZONES
            val idx = zones.indexOf(s.minimapShieldCorner.trim().uppercase(Locale.US))
            if (idx in 0 until zones.size - 1) {
                host.saveAndPushSettings(s.copy(minimapShieldCorner = zones[idx + 1]))
            } else {
                host.saveAndPushSettings(s.copy(minimapShieldEnabled = false, minimapShieldCorner = "TOP_RIGHT"))
            }
        }
    }

    override fun onToggleManualKeyboardBlur() {
        host.setManualKeyboardBlurOverride(!host.isManualKeyboardBlurOverride())
        host.updateEffectiveKeyboardBlurState()
        host.refreshPillAndDashboard(updateTelemetryToo = false)
    }

    override fun onCycleShortsAnchor() {
        val s = host.getActiveSettings()
        val order = KeystoreVault.SHORTS_ANCHOR_ORDER
        val curIdx = order.indexOf(s.shortsVerticalAnchor.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        host.saveAndPushSettings(s.copy(shortsVerticalAnchor = next))
    }

    override fun onCycleShortsMinimapLoupe() {
        val s = host.getActiveSettings()
        val order = KeystoreVault.SHORTS_MINIMAP_LOUPE_ORDER
        val curIdx = order.indexOf(s.shortsMinimapLoupe.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        if (!next.equals("OFF", ignoreCase = true)) {
            host.getVideoPipeline()?.setLoupesPaused(false)
        }
        host.saveAndPushSettings(s.copy(shortsMinimapLoupe = next))
    }

    override fun onCycleShortsScoreLoupe() {
        val s = host.getActiveSettings()
        val order = KeystoreVault.SHORTS_SCORE_LOUPE_ORDER
        val curIdx = order.indexOf(s.shortsScoreLoupe.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        if (!next.equals("OFF", ignoreCase = true)) {
            host.getVideoPipeline()?.setLoupesPaused(false)
        }
        host.saveAndPushSettings(s.copy(shortsScoreLoupe = next))
    }

    override fun onToggleShortsHeaderLayout() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(shortsHeaderLayout = !s.shortsHeaderLayout))
    }

    override fun onToggleLoupesPaused() {
        val vPipe = host.getVideoPipeline() ?: return
        val s = host.getActiveSettings()
        val hasAnyLoupe = !s.shortsScoreLoupe.equals("OFF", ignoreCase = true) ||
            (!s.shortsMinimapLoupe.equals("OFF", ignoreCase = true) &&
                !SolVideoPipeline.isMinimapLoupeSuppressedByShield(
                    s.shortsMinimapLoupe,
                    s.minimapShieldEnabled,
                    s.minimapShieldCorner
                ))
        if (!hasAnyLoupe) {
            Toast.makeText(
                context,
                "Turn on FeedL or MapL first to use 1-tap Lobby Loupe Pause.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        vPipe.setLoupesPaused(!vPipe.liveShortsLoupesPaused)
        host.refreshPillAndDashboard(updateTelemetryToo = false)
    }

    override fun onStepLiveBitrate(dir: Int) {
        val s = host.getActiveSettings()
        val destMaxKbps = KeystoreVault.maxVideoBitrateKbpsForDestination(s)
        val stepsKbps = SolStreamService.MASTER_BITRATE_LADDER_KBPS.filter { it <= destMaxKbps }
        if (stepsKbps.isEmpty()) return
        val curKbps = host.getActiveBitrateBps() / 1000
        val closestIdx = stepsKbps.indices.minByOrNull { abs(stepsKbps[it] - curKbps) } ?: 0
        val nextIdx = (closestIdx + dir).coerceIn(0, stepsKbps.lastIndex)
        host.onStepLiveBitrateBpsRequested(stepsKbps[nextIdx] * 1000)
    }

    override fun onToggleAbr() {
        val s = host.getActiveSettings()
        host.saveAndPushSettings(s.copy(adaptiveBitrate = !s.adaptiveBitrate))
    }

    override fun onToggleThermal30FpsSaver() = host.onToggleCoolModeRequested()

    override fun onStopConfirmed() = host.onStopConfirmed()

    private fun showFilterClashTipIfAny(s: StreamSettings) {
        KeystoreVault.resolveFilterClashTip(
            cinemaGradeMode = s.cinemaGradeMode,
            colorTempFilter = s.colorTempFilter,
            amoledVivid = s.amoledVivid
        )?.let { tip ->
            Toast.makeText(context, tip, Toast.LENGTH_SHORT).show()
        }
    }
}

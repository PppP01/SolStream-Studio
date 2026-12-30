/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.ui

import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import com.solgaming.solstreamstudio.DeviceScanSummary
import com.solgaming.solstreamstudio.DeviceTier
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.KeystoreVault
import com.solgaming.solstreamstudio.MicDspProcessor
import com.solgaming.solstreamstudio.SolSceneAssetStore
import com.solgaming.solstreamstudio.SolStreamService
import com.solgaming.solstreamstudio.StreamSettings
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Pure Dashboard Settings Step/Cycle Engine, Tier-Customization Detector & System Intent Teleporters:
 * Offloads ~460 lines of state transitions, platform limit checks, and OEM setup launchers from MainActivity.kt.
 */
internal object DashboardSettingsHelper {

    data class SettingChangeResult(
        val updated: StreamSettings?,
        val requiresRestartIfLive: Boolean = false,
        val toastMessage: String? = null,
        val showFilterClashTip: Boolean = false
    )

    fun formatBitrateMbps(kbps: Int): String {
        val mbps = kbps / 1000.0
        return if (mbps < 10.0 && (kbps % 1000) != 0) {
            String.format(Locale.US, "%.1f Mbps", mbps)
        } else {
            String.format(Locale.US, "%.0f Mbps", mbps)
        }
    }

    fun activeStrictDestinationName(settings: StreamSettings): String = when {
        KeystoreVault.isTwitchLimited(settings) -> "Twitch"
        KeystoreVault.isKickLimited(settings) -> "Kick"
        else -> settings.platformPreset
    }

    /**
     * Detects whether the user modified core Video/Audio tier parameters away from the active tier preset
     * so Card 0 honestly displays "Active Tier: Flagship (Customized)" instead of an outdated preset summary.
     */
    fun isCustomizedFromTier(
        settings: StreamSettings,
        tier: DeviceTier,
        scan: DeviceScanSummary?
    ): Boolean {
        val baseline = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(settings, tier, scan)
        val curLong = max(settings.width, settings.height)
        val baseLong = max(baseline.width, baseline.height)
        return !settings.codec.equals(baseline.codec, ignoreCase = true) ||
            curLong != baseLong ||
            settings.fps != baseline.fps ||
            settings.targetBitrateKbps != baseline.targetBitrateKbps ||
            !settings.upscalerMode.equals(baseline.upscalerMode, ignoreCase = true) ||
            KeystoreVault.sanitizeCinemaGradeMode(settings.cinemaGradeMode) !=
            KeystoreVault.sanitizeCinemaGradeMode(baseline.cinemaGradeMode) ||
            settings.amoledVivid != baseline.amoledVivid ||
            settings.audioBitrateKbps != baseline.audioBitrateKbps
    }

    fun formatActiveTierLabel(tier: DeviceTier, isCustomized: Boolean): String {
        return if (isCustomized) "${tier.title} (Customized)" else tier.title
    }

    fun friendlyAssetSlotName(slot: SolSceneAssetStore.AssetSlot): String = when (slot) {
        SolSceneAssetStore.AssetSlot.STARTING_SOON -> "Starting Soon Graphic"
        SolSceneAssetStore.AssetSlot.BRB_SCENE -> "BRB Privacy Graphic"
        SolSceneAssetStore.AssetSlot.OVERLAY_PNG -> ".PNG Stream Logo"
        SolSceneAssetStore.AssetSlot.SHORTS_POSTER -> "9:16 Shorts Poster"
        SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE -> "PNGTuber Idle Avatar"
        SolSceneAssetStore.AssetSlot.PNGTUBER_TALK -> "PNGTuber Talking Avatar"
    }

    fun readAppVersionName(context: Context): String {
        val fallback = DiagnosticsLogger.ENGINE_VERSION.removePrefix("v")
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.removeSuffix("-debug") ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    fun readClipboardTextSafely(context: Context): String? {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0).coerceToText(context)?.toString()?.trim()
        } catch (_: Exception) {
            null
        }
    }

    // === PURE VIDEO & PLATFORM SETTING TRANSFORMERS ===

    fun computeResolutionDirect(settings: StreamSettings, longW: Int, shortH: Int): SettingChangeResult {
        val maxLong = KeystoreVault.maxLongSideForDestination(settings)
        if (longW > maxLong) {
            return SettingChangeResult(
                updated = null,
                toastMessage = "${activeStrictDestinationName(settings)} standard RTMP caps resolution at 1080p."
            )
        }
        return SettingChangeResult(
            updated = settings.copy(width = longW, height = shortH),
            requiresRestartIfLive = true
        )
    }

    fun computeNextResolution(settings: StreamSettings): SettingChangeResult {
        val maxLong = KeystoreVault.maxLongSideForDestination(settings)
        val tiers = listOf(
            640 to 360,
            854 to 480,
            1280 to 720,
            1920 to 1080,
            2560 to 1440,
            3840 to 2160
        ).filter { it.first <= maxLong }
        val curLong = max(settings.width, settings.height)
        val curIdx = tiers.indexOfFirst { it.first == curLong }.let { if (it < 0) tiers.lastIndex else it }
        val (nextW, nextH) = tiers[(curIdx + 1) % tiers.size]
        return SettingChangeResult(
            updated = settings.copy(width = nextW, height = nextH),
            requiresRestartIfLive = true
        )
    }

    fun computeCodecDirect(
        settings: StreamSettings,
        scan: DeviceScanSummary,
        codecKey: String
    ): SettingChangeResult {
        if (KeystoreVault.isStrictH264Destination(settings) && codecKey != "H264") {
            return SettingChangeResult(
                updated = null,
                toastMessage = "${activeStrictDestinationName(settings)} standard RTMP requires H.264 — codec is locked to H.264."
            )
        }
        val av1Ok = scan.av1Hardware != null &&
            (scan.av1Hardware.supports1440p60 || scan.av1Hardware.supports1080p60)
        if (codecKey == "AV1" && !av1Ok) {
            return SettingChangeResult(
                updated = null,
                toastMessage = "This processor has no Hardware AV1 Encoder (CPU-SW AV1 is blocked to protect game FPS). Using Hardware HEVC!"
            )
        }
        if (codecKey == "AV1" && settings.hdr10Enabled) {
            return SettingChangeResult(
                updated = settings.copy(codec = "AV1", hdr10Enabled = false),
                requiresRestartIfLive = true,
                toastMessage = "Switched to 8-bit SDR AV1 (YouTube Live HDR10 requires HEVC Main10)."
            )
        }
        return SettingChangeResult(
            updated = settings.copy(codec = codecKey),
            requiresRestartIfLive = true
        )
    }

    fun computeOrientationAndFlip(settings: StreamSettings, isLive: Boolean): SettingChangeResult {
        if (isLive && !settings.isVertical) {
            val nextFlip = if (settings.landscapeFlip == 0) 180 else 0
            return SettingChangeResult(
                updated = settings.copy(landscapeFlip = nextFlip),
                requiresRestartIfLive = false
            )
        }
        return when {
            !settings.isVertical && settings.landscapeFlip == 0 ->
                SettingChangeResult(settings.copy(isVertical = false, landscapeFlip = 180), requiresRestartIfLive = false)
            !settings.isVertical && settings.landscapeFlip == 180 ->
                SettingChangeResult(
                    settings.copy(isVertical = true, landscapeFlip = 0, dualFormatCompanionEnabled = false),
                    requiresRestartIfLive = true
                )
            else ->
                SettingChangeResult(settings.copy(isVertical = false, landscapeFlip = 0), requiresRestartIfLive = true)
        }
    }

    fun computeBitrateStep(settings: StreamSettings, delta: Int): SettingChangeResult {
        val destMaxKbps = KeystoreVault.maxVideoBitrateKbpsForDestination(settings)
        val ladder = SolStreamService.MASTER_BITRATE_LADDER_KBPS.filter { it <= destMaxKbps }
        if (ladder.isEmpty()) return SettingChangeResult(null)
        val cur = settings.targetBitrateKbps
        val nearestIdx = ladder.indices.minByOrNull { abs(ladder[it] - cur) } ?: 0
        if (delta > 0 && nearestIdx == ladder.lastIndex && KeystoreVault.isStrictH264Destination(settings)) {
            return SettingChangeResult(
                updated = null,
                toastMessage = "${activeStrictDestinationName(settings)} standard RTMP caps video bitrate at ${destMaxKbps / 1000} Mbps."
            )
        }
        val nextIdx = (nearestIdx + delta).coerceIn(0, ladder.lastIndex)
        return SettingChangeResult(settings.copy(targetBitrateKbps = ladder[nextIdx]))
    }

    fun computeRateControlToggle(settings: StreamSettings): SettingChangeResult {
        if (KeystoreVault.isStrictCbrDestination(settings)) {
            return SettingChangeResult(
                updated = null,
                toastMessage = "${activeStrictDestinationName(settings)} requires CBR rate control (VBR disabled)."
            )
        }
        return SettingChangeResult(settings.copy(useVbr = !settings.useVbr), requiresRestartIfLive = true)
    }

    fun computeHdr10Toggle(settings: StreamSettings): SettingChangeResult {
        if (KeystoreVault.isStrictH264Destination(settings)) {
            return SettingChangeResult(
                updated = null,
                toastMessage = "10-Bit HDR10 requires YouTube HEVC — unavailable on ${activeStrictDestinationName(settings)}."
            )
        }
        val nextHdr = !settings.hdr10Enabled
        if (nextHdr && settings.codec.equals("AV1", ignoreCase = true)) {
            return SettingChangeResult(
                updated = settings.copy(codec = "HEVC", hdr10Enabled = true),
                requiresRestartIfLive = true,
                toastMessage = "Switched Codec to HEVC Main10 (YouTube Live HDR10 requires HEVC, not AV1)."
            )
        }
        val toast = if (nextHdr && !settings.codec.equals("HEVC", ignoreCase = true)) {
            "YouTube Live HDR10 (HLG) requires Codec: HEVC + 'Turn on manual settings' OFF in YouTube Studio."
        } else null
        return SettingChangeResult(
            updated = settings.copy(hdr10Enabled = nextHdr),
            requiresRestartIfLive = true,
            toastMessage = toast
        )
    }

    fun computeNextUpscaler(settings: StreamSettings): StreamSettings {
        val order = listOf("BILINEAR", "BICUBIC", "LANCZOS")
        val curIdx = order.indexOf(settings.upscalerMode.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(upscalerMode = order[(curIdx + 1) % order.size])
    }

    fun computeNextSmartZoom(settings: StreamSettings): StreamSettings {
        val zooms = SolStreamService.SMART_ZOOM_STEPS
        val curIdx = zooms.indexOf(settings.smartZoomPercent)
        val next = zooms[(curIdx + 1) % zooms.size]
        val nextFraming = if (next > 100) "SMART" else settings.framingMode
        return settings.copy(framingMode = nextFraming, smartZoomPercent = next)
    }

    fun computeNextCinemaGrade(settings: StreamSettings): SettingChangeResult {
        val order = KeystoreVault.CINEMA_GRADE_ORDER
        val cur = KeystoreVault.sanitizeCinemaGradeMode(settings.cinemaGradeMode)
        val curIdx = order.indexOf(cur).let { if (it < 0) 0 else it }
        val next = order[(curIdx + 1) % order.size]
        return SettingChangeResult(
            updated = settings.copy(cinemaGradeMode = next, cinematicFilmic = (next != "OFF")),
            showFilterClashTip = true
        )
    }

    fun computeNextColorTemp(settings: StreamSettings): SettingChangeResult {
        val order = KeystoreVault.COLOR_TEMP_ORDER
        val cur = KeystoreVault.sanitizeColorTempFilter(settings.colorTempFilter)
        val curIdx = order.indexOf(cur).let { if (it < 0) 2 else it }
        val next = order[(curIdx + 1) % order.size]
        return SettingChangeResult(
            updated = settings.copy(colorTempFilter = next),
            showFilterClashTip = true
        )
    }

    fun computeUnifiedOverlayLogo(settings: StreamSettings): StreamSettings {
        val order = SolStreamService.OVERLAY_POSITION_ORDER
        if (!settings.overlayImageEnabled) {
            return settings.copy(overlayImageEnabled = true, overlayPosition = order.first())
        }
        val idx = order.indexOf(settings.overlayPosition.trim().uppercase(Locale.US))
        return if (idx in 0 until order.size - 1) {
            settings.copy(overlayImageEnabled = true, overlayPosition = order[idx + 1])
        } else {
            settings.copy(overlayImageEnabled = false, overlayPosition = order.first())
        }
    }

    fun computeNextShortsBackdrop(settings: StreamSettings): StreamSettings {
        val order = listOf("BLUR", "DARK", "POSTER")
        val curIdx = order.indexOf(settings.shortsBackdropMode.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(shortsBackdropMode = order[(curIdx + 1) % order.size])
    }

    fun computeNextMinimapShield(settings: StreamSettings): StreamSettings {
        if (!settings.minimapShieldEnabled) {
            return settings.copy(minimapShieldEnabled = true, minimapShieldCorner = "TOP_RIGHT")
        }
        val zones = SolStreamService.PRIVACY_BLUR_ZONES
        val idx = zones.indexOf(settings.minimapShieldCorner.trim().uppercase(Locale.US))
        return if (idx in 0 until zones.size - 1) {
            settings.copy(minimapShieldEnabled = true, minimapShieldCorner = zones[idx + 1])
        } else {
            settings.copy(minimapShieldEnabled = false, minimapShieldCorner = "TOP_RIGHT")
        }
    }

    fun computeNextGlEngine(settings: StreamSettings): StreamSettings {
        val order = listOf("AUTO", "ES30", "ES20")
        val curIdx = order.indexOf(settings.glEngineMode.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(glEngineMode = order[(curIdx + 1) % order.size])
    }

    fun computeNextRoiMode(settings: StreamSettings): StreamSettings {
        val order = listOf("AUTO", "CENTER", "HUD", "OFF")
        val curIdx = order.indexOf(settings.roiMode.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(roiMode = order[(curIdx + 1) % order.size])
    }

    fun computeNextKeyframeInterval(settings: StreamSettings): SettingChangeResult {
        if (KeystoreVault.isStrictH264Destination(settings)) {
            return SettingChangeResult(
                updated = null,
                toastMessage = "${activeStrictDestinationName(settings)} requires a 2-second IDR keyframe interval (B-Frames locked to 0)."
            )
        }
        val nextKf = if (settings.keyframeIntervalSec == 2) 1 else 2
        return SettingChangeResult(
            updated = settings.copy(keyframeIntervalSec = nextKf, maxBFrames = 0),
            requiresRestartIfLive = true
        )
    }

    fun computeNextQpAndLatency(settings: StreamSettings): StreamSettings {
        val (qp, lowLat) = when {
            settings.qpMaxCap == 0 && settings.lowLatencyCodecHint -> 32 to true
            settings.qpMaxCap == 32 -> 36 to true
            settings.qpMaxCap == 36 -> 38 to true
            settings.qpMaxCap == 38 -> 42 to true
            settings.qpMaxCap == 42 -> 0 to false
            else -> 0 to true
        }
        return settings.copy(qpMaxCap = qp, lowLatencyCodecHint = lowLat)
    }

    fun nextCornerInOrder(currentCorner: String): String {
        val order = SolStreamService.CORNER_POSITION_ORDER
        val idx = order.indexOf(currentCorner.trim().uppercase(Locale.US))
        return order[(idx + 1) % order.size]
    }

    fun nextPngTuberSize(currentSize: Int): Int {
        val steps = listOf(12, 15, 18, 22, 26, 30)
        val idx = steps.indexOf(currentSize)
        return steps[(idx + 1) % steps.size]
    }

    fun computeNextShortsAnchor(settings: StreamSettings): StreamSettings {
        val order = KeystoreVault.SHORTS_ANCHOR_ORDER
        val curIdx = order.indexOf(settings.shortsVerticalAnchor.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(shortsVerticalAnchor = order[(curIdx + 1) % order.size])
    }

    fun computeNextShortsMinimapLoupe(settings: StreamSettings): StreamSettings {
        val order = KeystoreVault.SHORTS_MINIMAP_LOUPE_ORDER
        val curIdx = order.indexOf(settings.shortsMinimapLoupe.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(shortsMinimapLoupe = order[(curIdx + 1) % order.size])
    }

    fun computeNextShortsScoreLoupe(settings: StreamSettings): StreamSettings {
        val order = KeystoreVault.SHORTS_SCORE_LOUPE_ORDER
        val curIdx = order.indexOf(settings.shortsScoreLoupe.trim().uppercase(Locale.US)).let { if (it < 0) 0 else it }
        return settings.copy(shortsScoreLoupe = order[(curIdx + 1) % order.size])
    }

    fun computeNextCompanionBitrate(settings: StreamSettings): StreamSettings {
        val steps = SolStreamService.COMPANION_BITRATE_STEPS_KBPS
        val idx = steps.indexOfFirst { it == settings.dualFormatBitrateKbps }
        return settings.copy(dualFormatBitrateKbps = steps[(idx + 1) % steps.size])
    }

    // === PURE AUDIO SETTING TRANSFORMERS ===

    fun computeNextMicSource(settings: StreamSettings): StreamSettings {
        val next = when (settings.micAudioSource) {
            0 -> 1
            1 -> 6
            6 -> 7
            else -> 0
        }
        return settings.copy(micAudioSource = next)
    }

    fun computeNextAudioBitrate(settings: StreamSettings): StreamSettings {
        val maxAac = KeystoreVault.maxAudioBitrateKbpsForDestination(settings)
        val rates = listOf(64, 96, 128, 160, 192, 256, 320).filter { it <= maxAac }
        val curIdx = rates.indexOf(settings.audioBitrateKbps).let { if (it < 0) rates.lastIndex else it }
        return settings.copy(audioBitrateKbps = rates[(curIdx + 1) % rates.size])
    }

    fun computeNextVoicePreset(settings: StreamSettings): StreamSettings {
        val order = MicDspProcessor.VOICE_PRESET_ORDER
        val curIdx = order.indexOf(settings.voicePreset.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        return MicDspProcessor.applyPresetToSettings(settings, next)
    }

    fun computeNextNoiseSuppressMode(settings: StreamSettings): StreamSettings {
        val order = MicDspProcessor.NOISE_MODE_ORDER
        val curIdx = order.indexOf(settings.noiseSuppressMode.trim().uppercase(Locale.US))
        val next = order[(curIdx + 1) % order.size]
        val nextLvl = if (next != "OFF" && settings.rnnoiseLevel == 0) 2 else settings.rnnoiseLevel
        return settings.copy(noiseSuppressMode = next, rnnoiseLevel = nextLvl)
    }

    fun computeNextHpf(settings: StreamSettings): StreamSettings {
        val order = MicDspProcessor.HPF_CUTOFF_STEPS
        val curIdx = order.indexOf(settings.hpfCutoffHz)
        val next = order[(curIdx + 1) % order.size]
        val profileDefault = KeystoreVault.resolveDefaultHpfForProfile(settings.voiceGenderProfile)
        return settings.copy(hpfCutoffHz = next, hpfAutoMode = (next == profileDefault))
    }

    fun computeNextMicGain(settings: StreamSettings): StreamSettings {
        val steps = SolStreamService.MIC_GAIN_STEPS
        return settings.copy(micGainPercent = steps[(steps.indexOf(settings.micGainPercent) + 1) % steps.size])
    }

    fun computeNextGameGain(settings: StreamSettings): StreamSettings {
        val steps = SolStreamService.GAME_GAIN_STEPS
        return settings.copy(gameGainPercent = steps[(steps.indexOf(settings.gameGainPercent) + 1) % steps.size])
    }

    fun computeNextDucking(settings: StreamSettings): StreamSettings {
        val order = SolStreamService.VAD_DUCKING_STEPS
        return settings.copy(vadDuckingPercent = order[(order.indexOf(settings.vadDuckingPercent) + 1) % order.size])
    }

    fun computeNextMicSyncDelay(settings: StreamSettings): StreamSettings {
        val delays = SolStreamService.MIC_SYNC_DELAY_STEPS
        return settings.copy(micSyncDelayMs = delays[(delays.indexOf(settings.micSyncDelayMs) + 1) % delays.size])
    }

    fun computeNextExtraSafeguards(settings: StreamSettings): StreamSettings {
        val (brbMute, wifiLow) = when {
            settings.brbMuteMicToo && !settings.wifiLowLatencyLock -> true to true
            settings.brbMuteMicToo && settings.wifiLowLatencyLock -> false to false
            else -> true to false
        }
        return settings.copy(brbMuteMicToo = brbMute, wifiLowLatencyLock = wifiLow)
    }

    // === SYSTEM SETTINGS & EXTERNAL APP LAUNCHERS ===

    fun openYouTubeStudioInBrowser(context: Context) {
        Toast.makeText(
            context,
            "Opening YouTube Studio — tap Go Live icon -> copy your Default Variable Stream Key (keep Manual resolution OFF)!",
            Toast.LENGTH_LONG
        ).show()
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://studio.youtube.com")))
        } catch (_: Exception) {
        }
    }

    fun openYouTubeAppQuick(context: Context) {
        try {
            val pkgIntent = context.packageManager.getLaunchIntentForPackage("com.google.android.youtube")
            if (pkgIntent != null) {
                context.startActivity(pkgIntent)
            } else {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://m.youtube.com")))
            }
        } catch (_: Exception) {
        }
    }

    fun openPlayStoreUpdatePage(context: Context) {
        val (marketUrl, webUrl) = DashboardDialogs.buildPlayStoreListingUrls(context.packageName)
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(marketUrl)))
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)))
            } catch (_: Exception) {
                Toast.makeText(context, "Could not open Google Play Store on this device.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openDeveloperYouTubeChannel(context: Context) {
        Toast.makeText(
            context,
            "Opening @Sol_CODM on YouTube — thank you for subscribing & supporting!",
            Toast.LENGTH_LONG
        ).show()
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/@Sol_CODM?sub_confirmation=1")))
        } catch (_: Exception) {
        }
    }

    fun openAccessibilitySettingsDirect(context: Context, alreadyEnabled: Boolean) {
        try {
            if (!alreadyEnabled) {
                Toast.makeText(
                    context,
                    "Installed apps -> SolStream Studio -> switch ON to enable the floating broadcast dock.",
                    Toast.LENGTH_LONG
                ).show()
            }
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            try { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    fun openAppInfoSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            )
        } catch (_: Exception) {
            try { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    fun openBatteryUnrestricted(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
                Toast.makeText(
                    context,
                    "Tap Battery → select 'Unrestricted' so Android never kills long streams!",
                    Toast.LENGTH_LONG
                ).show()
                val openedAppInfo = runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    )
                }.isSuccess
                if (!openedAppInfo) {
                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
                return
            }

            val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
            val oemIntents = mutableListOf<Intent>()
            when {
                brand.contains("vivo") || brand.contains("iqoo") -> {
                    oemIntents.add(Intent().setComponent(ComponentName("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity")))
                    oemIntents.add(Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")))
                }
                brand.contains("xiaomi") || brand.contains("poco") || brand.contains("redmi") -> {
                    oemIntents.add(Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")))
                }
                brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") -> {
                    oemIntents.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")))
                }
            }
            for (intent in oemIntents) {
                if (runCatching { context.startActivity(intent) }.isSuccess) {
                    Toast.makeText(context, "Battery is Unrestricted ✓ Opened OEM Background Autostart guard.", Toast.LENGTH_LONG).show()
                    return
                }
            }
            if (brand.contains("samsung")) {
                Toast.makeText(
                    context,
                    "Battery is Unrestricted ✓ Also add SolStream & your game in Device Care → Memory → Excluded apps!",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(context, "Battery is already Unrestricted ✓", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                openAppInfoSettings(context)
            }
        }
    }
}

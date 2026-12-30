/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.Manifest
import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.solgaming.solstreamstudio.recorder.SolHudAndQrRenderer
import com.solgaming.solstreamstudio.security.SolSecurityShield
import com.solgaming.solstreamstudio.ui.DashboardDialogs
import com.solgaming.solstreamstudio.ui.DashboardSettingsHelper
import com.solgaming.solstreamstudio.ui.DashboardUiKit
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var appVersionName: String
    private lateinit var settings: StreamSettings
    private lateinit var scanSummary: DeviceScanSummary
    private var micOptions: List<MicInputOption> = emptyList()
    private var lastIdleHealth: LiveHardwareHealth? = null
    private var showStreamKeyPlain = false
    private var vaultUnlockedForSession = false
    private var vaultFieldsPopulated = false
    private var userModifiedSettingsBeforeScan = false
    private var preflightManuallyExpanded = false
    private var askedRuntimePermOnce = false
    private var lastDashboardStopTapMs = 0L
    private var activeStudioProfileSlot = -1
    private var suppressSeekBarCallback = false
    private var pendingAssetPickSlot: SolSceneAssetStore.AssetSlot = SolSceneAssetStore.AssetSlot.BRB_SCENE
    private var benchmarkTargetAppName: String = "Other Streaming App"

    private val uiHandler = Handler(Looper.getMainLooper())
    private val micTestBusy = AtomicBoolean(false)
    private val hwScanBusy = AtomicBoolean(false)
    private val goLiveWaitBusy = AtomicBoolean(false)

    private val serviceStateListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                settings = KeystoreVault.enforcePlatformLimits(KeystoreVault.loadSettings(this)).first
                refreshAllUi()
            }
        }
    }

    // Responsive Layout Containers (Android 10–18 Phones, Foldables & Tablets)
    private lateinit var fixedHeaderBox: LinearLayout
    private lateinit var mainContentContainer: LinearLayout
    private var lastInsetLeft = 0
    private var lastInsetTop = 0
    private var lastInsetRight = 0
    private var lastInsetBottom = 0

    // Header, Glanceable Chips, Protect Banner & Hero Bar
    private lateinit var tvHeaderSubtitle: TextView
    private lateinit var tvChipAudio: TextView
    private lateinit var tvChipVideo: TextView
    private lateinit var tvChipProtection: TextView
    private lateinit var boxProtectBanner: LinearLayout
    private lateinit var tvProtectTitle: TextView
    private lateinit var tvProtectTip: TextView
    private lateinit var btnProtectAction: Button
    private lateinit var tvLiveBanner: TextView
    private lateinit var tvHeroResValue: TextView
    private lateinit var tvHeroFpsValue: TextView
    private lateinit var tvHeroBitrateValue: TextView
    private lateinit var btnReapproveCapture: Button
    private val tierButtons = mutableMapOf<DeviceTier, Button>()
    private lateinit var tvTierDescription: TextView

    // Card 1: Pre-Flight Readiness & Auto-Collapse
    private lateinit var tvPreflightStatus: TextView
    private lateinit var tvPreflightAudioWifiLine: TextView
    private lateinit var btnPreflightCollapsedToggle: Button
    private lateinit var boxPreflightButtonsContainer: LinearLayout
    private lateinit var tvRestrictedHint: TextView
    private lateinit var btnGrantMicNotif: Button
    private lateinit var btnUnrestrictedBatt: Button
    private lateinit var btnTapAccessibilityFirst: Button
    private lateinit var btnUnlockRestricted: Button

    // Card 2: Studio Profiles, Key Vault, Biometric Lock, SolShield™ & Simulcast
    private val studioProfileButtons = mutableListOf<Button>()
    private val platformPillButtons = mutableMapOf<String, Button>()
    private lateinit var etRtmpsUrl: EditText
    private lateinit var tvVaultSecurityLabel: TextView
    private lateinit var tvKeyStatusBadge: TextView
    private lateinit var etStreamKey: EditText
    private lateinit var btnPasteKey: Button
    private lateinit var btnShowHideKey: Button
    private lateinit var btnClearKey: Button
    private lateinit var btnSaveVault: Button
    private lateinit var btnVaultBiometricLock: Button
    private lateinit var btnSolShieldToggle: Button
    private lateinit var btnToggleSimulcastDrawer: Button
    private lateinit var boxSimulcastDrawer: LinearLayout
    private lateinit var etShortsKey: EditText
    private lateinit var btnUseShortsSlot: Button
    private lateinit var btnSimulcastMode: Button
    private lateinit var btnSimulcastTwitch: Button
    private lateinit var etTwitchUrl: EditText
    private lateinit var etTwitchKey: EditText
    private lateinit var btnSimulcastKick: Button
    private lateinit var etKickUrl: EditText
    private lateinit var etKickKey: EditText
    private lateinit var btnDualCompanion: Button
    private lateinit var btnCompanionBitrate: Button
    private lateinit var btnNetTest: Button
    private lateinit var tvNetTestResult: TextView

    // Card 3: SolClarity™ 3.0 Video Engine, SolShorts™ Studio & Pro Overlays
    private val resPillButtons = mutableMapOf<Int, Button>()
    private val codecPillButtons = mutableMapOf<String, Button>()
    private val fpsPillButtons = mutableMapOf<Int, Button>()
    private val framingPillButtons = mutableMapOf<String, Button>()
    private lateinit var tvVideoStatusLine: TextView
    private lateinit var btnOrientationFlip: Button
    private lateinit var btnBitrateDown: Button
    private lateinit var btnBitrateCycle: Button
    private lateinit var btnBitrateUp: Button
    private lateinit var btnRateControl: Button
    private lateinit var btnAbr: Button
    private lateinit var btnUpscaler: Button
    private lateinit var btnSmartZoom: Button
    private lateinit var btnFilmic: Button
    private lateinit var btnAmoledVivid: Button
    private lateinit var btnShadowBoost: Button
    private lateinit var btnColorTemp: Button
    private lateinit var btnSharpen: Button
    private lateinit var btnToggleSceneProDrawer: Button
    private lateinit var boxSceneProDrawer: LinearLayout
    private lateinit var btnShortsAnchor: Button
    private lateinit var btnShortsHeaderLayout: Button
    private lateinit var btnShortsScoreLoupe: Button
    private lateinit var btnShortsMinimapLoupe: Button
    private lateinit var btnShortsCaptureCooler: Button
    private lateinit var btnPreviewShortsSafeZones: Button
    private lateinit var btnPickStartImg: Button
    private lateinit var btnPickBrbImg: Button
    private lateinit var btnPickOverlayPng: Button
    private lateinit var btnOverlayPosition: Button
    private lateinit var btnPickShortsPoster: Button
    private lateinit var btnHudTelemetryToggle: Button
    private lateinit var btnHudTelemetryCorner: Button
    private lateinit var etQrOverlayText: EditText
    private lateinit var btnQrOverlayToggle: Button
    private lateinit var btnQrOverlayCorner: Button
    private lateinit var btnPickPngTuberIdle: Button
    private lateinit var btnPickPngTuberTalk: Button
    private lateinit var btnPngTuberToggle: Button
    private lateinit var btnPngTuberCorner: Button
    private lateinit var btnPngTuberSize: Button
    private lateinit var etBannerText: EditText
    private lateinit var btnBannerToggle: Button
    private lateinit var btnBannerPos: Button
    private lateinit var btnShortsBackdrop: Button
    private lateinit var btnMinimapShield: Button
    private lateinit var btnAutoBlurKeyboard: Button
    private lateinit var btnGlEngine: Button
    private lateinit var btnHdr10: Button
    private lateinit var btnRoiMode: Button
    private lateinit var btnKeyframeAndBFrames: Button
    private lateinit var btnQpAndLatency: Button

    // Card 4: SolLuxe™ 3.2 Pure Voice Studio, SeekBars, Soundstage & 10s Calibrator
    private lateinit var btnMicDevice: Button
    private lateinit var btnMicSource: Button
    private lateinit var btnAudioBitrate: Button
    private lateinit var btnGenderNeutral: Button
    private lateinit var btnGenderMale: Button
    private lateinit var btnGenderFemale: Button
    private lateinit var btnVoicePreset: Button
    private lateinit var btnNoiseSuppressMode: Button
    private lateinit var btnNoiseSuppressLevel: Button
    private lateinit var seekMicGain: SeekBar
    private lateinit var seekGameGain: SeekBar
    private lateinit var btnMicGain: Button
    private lateinit var btnGameGain: Button
    private lateinit var btnDucking: Button
    private lateinit var btnMicDelay: Button
    private lateinit var btnGameWide: Button
    private lateinit var btnGameSubPunch: Button
    private lateinit var btnGameFootsteps: Button
    private lateinit var btnGameBlastTamer: Button
    private lateinit var btnToggleVoiceStageDrawer: Button
    private lateinit var boxVoiceStageDrawer: LinearLayout
    private lateinit var btnStageHpf: Button
    private lateinit var btnStageTransient: Button
    private lateinit var btnStageGate: Button
    private lateinit var btnStageEq: Button
    private lateinit var btnStageDeEss: Button
    private lateinit var btnStageVelvet: Button
    private lateinit var btnStageComp: Button
    private lateinit var btnStageWhisper: Button
    private lateinit var btnStageSlowAgc: Button
    private lateinit var btnStageSpeakerAec: Button
    private lateinit var btnExtraSafeguards: Button
    private lateinit var tvMicTestStatus: TextView
    private lateinit var btnRecordMicTest: Button
    private lateinit var btnPlayMicTest: Button
    private lateinit var btnApplyAdvisor: Button

    // Card 5: Launch, Reports, Saved Clips, SolBench™, SolShield™ Console & Support
    private lateinit var btnGoLive: Button
    private lateinit var btnReportsQuick: Button
    private lateinit var btnSavedClipsQuick: Button
    private lateinit var btnBenchmarkApp: Button

    private val dashboardStopResetRunnable = Runnable {
        lastDashboardStopTapMs = 0L
        if (!isFinishing && !isDestroyed && SolStreamService.isBroadcastLive && ::btnGoLive.isInitialized) {
            btnGoLive.text = "⏹ STOP LIVE STREAM"
        }
    }

    private val idleTelemetryRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                val health = CodecCapabilityProbe.readLiveHardwareHealth(this@MainActivity)
                lastIdleHealth = health
                if (!SolStreamService.isBroadcastLive && !SolStreamService.isBenchmarkRunning) {
                    tvLiveBanner.text = "STATUS: ${health.toIdleStatusBanner()}"
                }
                refreshProtectBanner(health)
                tvPreflightAudioWifiLine.text = SolDualAudioEngine.inspectPreFlightAudioAndWifiCoexistence(this@MainActivity)
                uiHandler.postDelayed(this, 4000L)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (!allGranted && askedRuntimePermOnce) {
            val micDeniedPermanently = !ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.RECORD_AUDIO
            ) && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED

            if (micDeniedPermanently) {
                Toast.makeText(
                    this,
                    "Android blocked the permission popup — turn ON Microphone & Notifications in App Permissions here!",
                    Toast.LENGTH_LONG
                ).show()
                DashboardSettingsHelper.openAppInfoSettings(this)
            }
        }
        askedRuntimePermOnce = true
        refreshAllUi()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val svcIntent = Intent(this, SolStreamService::class.java).apply {
                action = SolStreamService.ACTION_START_STREAM
                putExtra(SolStreamService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(SolStreamService.EXTRA_RESULT_DATA, res.data)
            }
            try {
                ContextCompat.startForegroundService(this, svcIntent)
            } catch (e: Exception) {
                CodecCapabilityProbe.isBroadcastStartingOrLive = false
                Toast.makeText(
                    this,
                    "Could not start broadcast service (${e.javaClass.simpleName}). Tap GO LIVE again.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            Toast.makeText(this, "Screen capture cancelled.", Toast.LENGTH_SHORT).show()
        }
    }

    private val benchmarkProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            startBenchmarkService(res.resultCode, res.data)
        } else {
            Toast.makeText(
                this,
                "Screen capture cancelled — starting passive thermal & Watts benchmark instead.",
                Toast.LENGTH_SHORT
            ).show()
            startBenchmarkService(Activity.RESULT_CANCELED, null)
        }
    }

    // Modern zero-permission privacy-sandboxed Photo Picker (replaces legacy GetContent)
    private val imageAssetPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val targetSlot = pendingAssetPickSlot
        val friendlyName = DashboardSettingsHelper.friendlyAssetSlotName(targetSlot)
        Toast.makeText(this, "Saving $friendlyName...", Toast.LENGTH_SHORT).show()
        Thread({
            val res = SolSceneAssetStore.importAssetFromUri(applicationContext, uri, targetSlot)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    res.onSuccess { info ->
                        when (targetSlot) {
                            SolSceneAssetStore.AssetSlot.OVERLAY_PNG -> {
                                if (!settings.overlayImageEnabled) updateSetting(settings.copy(overlayImageEnabled = true))
                                else refreshAllUi()
                            }
                            SolSceneAssetStore.AssetSlot.SHORTS_POSTER ->
                                updateSetting(settings.copy(shortsBackdropMode = "POSTER"))
                            SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE,
                            SolSceneAssetStore.AssetSlot.PNGTUBER_TALK -> {
                                if (!settings.pngTuberEnabled) updateSetting(settings.copy(pngTuberEnabled = true))
                                else refreshAllUi()
                            }
                            else -> refreshAllUi()
                        }
                        Toast.makeText(this, "$friendlyName: $info!", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(this, "Image load failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "SolAssetImport").start()
    }

    private fun launchSafeImagePicker(slot: SolSceneAssetStore.AssetSlot) {
        pendingAssetPickSlot = slot
        try {
            val req = PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly)
                .build()
            imageAssetPickerLauncher.launch(req)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not open Photo Picker (${e.javaClass.simpleName}).", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isVaultUiLocked(): Boolean =
        settings.vaultBiometricLockEnabled && !vaultUnlockedForSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticsLogger.installPrivacySafeCrashHandler(this)
        appVersionName = DashboardSettingsHelper.readAppVersionName(this)

        scanSummary = CodecCapabilityProbe.peekCachedOrPlaceholder(this)
        settings = KeystoreVault.enforcePlatformLimits(KeystoreVault.loadSettings(this)).first
        micOptions = CodecCapabilityProbe.listAvailableMicInputs(this)
        vaultUnlockedForSession = !settings.vaultBiometricLockEnabled
        vaultFieldsPopulated = false

        setContentView(buildDashboardUi())
        DashboardUiKit.applyVaultTapjackingProtection(
            window,
            etStreamKey, etShortsKey, etTwitchKey, etKickKey,
            btnPasteKey, btnShowHideKey, btnClearKey, btnSaveVault, btnVaultBiometricLock, btnGoLive
        )
        syncVaultKeyFieldsToLockState()
        refreshAllUi()

        CodecCapabilityProbe.scanDeviceAsync(this, forceRefresh = false) { verifiedScan ->
            if (!isFinishing && !isDestroyed) {
                scanSummary = verifiedScan
                if (!KeystoreVault.hasCompletedInitialAutoScan(this)) {
                    if (!userModifiedSettingsBeforeScan && !SolStreamService.isBroadcastLive) {
                        settings = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
                            settings,
                            verifiedScan.recommendedTier,
                            verifiedScan
                        )
                        KeystoreVault.saveSettings(this, settings)
                    }
                    KeystoreVault.markInitialAutoScanDone(this)
                }
                tvHeaderSubtitle.text = "${scanSummary.friendlyHardwareLine()}\n${scanSummary.toBadgeText()}"
                refreshAllUi()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        SolStreamService.onStateChangedListener = serviceStateListener
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveContainerPadding()
    }

    override fun onResume() {
        super.onResume()
        settings = KeystoreVault.enforcePlatformLimits(KeystoreVault.loadSettings(this)).first
        micOptions = CodecCapabilityProbe.listAvailableMicInputs(this)
        syncVaultKeyFieldsToLockState()
        refreshAllUi()
        uiHandler.removeCallbacks(idleTelemetryRefreshRunnable)
        uiHandler.post(idleTelemetryRefreshRunnable)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(idleTelemetryRefreshRunnable)
        try {
            saveVaultInputs(showToast = false, refreshUi = false)
        } catch (_: Exception) {
        }
        // Zero plaintext key leakage into Recents snapshots or unlocked background sessions
        if (showStreamKeyPlain) {
            applyKeyMaskState(plainVisible = false)
        }
        if (settings.vaultBiometricLockEnabled && vaultUnlockedForSession) {
            vaultUnlockedForSession = false
            syncVaultKeyFieldsToLockState()
        }
        DashboardUiKit.applyPlaintextKeyFlagSecure(window, plaintextKeysVisible = false)
        super.onPause()
    }

    override fun onStop() {
        uiHandler.removeCallbacks(idleTelemetryRefreshRunnable)
        uiHandler.removeCallbacks(dashboardStopResetRunnable)
        lastDashboardStopTapMs = 0L
        if (SolStreamService.onStateChangedListener === serviceStateListener) {
            SolStreamService.onStateChangedListener = null
        }
        SolDualAudioEngine.stopOfflineMicTestIfActive()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (shouldTrimHiddenDashboardUi(level)) {
            uiHandler.removeCallbacks(idleTelemetryRefreshRunnable)
            uiHandler.removeCallbacks(dashboardStopResetRunnable)
            lastDashboardStopTapMs = 0L
            if (SolStreamService.onStateChangedListener === serviceStateListener) {
                SolStreamService.onStateChangedListener = null
            }
            micOptions = emptyList()
            lastIdleHealth = null
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(idleTelemetryRefreshRunnable)
        uiHandler.removeCallbacks(dashboardStopResetRunnable)
        goLiveWaitBusy.set(false)
        if (SolStreamService.onStateChangedListener === serviceStateListener) {
            SolStreamService.onStateChangedListener = null
        }
        super.onDestroy()
    }

    private fun applyResponsiveContainerPadding() {
        if (!::fixedHeaderBox.isInitialized || !::mainContentContainer.isInitialized) return
        val screenW = resources.displayMetrics.widthPixels
        val maxContentW = dp(660)
        val extraSidePad = if (screenW > maxContentW) ((screenW - maxContentW) / 2) else 0
        val leftPad = max(dp(16), lastInsetLeft + dp(12)) + extraSidePad
        val rightPad = max(dp(16), lastInsetRight + dp(12)) + extraSidePad

        fixedHeaderBox.setPadding(leftPad, max(dp(12), lastInsetTop + dp(8)), rightPad, dp(10))
        mainContentContainer.setPadding(leftPad, dp(10), rightPad, max(dp(28), lastInsetBottom + dp(20)))
    }

    private fun buildDashboardUi(): View {
        val outerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
        }

        fixedHeaderBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#050A14"), Color.parseColor("#0A1324"))
            )
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }

        val rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(28))
        }
        mainContentContainer = container

        ViewCompat.setOnApplyWindowInsetsListener(outerRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            lastInsetLeft = bars.left
            lastInsetTop = bars.top
            lastInsetRight = bars.right
            lastInsetBottom = bars.bottom
            applyResponsiveContainerPadding()
            insets
        }

        // === FIXED OBSIDIAN-GLASS STUDIO HEADER ===
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logoIconView = ImageView(this).apply {
            setImageResource(R.drawable.ic_solstream_logo)
            contentDescription = "SolStream Studio Logo"
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "SolStream Studio"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.0f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "SolApex™ HyperStream • v$appVersionName"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val btnGuideTop = TextView(this).apply {
            text = "📖 Guide"
            setTextColor(Color.parseColor("#E0F2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = DashboardUiKit.roundedDrawable(this@MainActivity, "#0E2A47", "#00E5FF")
            setOnClickListener { openGlossaryGuide() }
        }
        titleRow.addView(logoIconView)
        titleRow.addView(titleCol)
        titleRow.addView(btnGuideTop)

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        tvChipAudio = DashboardUiKit.makeStatusChip(this, "SolLuxe 3.2", "#0C2138", "#00E5FF", "#E0F2FE")
        tvChipVideo = DashboardUiKit.makeStatusChip(this, "1440p60 • HEVC", "#0C2138", "#38BDF8", "#E0F2FE")
        tvChipProtection = DashboardUiKit.makeStatusChip(this, "Protected ✓", "#0A2B22", "#10B981", "#A7F3D0").apply {
            setOnClickListener { DashboardSettingsHelper.openBatteryUnrestricted(this@MainActivity) }
        }
        chipRow.addView(tvChipAudio, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        chipRow.addView(tvChipVideo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        chipRow.addView(tvChipProtection)

        tvHeaderSubtitle = TextView(this).apply {
            text = "${scanSummary.friendlyHardwareLine()}\n${scanSummary.toBadgeText()}"
            setTextColor(Color.parseColor("#8FA3BD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f)
            setPadding(0, dp(5), 0, dp(4))
        }
        fixedHeaderBox.addView(titleRow)
        fixedHeaderBox.addView(chipRow)
        fixedHeaderBox.addView(tvHeaderSubtitle)
        fixedHeaderBox.addView(
            DashboardUiKit.buttonRow(
                this,
                DashboardUiKit.actionButton(this, "📖 Guide & Privacy", "#0D3652") { openGlossaryGuide() },
                DashboardUiKit.actionButton(this, "Copy Preset", "#111C2F") { copyPresetToClipboard() },
                DashboardUiKit.actionButton(this, "Import Preset", "#111C2F") { importPresetFromClipboard() }
            )
        )

        val headerDivider = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#00E5FF"), Color.parseColor("#2979FF"), Color.parseColor("#1D4ED8"))
            )
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
        }

        // === LIVE PROTECT LONG STREAMS & STORAGE GUARD BANNER ===
        boxProtectBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
            background = DashboardUiKit.cardDrawable(this@MainActivity, "#1F170A", "#F59E0B")
        }
        val protectTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvProtectTitle = TextView(this).apply {
            text = "🛡️ Long-Stream Protection: Setup Needed"
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnProtectAction = Button(this).apply {
            text = "Protect"
            isAllCaps = false
            setTextColor(Color.parseColor("#050A14"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(32)
            minimumHeight = dp(32)
            background = DashboardUiKit.roundedDrawable(this@MainActivity, "#F59E0B", "#FDE68A")
            setPadding(dp(12), dp(4), dp(12), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isIgnoringBatteryOptimizations(packageName)) openAllBrandSetupGuide()
                else DashboardSettingsHelper.openBatteryUnrestricted(this@MainActivity)
            }
        }
        protectTopRow.addView(tvProtectTitle)
        protectTopRow.addView(btnProtectAction)
        tvProtectTip = TextView(this).apply {
            text = DashboardDialogs.buildBrandAntiKillOneLiner()
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            setPadding(0, dp(5), 0, 0)
        }
        boxProtectBanner.addView(protectTopRow)
        boxProtectBanner.addView(tvProtectTip)
        boxProtectBanner.setOnClickListener { openAllBrandSetupGuide() }
        container.addView(boxProtectBanner)

        // === LIVE IDLE / ACTIVE TELEMETRY BANNER ===
        tvLiveBanner = TextView(this).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            background = DashboardUiKit.cardDrawable(this@MainActivity, "#0B1829", "#00E5FF")
        }
        btnReapproveCapture = DashboardUiKit.actionButton(this, "RE-APPROVE SCREEN CAPTURE TO RESUME VIDEO", "#E65100") {
            if (SolStreamService.isBroadcastLive) SolStreamService.instance?.stopLiveBroadcast("Re-approving screen capture")
            requestScreenCaptureAndGoLive()
        }.apply { visibility = View.GONE }
        container.addView(tvLiveBanner)
        container.addView(btnReapproveCapture)

        // === 3-TILE HERO SUMMARY BAR ===
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        val (tileResBox, tileResVal) = DashboardUiKit.makeHeroTile(this, "RESOLUTION", "1440p (2K)") {
            applyChangeResult(DashboardSettingsHelper.computeNextResolution(settings))
        }
        val (tileFpsBox, tileFpsVal) = DashboardUiKit.makeHeroTile(this, "FRAME RATE", "60 FPS") {
            updateSetting(settings.copy(fps = if (settings.fps == 60) 30 else 60), requiresRestartIfLive = true)
        }
        val (tileBitBox, tileBitVal) = DashboardUiKit.makeHeroTile(this, "BITRATE", "20 Mbps") {
            applyChangeResult(DashboardSettingsHelper.computeBitrateStep(settings, +1))
        }
        tvHeroResValue = tileResVal
        tvHeroFpsValue = tileFpsVal
        tvHeroBitrateValue = tileBitVal
        heroRow.addView(tileResBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        heroRow.addView(tileFpsBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        heroRow.addView(tileBitBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(heroRow)

        // === CARD 0: 5-TIER SEGMENTED BAR ===
        val cardTier = DashboardUiKit.sectionCard(this, "0. Smart Device Tier Presets", "SOLAPEX™ TIER", "#00E5FF")
        val tierRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        DeviceTier.entries.forEachIndexed { idx, tier ->
            val b = DashboardUiKit.makeSegmentedPillButton(
                context = this,
                label = tier.title,
                textSp = 11f,
                minHeightDp = 40,
                marginStartDp = if (idx > 0) 5 else 0,
                onClick = {
                    activeStudioProfileSlot = -1
                    val updated = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(settings, tier, scanSummary)
                    updateSetting(updated, requiresRestartIfLive = true)
                    Toast.makeText(this, "${tier.title} Tier applied! (Platform, SolClarity™ & Voice HPF synced.)", Toast.LENGTH_SHORT).show()
                }
            )
            tierButtons[tier] = b
            tierRow.addView(b)
        }
        tvTierDescription = DashboardUiKit.bodyText(this, "")
        cardTier.addView(tierRow)
        cardTier.addView(tvTierDescription)
        container.addView(cardTier)

        // === CARD 1: PRE-FLIGHT READINESS ===
        val cardPreflight = DashboardUiKit.sectionCard(this, "1. Pre-Flight Readiness & Setup", "PRE-FLIGHT", "#38BDF8")
        tvPreflightStatus = DashboardUiKit.bodyText(this, "")
        tvPreflightAudioWifiLine = TextView(this).apply {
            text = SolDualAudioEngine.inspectPreFlightAudioAndWifiCoexistence(this@MainActivity)
            setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(3), 0, dp(6))
        }
        cardPreflight.addView(tvPreflightStatus)
        cardPreflight.addView(tvPreflightAudioWifiLine)

        btnPreflightCollapsedToggle = DashboardUiKit.actionButton(this, "✅ All 4 Pre-Flight Checks READY (Tap to Expand)", "#0D3652") {
            preflightManuallyExpanded = !preflightManuallyExpanded
            refreshAllUi()
        }
        cardPreflight.addView(btnPreflightCollapsedToggle)

        boxPreflightButtonsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tvRestrictedHint = TextView(this).apply {
            text = "Setup Tip: Tap '3. Accessibility Dock' → Accept disclosure → switch SolStream Studio ON for the in-game floating broadcast pill."
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(3), 0, dp(6))
        }
        boxPreflightButtonsContainer.addView(tvRestrictedHint)
        btnGrantMicNotif = DashboardUiKit.actionButton(this, "1. Grant Mic & Notif", "#101929") { requestRuntimePermissions() }
        btnUnrestrictedBatt = DashboardUiKit.actionButton(this, "2. Battery Unrestricted", "#101929") { DashboardSettingsHelper.openBatteryUnrestricted(this) }
        btnTapAccessibilityFirst = DashboardUiKit.actionButton(this, "3. Accessibility Dock", "#101929") {
            showPlayStoreCompliantAccessibilityDisclosure(allowSkipToStream = false)
        }
        btnUnlockRestricted = DashboardUiKit.actionButton(this, "4. App Info (Battery/Perms)", "#101929") { openAppInfoForSetup() }
        boxPreflightButtonsContainer.addView(DashboardUiKit.buttonRow(this, btnGrantMicNotif, btnUnrestrictedBatt))
        boxPreflightButtonsContainer.addView(DashboardUiKit.buttonRow(this, btnTapAccessibilityFirst, btnUnlockRestricted))
        boxPreflightButtonsContainer.addView(
            DashboardUiKit.actionButton(this, "🛡️ All-Brand Anti-Kill, Excluded Apps & Cool-Stream Guide", "#152844") {
                openAllBrandSetupGuide()
            }
        )
        cardPreflight.addView(boxPreflightButtonsContainer)
        container.addView(cardPreflight)

        // === CARD 2: STUDIO PROFILES, KEY VAULT, BIOMETRIC LOCK, SOLSHIELD™ & SIMULCAST ===
        val cardStream = DashboardUiKit.sectionCard(this, "2. Studio Profiles, Key Vault & Simulcast", "SOLRELAY OMEGA™", "#00E5FF")
        cardStream.addView(DashboardUiKit.labelText(this, "One-Tap Studio Profiles (Tap to Load • Long-Press to Save/Rename):"))
        studioProfileButtons.clear()
        val profileRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4); bottomMargin = dp(6)
            }
        }
        for (slotIdx in 0 until KeystoreVault.STUDIO_PROFILE_COUNT) {
            val b = DashboardUiKit.makeSegmentedPillButton(
                context = this,
                label = "Profile ${slotIdx + 1}",
                textSp = 10.4f,
                minHeightDp = 38,
                marginStartDp = if (slotIdx > 0) 4 else 0,
                onClick = { loadStudioProfileSlot(slotIdx) },
                onLongClick = { showSaveStudioProfileDialog(slotIdx); true }
            )
            studioProfileButtons.add(b)
            profileRow.addView(b)
        }
        cardStream.addView(profileRow)

        cardStream.addView(DashboardUiKit.labelText(this, "Broadcast Platform (Enforces Official Codec, Res, CBR, Bitrate & AAC Limits):"))
        val platRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4); bottomMargin = dp(6)
            }
        }
        listOf("YOUTUBE" to "YouTube", "TWITCH" to "Twitch", "KICK" to "Kick", "CUSTOM" to "Custom").forEachIndexed { idx, (pKey, pTitle) ->
            val b = DashboardUiKit.makeSegmentedPillButton(
                context = this,
                label = pTitle,
                textSp = 11.2f,
                minHeightDp = 40,
                marginStartDp = if (idx > 0) 5 else 0,
                onClick = { selectPlatformPreset(pKey) }
            )
            platformPillButtons[pKey] = b
            platRow.addView(b)
        }
        cardStream.addView(platRow)

        cardStream.addView(DashboardUiKit.labelText(this, "Primary RTMPS Ingest Server URL (works with or without :443):"))
        etRtmpsUrl = DashboardUiKit.styledEditText(this, KeystoreVault.getRtmpsUrl(this), isPassword = false)
        cardStream.addView(etRtmpsUrl)

        val keyHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        tvVaultSecurityLabel = TextView(this).apply {
            text = "Primary Stream Key (${KeystoreVault.getKeySecurityDescription()}):"
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvKeyStatusBadge = TextView(this).apply {
            text = KeystoreVault.getMaskedKeyStatusBadge(KeystoreVault.getStreamKey(this@MainActivity))
            setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = DashboardUiKit.roundedDrawable(this@MainActivity, "#0D3652", "#00E5FF")
        }
        keyHeaderRow.addView(tvVaultSecurityLabel)
        keyHeaderRow.addView(tvKeyStatusBadge)
        cardStream.addView(keyHeaderRow)

        etStreamKey = DashboardUiKit.styledEditText(this, "", isPassword = true).apply {
            hint = "Paste your YouTube / Twitch / Kick Stream Key"
        }
        cardStream.addView(etStreamKey)

        btnPasteKey = DashboardUiKit.actionButton(this, "Paste Key", "#152338") { runWithVaultUnlocked { pasteStreamKeyFromClipboard() } }
        btnShowHideKey = DashboardUiKit.actionButton(this, "Show Key", "#152338") { runWithVaultUnlocked { toggleKeyVisibility() } }
        btnClearKey = DashboardUiKit.actionButton(this, "Clear Key", "#1E293B") { runWithVaultUnlocked { clearStreamKeyInput() } }
        btnSaveVault = DashboardUiKit.actionButton(this, "Save Vault", "#0D3652") { runWithVaultUnlocked { saveVaultInputs(showToast = true) } }
        cardStream.addView(DashboardUiKit.buttonRow(this, btnPasteKey, btnShowHideKey, btnClearKey, btnSaveVault))

        btnVaultBiometricLock = DashboardUiKit.actionButton(this, "", "#101929") { toggleVaultBiometricLock() }
        btnSolShieldToggle = DashboardUiKit.actionButton(this, "", "#0D3652") {
            updateSetting(settings.copy(solShieldEnabled = !settings.solShieldEnabled))
        }
        cardStream.addView(DashboardUiKit.buttonRow(this, btnVaultBiometricLock, btnSolShieldToggle))

        cardStream.addView(
            DashboardUiKit.buttonRow(
                this,
                DashboardUiKit.actionButton(this, "Get Key on Phone (YT Studio)", "#153969") { DashboardSettingsHelper.openYouTubeStudioInBrowser(this) },
                DashboardUiKit.actionButton(this, "Open YouTube App", "#152338") { DashboardSettingsHelper.openYouTubeAppQuick(this) }
            )
        )

        // Collapsible Accordion Drawer: 9:16 Shorts Key + Simulcast + Dual-Format
        boxSimulcastDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = DashboardUiKit.cardDrawable(this@MainActivity, "#070D19", "#1E3A5F")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        btnToggleSimulcastDrawer = DashboardUiKit.actionButton(this, "▸ Simulcast, 9:16 Shorts Key & Dual-Format", "#111D30") {
            val show = boxSimulcastDrawer.visibility != View.VISIBLE
            boxSimulcastDrawer.visibility = if (show) View.VISIBLE else View.GONE
            refreshAccordionHeaders()
        }
        boxSimulcastDrawer.addView(DashboardUiKit.labelText(this, "Slot #2 — 9:16 Vertical Shorts Key (keep 'Manual settings' OFF in YT Studio):"))
        etShortsKey = DashboardUiKit.styledEditText(this, "", isPassword = true).apply { hint = "Paste 9:16 Vertical / Shorts Stream Key" }
        btnUseShortsSlot = DashboardUiKit.actionButton(this, "", "#101929") {
            val nextUseSlot = !settings.useShortsKeySlot
            saveVaultInputs(showToast = false, autoEnableShortsIfNewlyAdded = false)
            updateSetting(settings.copy(useShortsKeySlot = nextUseSlot), requiresRestartIfLive = true)
        }
        boxSimulcastDrawer.addView(etShortsKey)
        boxSimulcastDrawer.addView(btnUseShortsSlot)

        boxSimulcastDrawer.addView(DashboardUiKit.labelText(this, "Multi-Platform Simulcast (Twitch, Kick, Rooter, Loco, TikTok Live or Custom RTMP):"))
        btnSimulcastMode = DashboardUiKit.actionButton(this, "", "#13284A") { toggleSimulcastSplitMode() }
        btnSimulcastTwitch = DashboardUiKit.actionButton(this, "", "#101929") { saveVaultInputs(showToast = false); toggleSimulcastTarget(true) }
        etTwitchUrl = DashboardUiKit.styledEditText(this, KeystoreVault.getTwitchUrl(this), isPassword = false).apply { hint = "Simulcast #1 Server URL" }
        etTwitchKey = DashboardUiKit.styledEditText(this, "", isPassword = true).apply { hint = "Simulcast #1 Stream Key (live_...)" }
        btnSimulcastKick = DashboardUiKit.actionButton(this, "", "#101929") { saveVaultInputs(showToast = false); toggleSimulcastTarget(false) }
        etKickUrl = DashboardUiKit.styledEditText(this, KeystoreVault.getKickUrl(this), isPassword = false).apply { hint = "Simulcast #2 Server URL" }
        etKickKey = DashboardUiKit.styledEditText(this, "", isPassword = true).apply { hint = "Simulcast #2 Stream Key (sk_...)" }
        btnDualCompanion = DashboardUiKit.actionButton(this, "", "#101929") { saveVaultInputs(showToast = false); toggleDualFormatCompanion() }
        btnCompanionBitrate = DashboardUiKit.actionButton(this, "", "#13284A") {
            updateSetting(DashboardSettingsHelper.computeNextCompanionBitrate(settings))
        }
        boxSimulcastDrawer.addView(btnSimulcastMode)
        boxSimulcastDrawer.addView(btnSimulcastTwitch)
        boxSimulcastDrawer.addView(etTwitchUrl)
        boxSimulcastDrawer.addView(etTwitchKey)
        boxSimulcastDrawer.addView(btnSimulcastKick)
        boxSimulcastDrawer.addView(etKickUrl)
        boxSimulcastDrawer.addView(etKickKey)
        boxSimulcastDrawer.addView(btnDualCompanion)
        boxSimulcastDrawer.addView(btnCompanionBitrate)
        boxSimulcastDrawer.addView(
            DashboardUiKit.actionButton(this, "Save Shorts & Simulcast URLs/Keys in Keystore", "#0D3652") {
                runWithVaultUnlocked { saveVaultInputs(showToast = true) }
            }
        )
        cardStream.addView(btnToggleSimulcastDrawer)
        cardStream.addView(boxSimulcastDrawer)

        tvNetTestResult = DashboardUiKit.bodyText(
            this,
            "Tip: Keep 'Turn on manual settings' OFF in YouTube Studio so one Default Stream Key works for both 16:9 & 9:16 Shorts. Adaptive RTMP uses 64 KB chunks on Wi-Fi and 4 KB on Mobile Data."
        )
        btnNetTest = DashboardUiKit.actionButton(this, "Test Internet: Download, Upload, RTT & Bitrate Advisor", "#153969") {
            saveVaultInputs(showToast = false)
            DashboardDialogs.runRtmpsNetworkCheck(
                activity = this,
                rawIngestUrl = etRtmpsUrl.text?.toString() ?: KeystoreVault.DEFAULT_YOUTUBE_RTMPS,
                settings = settings
            ) { running, statusText ->
                btnNetTest.isEnabled = !running && !SolStreamService.isBroadcastLive
                tvNetTestResult.text = statusText
            }
        }
        cardStream.addView(
            DashboardUiKit.buttonRow(
                this,
                btnNetTest,
                DashboardUiKit.actionButton(this, "Reset Default URL", "#152338") {
                    etRtmpsUrl.setText(KeystoreVault.DEFAULT_YOUTUBE_RTMPS)
                    saveVaultInputs(showToast = true)
                }
            )
        )
        cardStream.addView(tvNetTestResult)
        container.addView(cardStream)

        // === CARD 3: SOLCLARITY™ 3.0 VIDEO ENGINE ===
        val cardVideo = DashboardUiKit.sectionCard(this, "3. Video Engine (360p–4K60 • 0.5–100M)", "SOLCLARITY™ 3.0", "#2979FF")
        cardVideo.addView(
            DashboardUiKit.bodyText(this, "Plays at 120–185 Hz while SolPhaseLock™ 2.0 & hardware silicon encode steady 60/30 FPS CFR.")
        )
        cardVideo.addView(DashboardUiKit.labelText(this, "Direct-Tap Stream Resolution:"))
        val resRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }
        }
        listOf(640 to "360p", 854 to "480p", 1280 to "720p", 1920 to "1080p", 2560 to "1440p", 3840 to "4K").forEachIndexed { idx, (longW, label) ->
            val shortH = when (longW) { 640 -> 360; 854 -> 480; 1280 -> 720; 1920 -> 1080; 2560 -> 1440; else -> 2160 }
            val b = DashboardUiKit.makeSegmentedPillButton(this, label, 10.5f, 38, if (idx > 0) 4 else 0, {
                applyChangeResult(DashboardSettingsHelper.computeResolutionDirect(settings, longW, shortH))
            })
            resPillButtons[longW] = b
            resRow.addView(b)
        }
        cardVideo.addView(resRow)

        cardVideo.addView(DashboardUiKit.labelText(this, "Direct-Tap Hardware Codec & Frame Rate:"))
        val codecFpsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }
        }
        listOf("HEVC" to "HEVC", "H264" to "H.264", "AV1" to "AV1").forEachIndexed { idx, (cKey, cTitle) ->
            val b = DashboardUiKit.makeSegmentedPillButton(this, cTitle, 10.5f, 38, if (idx > 0) 4 else 0, {
                applyChangeResult(DashboardSettingsHelper.computeCodecDirect(settings, scanSummary, cKey))
            })
            codecPillButtons[cKey] = b
            codecFpsRow.addView(b)
        }
        listOf(30 to "30 FPS", 60 to "60 FPS").forEach { (fpsVal, fpsTitle) ->
            val b = DashboardUiKit.makeSegmentedPillButton(this, fpsTitle, 10.5f, 38, 5, {
                updateSetting(settings.copy(fps = fpsVal), requiresRestartIfLive = true)
            })
            fpsPillButtons[fpsVal] = b
            codecFpsRow.addView(b)
        }
        cardVideo.addView(codecFpsRow)

        cardVideo.addView(DashboardUiKit.labelText(this, "Direct-Tap Screen Framing (STRETCH = Full 16:9 Zero-Bars + 100% HUD):"))
        val framingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3); bottomMargin = dp(4)
            }
        }
        listOf("FIT" to "FIT", "STRETCH" to "STRETCH (16:9)", "SMART" to "SMART", "FILL" to "FILL").forEachIndexed { idx, (fKey, fTitle) ->
            val b = DashboardUiKit.makeSegmentedPillButton(this, fTitle, 10.5f, 38, if (idx > 0) 4 else 0, {
                updateSetting(settings.copy(framingMode = fKey))
            })
            framingPillButtons[fKey] = b
            framingRow.addView(b)
        }
        cardVideo.addView(framingRow)

        tvVideoStatusLine = TextView(this).apply {
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = DashboardUiKit.roundedDrawable(this@MainActivity, "#081629", "#1E3A5F")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2); bottomMargin = dp(2)
            }
        }
        cardVideo.addView(tvVideoStatusLine)

        btnOrientationFlip = DashboardUiKit.actionButton(this, "", "#13284A") {
            applyChangeResult(DashboardSettingsHelper.computeOrientationAndFlip(settings, SolStreamService.isBroadcastLive))
        }
        btnBitrateDown = DashboardUiKit.actionButton(this, "− Mbps", "#153969") { applyChangeResult(DashboardSettingsHelper.computeBitrateStep(settings, -1)) }
        btnBitrateCycle = DashboardUiKit.actionButton(this, "", "#0D3652") { applyChangeResult(DashboardSettingsHelper.computeBitrateStep(settings, +1)) }
        btnBitrateUp = DashboardUiKit.actionButton(this, "+ Mbps", "#153969") { applyChangeResult(DashboardSettingsHelper.computeBitrateStep(settings, +1)) }
        btnRateControl = DashboardUiKit.actionButton(this, "", "#13284A") { applyChangeResult(DashboardSettingsHelper.computeRateControlToggle(settings)) }
        btnAbr = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(adaptiveBitrate = !settings.adaptiveBitrate)) }
        btnUpscaler = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextUpscaler(settings)) }
        btnSmartZoom = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextSmartZoom(settings)) }
        cardVideo.addView(btnOrientationFlip)
        cardVideo.addView(DashboardUiKit.buttonRow(this, btnBitrateDown, btnBitrateCycle, btnBitrateUp))
        cardVideo.addView(DashboardUiKit.buttonRow(this, btnRateControl, btnAbr))
        cardVideo.addView(DashboardUiKit.buttonRow(this, btnUpscaler, btnSmartZoom))

        cardVideo.addView(DashboardUiKit.labelText(this, "Stackable SolClarity™ 3.0 Filters (16 KB 10-Bit 3D LUT • 0 pow() GPU Cost):"))
        btnFilmic = DashboardUiKit.actionButton(this, "", "#101929") { applyChangeResult(DashboardSettingsHelper.computeNextCinemaGrade(settings)) }
        btnAmoledVivid = DashboardUiKit.actionButton(this, "", "#101929") {
            val updated = settings.copy(amoledVivid = !settings.amoledVivid)
            updateSetting(updated)
            if (updated.amoledVivid) showFilterClashTipIfAny(updated)
        }
        btnShadowBoost = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(shadowBoost = !settings.shadowBoost)) }
        btnColorTemp = DashboardUiKit.actionButton(this, "", "#13284A") { applyChangeResult(DashboardSettingsHelper.computeNextColorTemp(settings)) }
        btnSharpen = DashboardUiKit.actionButton(this, "", "#101929") {
            updateSetting(settings.copy(gpuSharpen = !settings.gpuSharpen), userToggledSharp = true)
        }
        cardVideo.addView(DashboardUiKit.buttonRow(this, btnFilmic, btnAmoledVivid))
        cardVideo.addView(DashboardUiKit.buttonRow(this, btnShadowBoost, btnColorTemp))
        cardVideo.addView(btnSharpen)

        // Collapsible Drawer: SolShorts™, Pro Overlays, Scenes, Privacy & SolCodec™
        boxSceneProDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = DashboardUiKit.cardDrawable(this@MainActivity, "#070D19", "#1E3A5F")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        btnToggleSceneProDrawer = DashboardUiKit.actionButton(this, "▸ SolShorts™, Scenes, SolHUD™, QR & SolCodec™", "#111D30") {
            val show = boxSceneProDrawer.visibility != View.VISIBLE
            boxSceneProDrawer.visibility = if (show) View.VISIBLE else View.GONE
            refreshAccordionHeaders()
        }

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "SolShorts™ 9:16 Studio Controls (All Opt-In • 0% Extra GPU When OFF):"))
        btnShortsAnchor = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextShortsAnchor(settings)) }
        btnShortsHeaderLayout = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(shortsHeaderLayout = !settings.shortsHeaderLayout)) }
        btnShortsScoreLoupe = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextShortsScoreLoupe(settings)) }
        btnShortsMinimapLoupe = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextShortsMinimapLoupe(settings)) }
        btnShortsCaptureCooler = DashboardUiKit.actionButton(this, "", "#0D3652") {
            updateSetting(settings.copy(shortsCaptureCooler = !settings.shortsCaptureCooler), requiresRestartIfLive = true)
        }
        btnPreviewShortsSafeZones = DashboardUiKit.actionButton(this, "👁️ Preview 9:16 YouTube Shorts Safe Zones", "#153969") {
            saveVaultInputs(showToast = false)
            DashboardDialogs.showShortsSafeZonePreviewDialog(this, settings)
        }
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnShortsAnchor, btnShortsHeaderLayout))
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnShortsScoreLoupe, btnShortsMinimapLoupe))
        boxSceneProDrawer.addView(btnShortsCaptureCooler)
        boxSceneProDrawer.addView(btnPreviewShortsSafeZones)

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "SolHUD™ Live GPU Telemetry Badge:"))
        btnHudTelemetryToggle = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(hudTelemetryEnabled = !settings.hudTelemetryEnabled)) }
        btnHudTelemetryCorner = DashboardUiKit.actionButton(this, "", "#13284A") {
            updateSetting(settings.copy(hudTelemetryCorner = DashboardSettingsHelper.nextCornerInOrder(settings.hudTelemetryCorner)))
        }
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnHudTelemetryToggle, btnHudTelemetryCorner))

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "Corner QR Code Overlay (Offline YouTube / Discord Link — Max 200 Chars):"))
        etQrOverlayText = DashboardUiKit.styledEditText(this, settings.qrOverlayText, isPassword = false).apply {
            hint = "https://youtube.com/@Sol_CODM  or  Discord / Creator Link"
        }
        btnQrOverlayToggle = DashboardUiKit.actionButton(this, "", "#101929") { toggleQrOverlayFromDashboard() }
        btnQrOverlayCorner = DashboardUiKit.actionButton(this, "", "#13284A") {
            val rawText = etQrOverlayText.text?.toString()?.trim()?.take(KeystoreVault.MAX_QR_OVERLAY_CHARS) ?: settings.qrOverlayText
            updateSetting(settings.copy(qrOverlayText = rawText, qrOverlayCorner = DashboardSettingsHelper.nextCornerInOrder(settings.qrOverlayCorner)))
        }
        boxSceneProDrawer.addView(etQrOverlayText)
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnQrOverlayToggle, btnQrOverlayCorner))

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "Zero-Camera 2-PNG PNGTuber Avatar (Built-In Striker Default):"))
        btnPickPngTuberIdle = DashboardUiKit.actionButton(this, "", "#13284A") { launchSafeImagePicker(SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE) }
        btnPickPngTuberTalk = DashboardUiKit.actionButton(this, "", "#13284A") { launchSafeImagePicker(SolSceneAssetStore.AssetSlot.PNGTUBER_TALK) }
        btnPngTuberToggle = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(pngTuberEnabled = !settings.pngTuberEnabled)) }
        btnPngTuberCorner = DashboardUiKit.actionButton(this, "", "#13284A") {
            updateSetting(settings.copy(pngTuberCorner = DashboardSettingsHelper.nextCornerInOrder(settings.pngTuberCorner)))
        }
        btnPngTuberSize = DashboardUiKit.actionButton(this, "", "#13284A") {
            updateSetting(settings.copy(pngTuberSizePercent = DashboardSettingsHelper.nextPngTuberSize(settings.pngTuberSizePercent)))
        }
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnPickPngTuberIdle, btnPickPngTuberTalk))
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnPngTuberToggle, btnPngTuberCorner, btnPngTuberSize))

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "Zero-Permission Saved Graphics (Privacy Photo Picker):"))
        btnPickStartImg = DashboardUiKit.actionButton(this, "", "#13284A") { launchSafeImagePicker(SolSceneAssetStore.AssetSlot.STARTING_SOON) }
        btnPickBrbImg = DashboardUiKit.actionButton(this, "", "#13284A") { launchSafeImagePicker(SolSceneAssetStore.AssetSlot.BRB_SCENE) }
        btnPickOverlayPng = DashboardUiKit.actionButton(this, "", "#101929") { launchSafeImagePicker(SolSceneAssetStore.AssetSlot.OVERLAY_PNG) }
        btnOverlayPosition = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeUnifiedOverlayLogo(settings)) }
        btnPickShortsPoster = DashboardUiKit.actionButton(this, "", "#13284A") { launchSafeImagePicker(SolSceneAssetStore.AssetSlot.SHORTS_POSTER) }
        val btnClearGraphics = DashboardUiKit.actionButton(this, "Clear Saved Graphics", "#1E293B") {
            SolSceneAssetStore.AssetSlot.entries.forEach { SolSceneAssetStore.clearCustomAsset(this, it) }
            updateSetting(settings.copy(overlayImageEnabled = false))
            Toast.makeText(this, "Cleared custom scenes, logo & avatar PNGs.", Toast.LENGTH_SHORT).show()
        }
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnPickStartImg, btnPickBrbImg))
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnPickOverlayPng, btnPickShortsPoster))
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnOverlayPosition, btnClearGraphics))

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "Built-In GPU Live Text Banner:"))
        etBannerText = DashboardUiKit.styledEditText(this, settings.liveBannerText, isPassword = false).apply {
            hint = "e.g. SUB GOAL 75 • @Sol_CODM • 120 FPS LIVE"
        }
        btnBannerToggle = DashboardUiKit.actionButton(this, "", "#101929") {
            val txt = etBannerText.text?.toString()?.trim()?.take(80) ?: ""
            SolSceneAssetStore.bumpRevision()
            updateSetting(settings.copy(liveBannerText = txt, liveBannerEnabled = !settings.liveBannerEnabled))
        }
        btnBannerPos = DashboardUiKit.actionButton(this, "", "#13284A") {
            val txt = etBannerText.text?.toString()?.trim()?.take(80) ?: ""
            SolSceneAssetStore.bumpRevision()
            updateSetting(settings.copy(liveBannerText = txt, liveBannerPosition = if (settings.liveBannerPosition == "TOP") "BOTTOM" else "TOP"))
        }
        boxSceneProDrawer.addView(etBannerText)
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnBannerToggle, btnBannerPos))

        btnShortsBackdrop = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextShortsBackdrop(settings)) }
        btnMinimapShield = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextMinimapShield(settings)) }
        btnAutoBlurKeyboard = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(autoBlurKeyboard = !settings.autoBlurKeyboard)) }
        boxSceneProDrawer.addView(btnShortsBackdrop)
        boxSceneProDrawer.addView(btnMinimapShield)
        boxSceneProDrawer.addView(btnAutoBlurKeyboard)

        boxSceneProDrawer.addView(DashboardUiKit.labelText(this, "SolCodec™ Silicon & OpenGL ES 3.0 SolClarity Controls:"))
        btnGlEngine = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextGlEngine(settings), requiresRestartIfLive = true) }
        btnHdr10 = DashboardUiKit.actionButton(this, "", "#101929") { applyChangeResult(DashboardSettingsHelper.computeHdr10Toggle(settings)) }
        btnRoiMode = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextRoiMode(settings)) }
        btnKeyframeAndBFrames = DashboardUiKit.actionButton(this, "", "#13284A") { applyChangeResult(DashboardSettingsHelper.computeNextKeyframeInterval(settings)) }
        btnQpAndLatency = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextQpAndLatency(settings), requiresRestartIfLive = true) }
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnGlEngine, btnHdr10))
        boxSceneProDrawer.addView(btnRoiMode)
        boxSceneProDrawer.addView(DashboardUiKit.buttonRow(this, btnKeyframeAndBFrames, btnQpAndLatency))

        cardVideo.addView(btnToggleSceneProDrawer)
        cardVideo.addView(boxSceneProDrawer)
        container.addView(cardVideo)

        // === CARD 4: SOLLUXE™ 3.2 PURE VOICE STUDIO & SOUNDSTAGE ===
        val cardAudio = DashboardUiKit.sectionCard(this, "4. SolLuxe™ 3.2 Voice Studio & Game Audio", "SOLLUXE™ 3.2", "#8B5CF6")
        cardAudio.addView(
            DashboardUiKit.bodyText(this, "6-Stage 64-Bit Pure Condenser Chain + Dual-Band Breath Suppressor + Auto 16 kHz Air Restorer + SolPocket™ + SolLUFS™ (-14 LUFS) + SolSync™ PLL.")
        )

        btnMicDevice = DashboardUiKit.actionButton(this, "", "#13284A") { cycleMicInputDevice() }
        btnMicSource = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextMicSource(settings)) }
        btnAudioBitrate = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextAudioBitrate(settings), requiresRestartIfLive = true) }
        cardAudio.addView(btnMicDevice)
        cardAudio.addView(DashboardUiKit.buttonRow(this, btnMicSource, btnAudioBitrate))

        cardAudio.addView(DashboardUiKit.labelText(this, "Voice Profile (Pick 1 — Auto-Matches 55/68/85Hz HPF, Condenser EQ & De-Esser):"))
        btnGenderNeutral = DashboardUiKit.actionButton(this, "Neutral (68Hz)", "#101929") { updateSetting(MicDspProcessor.applyGenderProfileToSettings(settings, "NEUTRAL")) }
        btnGenderMale = DashboardUiKit.actionButton(this, "Male (55Hz)", "#101929") { updateSetting(MicDspProcessor.applyGenderProfileToSettings(settings, "MALE")) }
        btnGenderFemale = DashboardUiKit.actionButton(this, "Female (85Hz)", "#101929") { updateSetting(MicDspProcessor.applyGenderProfileToSettings(settings, "FEMALE")) }
        cardAudio.addView(DashboardUiKit.buttonRow(this, btnGenderNeutral, btnGenderMale, btnGenderFemale))

        btnVoicePreset = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextVoicePreset(settings)) }
        btnNoiseSuppressMode = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextNoiseSuppressMode(settings)) }
        btnNoiseSuppressLevel = DashboardUiKit.actionButton(this, "", "#101929") {
            val nextLvl = (settings.rnnoiseLevel + 1) % 4
            val nextMode = if (nextLvl == 0) "OFF" else if (settings.noiseSuppressMode == "OFF") "RNNOISE" else settings.noiseSuppressMode
            updateSetting(settings.copy(rnnoiseLevel = nextLvl, noiseSuppressMode = nextMode))
        }
        cardAudio.addView(btnVoicePreset)
        cardAudio.addView(DashboardUiKit.buttonRow(this, btnNoiseSuppressMode, btnNoiseSuppressLevel))

        cardAudio.addView(DashboardUiKit.labelText(this, "Post-DSP Mic Boost (50%–250% • Protected by 4× Peak Limiter):"))
        btnMicGain = DashboardUiKit.actionButton(this, "", "#0D3652") { updateSetting(DashboardSettingsHelper.computeNextMicGain(settings)) }
        val micSliderRow = DashboardUiKit.buildVolumeSeekBarRow(this, 50, 250, settings.micGainPercent,
            onStepClick = { delta -> updateSetting(settings.copy(micGainPercent = (settings.micGainPercent + delta).coerceIn(50, 250))) },
            onSeekChanged = { newPct -> if (!suppressSeekBarCallback) updateSetting(settings.copy(micGainPercent = newPct)) }
        )
        seekMicGain = micSliderRow.second
        cardAudio.addView(btnMicGain)
        cardAudio.addView(micSliderRow.first)

        cardAudio.addView(DashboardUiKit.labelText(this, "Internal Stereo Game Mix (0%–250% • Protected by SolLUFS™ & 4× Limiter):"))
        btnGameGain = DashboardUiKit.actionButton(this, "", "#153969") { updateSetting(DashboardSettingsHelper.computeNextGameGain(settings)) }
        val gameSliderRow = DashboardUiKit.buildVolumeSeekBarRow(this, 0, 250, settings.gameGainPercent,
            onStepClick = { delta -> updateSetting(settings.copy(gameGainPercent = (settings.gameGainPercent + delta).coerceIn(0, 250))) },
            onSeekChanged = { newPct -> if (!suppressSeekBarCallback) updateSetting(settings.copy(gameGainPercent = newPct)) }
        )
        seekGameGain = gameSliderRow.second
        cardAudio.addView(btnGameGain)
        cardAudio.addView(gameSliderRow.first)

        btnDucking = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextDucking(settings)) }
        btnMicDelay = DashboardUiKit.actionButton(this, "", "#13284A") { updateSetting(DashboardSettingsHelper.computeNextMicSyncDelay(settings)) }
        cardAudio.addView(DashboardUiKit.buttonRow(this, btnDucking, btnMicDelay))

        cardAudio.addView(DashboardUiKit.labelText(this, "Stackable Stereo Game Soundstage (Center-Safe Teammates & Narrators):"))
        btnGameWide = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(gameCinemaWideEnabled = !settings.gameCinemaWideEnabled)) }
        btnGameSubPunch = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(gameSubPunchEnabled = !settings.gameSubPunchEnabled)) }
        btnGameFootsteps = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(gameFootstepFocusEnabled = !settings.gameFootstepFocusEnabled)) }
        btnGameBlastTamer = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(gameBlastTamerEnabled = !settings.gameBlastTamerEnabled)) }
        cardAudio.addView(DashboardUiKit.buttonRow(this, btnGameWide, btnGameSubPunch))
        cardAudio.addView(DashboardUiKit.buttonRow(this, btnGameFootsteps, btnGameBlastTamer))

        boxVoiceStageDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = DashboardUiKit.cardDrawable(this@MainActivity, "#070D19", "#1E3A5F")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        btnToggleVoiceStageDrawer = DashboardUiKit.actionButton(this, "▸ Individual Voice Stage Switches", "#111D30") {
            val show = boxVoiceStageDrawer.visibility != View.VISIBLE
            boxVoiceStageDrawer.visibility = if (show) View.VISIBLE else View.GONE
            refreshAccordionHeaders()
        }
        btnStageHpf = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextHpf(settings)) }
        btnStageTransient = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(transientTamerEnabled = !settings.transientTamerEnabled)) }
        btnStageGate = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(noiseGateEnabled = !settings.noiseGateEnabled)) }
        btnStageEq = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(voiceEqEnabled = !settings.voiceEqEnabled)) }
        btnStageVelvet = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(velvetWarmthEnabled = !settings.velvetWarmthEnabled)) }
        btnStageComp = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(compressorEnabled = !settings.compressorEnabled)) }
        btnStageWhisper = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(whisperLiftEnabled = !settings.whisperLiftEnabled)) }
        btnStageSlowAgc = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(slowAgcEnabled = !settings.slowAgcEnabled)) }
        btnStageDeEss = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(deEsserEnabled = !settings.deEsserEnabled)) }
        btnStageSpeakerAec = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(settings.copy(speakerAecEnabled = !settings.speakerAecEnabled)) }
        btnExtraSafeguards = DashboardUiKit.actionButton(this, "", "#101929") { updateSetting(DashboardSettingsHelper.computeNextExtraSafeguards(settings)) }
        boxVoiceStageDrawer.addView(DashboardUiKit.buttonRow(this, btnStageHpf, btnStageTransient))
        boxVoiceStageDrawer.addView(DashboardUiKit.buttonRow(this, btnStageGate, btnStageEq))
        boxVoiceStageDrawer.addView(DashboardUiKit.buttonRow(this, btnStageVelvet, btnStageDeEss))
        boxVoiceStageDrawer.addView(DashboardUiKit.buttonRow(this, btnStageComp, btnStageWhisper))
        boxVoiceStageDrawer.addView(DashboardUiKit.buttonRow(this, btnStageSlowAgc, btnStageSpeakerAec))
        boxVoiceStageDrawer.addView(btnExtraSafeguards)
        cardAudio.addView(btnToggleVoiceStageDrawer)
        cardAudio.addView(boxVoiceStageDrawer)

        tvMicTestStatus = DashboardUiKit.bodyText(this, "10s Studio Voice Test (Runs your exact live SolLuxe™ 3.2 Pure chain before going live):")
        btnRecordMicTest = DashboardUiKit.actionButton(this, "Record 10s Test", "#0D3652") { runTenSecMicCalibration() }
        btnPlayMicTest = DashboardUiKit.actionButton(this, "Play Test", "#153969") { playMicTestSample() }
        btnApplyAdvisor = DashboardUiKit.actionButton(this, "Apply Advisor Recommendation", "#4C1D95") {
            val adv = SolDualAudioEngine.lastCalibrationAdvice
            if (adv != null) {
                updateSetting(adv.applyTo(settings))
                Toast.makeText(this, "Applied calibrated voice settings!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Run the 10s Voice Test first!", Toast.LENGTH_SHORT).show()
            }
        }
        cardAudio.addView(tvMicTestStatus)
        cardAudio.addView(
            DashboardUiKit.buttonRow(
                this,
                btnRecordMicTest,
                btnPlayMicTest,
                DashboardUiKit.actionButton(this, "Delete", "#152338") {
                    if (!micTestBusy.get()) {
                        SolDualAudioEngine.deleteMicTestFile(this)
                        tvMicTestStatus.text = "Saved 10s voice test sample deleted."
                    }
                }
            )
        )
        cardAudio.addView(btnApplyAdvisor)
        container.addView(cardAudio)

        // === CARD 5: LAUNCH, 20-SESSION REPORTS, SOLBENCH™ & SOLSHIELD™ CONSOLE ===
        val cardLaunch = DashboardUiKit.sectionCard(this, "5. Launch Broadcast, Clips & Reports", "LAUNCH DECK", "#00E5FF")
        btnGoLive = DashboardUiKit.actionButton(this, "GO LIVE — START STREAM", "#00695C") { onGoLiveClicked() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(54)
            minimumHeight = dp(54)
        }
        cardLaunch.addView(btnGoLive)

        btnReportsQuick = DashboardUiKit.actionButton(this, "Session Reports & History", "#153969") {
            DashboardDialogs.showDiagnosticsDialog(this, showingArchived = false) { refreshAllUi() }
        }
        btnSavedClipsQuick = DashboardUiKit.actionButton(this, "★ Saved Clips & AI Highlights", "#4C1D95") {
            DashboardDialogs.showSavedClipsDialog(this) { refreshAllUi() }
        }
        btnBenchmarkApp = DashboardUiKit.actionButton(this, "SolBench™ Other App", "#152338") { toggleCompetitorBenchmark() }
        cardLaunch.addView(DashboardUiKit.buttonRow(this, btnReportsQuick, btnSavedClipsQuick))
        cardLaunch.addView(
            DashboardUiKit.buttonRow(
                this,
                btnBenchmarkApp,
                DashboardUiKit.actionButton(this, "🛡️ SolShield™ Console", "#13284A") { DashboardDialogs.showSolShieldConsoleDialog(this) }
            )
        )
        cardLaunch.addView(
            DashboardUiKit.buttonRow(
                this,
                DashboardUiKit.actionButton(this, "Refresh Mics / HW Scan", "#152338") { refreshHardwareAndMicsAsync() },
                DashboardUiKit.actionButton(this, "Check Play Store Update", "#152338") { DashboardSettingsHelper.openPlayStoreUpdatePage(this) }
            )
        )
        cardLaunch.addView(
            DashboardUiKit.actionButton(this, "❤️ Enjoying SolStream? Subscribe to @Sol_CODM to Support!", "#881337") {
                DashboardSettingsHelper.openDeveloperYouTubeChannel(this)
            }
        )
        container.addView(cardLaunch)

        container.addView(TextView(this).apply {
            text = "ॐ नमः शिवाय\nMade by Sol (@Sol_CODM) • SolApex™ HyperStream v$appVersionName (SolClarity™ 3.0 • SolLuxe™ 3.2 • SolRelay Omega • SolShield™)"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(10))
        })

        rootScroll.addView(container)
        outerRoot.addView(fixedHeaderBox)
        outerRoot.addView(headerDivider)
        outerRoot.addView(rootScroll)
        applyResponsiveContainerPadding()
        return outerRoot
    }

    // === BIOMETRIC VAULT LOCK & ZERO-LEAK KEY FIELD SYNCHRONIZATION ===

    private fun syncVaultKeyFieldsToLockState() {
        if (!::etStreamKey.isInitialized) return
        val locked = isVaultUiLocked()
        val keyFields = listOf(etStreamKey, etShortsKey, etTwitchKey, etKickKey)
        if (locked) {
            vaultFieldsPopulated = false
            applyKeyMaskState(plainVisible = false)
            keyFields.forEach { et ->
                et.setText("")
                et.isEnabled = false
                et.hint = "🔒 Locked — Tap Vault Action to Authenticate"
            }
        } else {
            etStreamKey.hint = "Paste your YouTube / Twitch / Kick Stream Key"
            etShortsKey.hint = "Paste 9:16 Vertical / Shorts Stream Key"
            etTwitchKey.hint = "Simulcast #1 Stream Key (live_...)"
            etKickKey.hint = "Simulcast #2 Stream Key (sk_...)"
            if (shouldLoadVaultFieldsFromKeystore(locked, vaultFieldsPopulated, etStreamKey.isEnabled)) {
                etStreamKey.setText(KeystoreVault.getStreamKey(this))
                etShortsKey.setText(KeystoreVault.getShortsStreamKey(this))
                etTwitchKey.setText(KeystoreVault.getTwitchStreamKey(this))
                etKickKey.setText(KeystoreVault.getKickStreamKey(this))
                vaultFieldsPopulated = true
            }
            keyFields.forEach { it.isEnabled = true }
        }
    }

    private fun runWithVaultUnlocked(onUnlocked: () -> Unit) {
        if (!isVaultUiLocked()) {
            onUnlocked()
            return
        }
        SolSecurityShield.promptVaultUnlock(
            activity = this,
            onSuccess = {
                vaultUnlockedForSession = true
                syncVaultKeyFieldsToLockState()
                refreshAllUi()
                onUnlocked()
            },
            onFailureOrCancel = { err ->
                Toast.makeText(this, "Vault remains locked ($err).", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun toggleVaultBiometricLock() {
        val enabling = !settings.vaultBiometricLockEnabled
        if (enabling) {
            if (!SolSecurityShield.canAuthenticateBiometricOrCredential(this)) {
                Toast.makeText(this, "Set a Fingerprint, Face, or Screen PIN in Android Settings first.", Toast.LENGTH_LONG).show()
                return
            }
            saveVaultInputs(showToast = false)
            SolSecurityShield.promptVaultUnlock(
                activity = this,
                title = "Enable Vault Biometric Lock",
                subtitle = "Confirm device lock to protect viewing & editing your Stream Keys",
                onSuccess = {
                    vaultUnlockedForSession = false
                    updateSetting(settings.copy(vaultBiometricLockEnabled = true))
                    syncVaultKeyFieldsToLockState()
                    Toast.makeText(this, "🔒 Biometric Key Vault Lock enabled! (GO LIVE still works in 1 tap.)", Toast.LENGTH_LONG).show()
                },
                onFailureOrCancel = { err ->
                    Toast.makeText(this, "Could not enable lock ($err).", Toast.LENGTH_SHORT).show()
                }
            )
        } else {
            runWithVaultUnlocked {
                vaultUnlockedForSession = true
                updateSetting(settings.copy(vaultBiometricLockEnabled = false))
                syncVaultKeyFieldsToLockState()
                Toast.makeText(this, "Vault Biometric Lock disabled.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyKeyMaskState(plainVisible: Boolean) {
        showStreamKeyPlain = plainVisible
        DashboardUiKit.applyPlaintextKeyFlagSecure(window, plaintextKeysVisible = plainVisible)
        if (!::etStreamKey.isInitialized) return
        val method = if (plainVisible) null else PasswordTransformationMethod.getInstance()
        val inType = if (plainVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        listOf(etStreamKey, etShortsKey, etTwitchKey, etKickKey).forEach { et ->
            et.inputType = inType
            et.transformationMethod = method
            et.setSelection(et.text?.length ?: 0)
        }
        if (::btnShowHideKey.isInitialized) {
            btnShowHideKey.text = if (plainVisible) "Hide Key" else "Show Key"
        }
    }

    private fun toggleKeyVisibility() = applyKeyMaskState(!showStreamKeyPlain)

    private fun refreshProtectBanner(health: LiveHardwareHealth) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val battUnrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        val lowStorage = health.storageFreePercent in 1 until CodecCapabilityProbe.LOW_STORAGE_WARN_PERCENT
        val allHealthy = battUnrestricted && !lowStorage

        tvProtectTip.visibility = View.VISIBLE
        tvProtectTip.text = DashboardDialogs.buildBrandAntiKillOneLiner(health.storageFreePercent, health.storageFreeGb)

        if (allHealthy) {
            tvChipProtection.text = "Protected ✓"
            tvChipProtection.setTextColor(Color.parseColor("#A7F3D0"))
            tvChipProtection.background = DashboardUiKit.roundedDrawable(this, "#0A2B22", "#10B981")
            boxProtectBanner.background = DashboardUiKit.cardDrawable(this, "#08201A", "#10B981")
            tvProtectTitle.text = "🛡️ Long-Stream Protection: Unrestricted ✓"
            tvProtectTitle.setTextColor(Color.parseColor("#A7F3D0"))
            btnProtectAction.text = "Tips"
            btnProtectAction.setTextColor(Color.parseColor("#A7F3D0"))
            btnProtectAction.background = DashboardUiKit.roundedDrawable(this, "#0D3329", "#10B981")
        } else {
            tvChipProtection.text = if (lowStorage) "Low Storage!" else "Setup Needed"
            tvChipProtection.setTextColor(Color.parseColor("#FDE68A"))
            tvChipProtection.background = DashboardUiKit.roundedDrawable(this, "#2B1D0A", "#F59E0B")
            boxProtectBanner.background = DashboardUiKit.cardDrawable(this, "#1F170A", "#F59E0B")
            tvProtectTitle.text = if (lowStorage) {
                "⚠️ SolStorageGuard™: Low Storage (${health.storageFreePercent}% Free)"
            } else {
                "🛡️ Long-Stream Protection: Setup Needed"
            }
            tvProtectTitle.setTextColor(Color.parseColor("#FDE68A"))
            btnProtectAction.text = if (!battUnrestricted) "Protect" else "Tips"
            btnProtectAction.setTextColor(Color.parseColor("#050A14"))
            btnProtectAction.background = DashboardUiKit.roundedDrawable(this, "#F59E0B", "#FDE68A")
        }
    }

    private fun refreshAccordionHeaders() {
        val simOpen = boxSimulcastDrawer.visibility == View.VISIBLE
        val activeSimCount = (if (settings.simulcastTwitchEnabled) 1 else 0) +
            (if (settings.simulcastKickEnabled) 1 else 0) +
            (if (!settings.isVertical && settings.dualFormatCompanionEnabled) 1 else 0)
        val simSummary = if (activeSimCount > 0) "$activeSimCount Active" else "Primary Only"
        btnToggleSimulcastDrawer.text = "${if (simOpen) "▾" else "▸"} Simulcast, 9:16 Shorts Key & Dual-Format ($simSummary)"

        val sceneOpen = boxSceneProDrawer.visibility == View.VISIBLE
        val proTags = buildList {
            if (settings.shortsScoreLoupe != "OFF") add("FeedL")
            if (settings.shortsMinimapLoupe != "OFF") add("MapL")
            if (settings.shortsVerticalAnchor == "ABOVE_CHAT") add("Above")
            if (settings.hudTelemetryEnabled) add("HUD")
            if (settings.qrOverlayEnabled && settings.qrOverlayText.isNotBlank()) add("QR")
            if (settings.pngTuberEnabled) add("Avatar")
            if (settings.overlayImageEnabled) add(SolStreamService.formatCompactOverlayPositionTag(true, settings.overlayPosition))
            if (settings.minimapShieldEnabled) add("Blur")
        }
        val sceneSummary = if (proTags.isEmpty()) "All OFF" else proTags.joinToString(" • ")
        btnToggleSceneProDrawer.text = "${if (sceneOpen) "▾" else "▸"} SolShorts™, Scenes, SolHUD™, QR & SolCodec™ ($sceneSummary)"

        val voiceOpen = boxVoiceStageDrawer.visibility == View.VISIBLE
        val hpfTag = if (settings.hpfCutoffHz == 0) "HPF:OFF" else "${settings.hpfCutoffHz}Hz"
        btnToggleVoiceStageDrawer.text = "${if (voiceOpen) "▾" else "▸"} Individual Voice Stages ($hpfTag • ${settings.voiceGenderProfile})"
    }

    private fun refreshAllUi() {
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val battUnrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        val accEnabled = isAccessibilityServiceEnabled()
        val isLive = SolStreamService.isBroadcastLive

        val health = lastIdleHealth ?: CodecCapabilityProbe.readLiveHardwareHealth(this).also { lastIdleHealth = it }
        refreshProtectBanner(health)

        val longDim = max(settings.width, settings.height)
        val shortDim = min(settings.width, settings.height)
        val heroResShort = when {
            longDim >= 3840 -> "4K (2160p)"; longDim >= 2560 -> "1440p (2K)"; longDim >= 1920 -> "1080p (FHD)"
            longDim >= 1280 -> "720p (HD)"; longDim >= 800 -> "480p"; else -> "360p"
        }
        val compactRes = when {
            longDim >= 3840 -> "4K"; longDim >= 2560 -> "1440p"; longDim >= 1920 -> "1080p"
            longDim >= 1280 -> "720p"; longDim >= 800 -> "480p"; else -> "360p"
        }
        val strictDest = KeystoreVault.isStrictH264Destination(settings)
        val destMaxLong = KeystoreVault.maxLongSideForDestination(settings)
        val destMaxMbps = KeystoreVault.maxVideoBitrateKbpsForDestination(settings) / 1000
        val effectiveActiveCodec = if (strictDest) "H264" else settings.codec.uppercase(Locale.US)
        val destName = DashboardSettingsHelper.activeStrictDestinationName(settings)

        tvChipAudio.text = "SolLuxe 3.2 • ${settings.voicePreset}"
        tvChipVideo.text = "${compactRes}${settings.fps} • $effectiveActiveCodec"

        tvLiveBanner.text = when {
            SolStreamService.needsProjectionReapproval ->
                "STATUS: Screen capture paused by Android (lock/system). Tap orange button below to re-approve!"
            isLive -> "STATUS: ${SolStreamService.currentLiveStateLabel} • Live controls & Floating Pill sync in 0 ms"
            SolStreamService.isBenchmarkRunning -> "STATUS: SolBench™ Recording Thermal, Watts & FPS for $benchmarkTargetAppName..."
            else -> "STATUS: ${health.toIdleStatusBanner()}"
        }
        btnReapproveCapture.visibility = if (SolStreamService.needsProjectionReapproval) View.VISIBLE else View.GONE

        val mbpsStr = DashboardSettingsHelper.formatBitrateMbps(settings.targetBitrateKbps)
        tvHeroResValue.text = "🎥 $heroResShort"
        tvHeroFpsValue.text = "⚡ ${settings.fps} FPS"
        tvHeroBitrateValue.text = "📡 $mbpsStr"

        // Card 0: Honest Tier Label (shows "(Customized)" if edited away from defaults)
        val activeTier = DeviceTier.fromId(settings.deviceTier)
        val recTier = scanSummary.recommendedTier
        val tierCustomized = DashboardSettingsHelper.isCustomizedFromTier(settings, activeTier, scanSummary)
        tierButtons.forEach { (t, btn) ->
            val selected = (t == activeTier)
            val fill = when { selected && t == DeviceTier.ULTRA -> "#4C1D95"; selected -> "#0D3652"; else -> "#0F1727" }
            val stroke = if (selected) "#00E5FF" else if (t == recTier) "#38BDF8" else "#223149"
            btn.setTextColor(Color.parseColor(if (selected) "#F8FAFC" else "#94A3B8"))
            btn.background = DashboardUiKit.roundedDrawable(this, fill, stroke)
        }
        val tierTitleDisplay = DashboardSettingsHelper.formatActiveTierLabel(activeTier, tierCustomized)
        tvTierDescription.text =
            "Active Tier: $tierTitleDisplay (${activeTier.badgeSummary})\n" +
                "Recommended for ${scanSummary.deviceModel}: ${recTier.title} Tier"

        // Card 1: Pre-Flight Readiness
        val allFourReady = micGranted && notifGranted && battUnrestricted && accEnabled
        tvPreflightStatus.text =
            "• Mic Permission: ${DashboardUiKit.okWait(micGranted)}   • Notifications: ${DashboardUiKit.okWait(notifGranted)}\n" +
                "• Battery Unrestricted: ${DashboardUiKit.okWait(battUnrestricted)}   • Accessibility Dock: ${DashboardUiKit.okWait(accEnabled)}"
        tvPreflightAudioWifiLine.text = SolDualAudioEngine.inspectPreFlightAudioAndWifiCoexistence(this)
        DashboardUiKit.styleToggleBtn(this, btnGrantMicNotif, micGranted && notifGranted)
        DashboardUiKit.styleToggleBtn(this, btnUnrestrictedBatt, battUnrestricted)
        DashboardUiKit.styleToggleBtn(this, btnTapAccessibilityFirst, accEnabled)
        DashboardUiKit.styleToggleBtn(this, btnUnlockRestricted, accEnabled, "#13284A", "#38BDF8")

        if (allFourReady) {
            btnPreflightCollapsedToggle.visibility = View.VISIBLE
            btnPreflightCollapsedToggle.text = if (preflightManuallyExpanded) {
                "▾ All 4 Pre-Flight Checks READY (Tap to Collapse)"
            } else {
                "✅ All 4 Pre-Flight Checks READY (Tap to Expand Setup & Anti-Kill Guide)"
            }
            boxPreflightButtonsContainer.visibility = if (preflightManuallyExpanded) View.VISIBLE else View.GONE
        } else {
            btnPreflightCollapsedToggle.visibility = View.GONE
            boxPreflightButtonsContainer.visibility = View.VISIBLE
        }
        tvRestrictedHint.visibility = if (accEnabled) View.GONE else View.VISIBLE

        // Card 2: Profiles, Platform, Vault, Biometric Lock & SolShield™
        val loadedProfiles = KeystoreVault.loadAllStudioProfiles(this, settings, scanSummary)
        for (idx in studioProfileButtons.indices) {
            val prof = loadedProfiles.getOrNull(idx) ?: continue
            studioProfileButtons[idx].text = if (prof.isUserCustomized) "★ ${prof.name}" else prof.name
            DashboardUiKit.styleToggleBtn(this, studioProfileButtons[idx], idx == activeStudioProfileSlot)
        }
        val activePlat = settings.platformPreset.uppercase(Locale.US)
        platformPillButtons.forEach { (pKey, btn) -> DashboardUiKit.styleToggleBtn(this, btn, pKey == activePlat) }

        tvVaultSecurityLabel.text = "Primary Stream Key (AES-256-GCM • ${KeystoreVault.getKeySecurityDescription()}):"
        val badgePrimaryKey = if (isVaultUiLocked() || !vaultFieldsPopulated) {
            KeystoreVault.getStreamKey(this)
        } else {
            etStreamKey.text?.toString()?.takeIf { it.isNotBlank() } ?: KeystoreVault.getStreamKey(this)
        }
        val badgeShortsKey = if (isVaultUiLocked() || !vaultFieldsPopulated) {
            KeystoreVault.getShortsStreamKey(this)
        } else {
            etShortsKey.text?.toString()?.takeIf { it.isNotBlank() } ?: KeystoreVault.getShortsStreamKey(this)
        }
        val cleanBadgePrimary = KeystoreVault.sanitizeStreamKeyInput(badgePrimaryKey)
        val cleanBadgeShorts = KeystoreVault.sanitizeStreamKeyInput(badgeShortsKey)
        val hasAnyActiveKey = cleanBadgePrimary.isNotEmpty() || cleanBadgeShorts.isNotEmpty()
        tvKeyStatusBadge.text = when {
            cleanBadgePrimary.isNotEmpty() -> KeystoreVault.getMaskedKeyStatusBadge(cleanBadgePrimary)
            cleanBadgeShorts.isNotEmpty() -> {
                val tail = if (cleanBadgeShorts.length >= 4) cleanBadgeShorts.takeLast(4) else cleanBadgeShorts
                "🔒 Shorts Key (••••$tail)"
            }
            else -> "⚠️ Empty"
        }
        tvKeyStatusBadge.setTextColor(Color.parseColor(if (hasAnyActiveKey) "#00E5FF" else "#FFC400"))
        tvKeyStatusBadge.background = DashboardUiKit.roundedDrawable(
            this,
            if (hasAnyActiveKey) "#0D3652" else "#3E2723",
            if (hasAnyActiveKey) "#00E5FF" else "#FFC400"
        )
        btnShowHideKey.text = if (isVaultUiLocked()) "Unlock Vault" else if (showStreamKeyPlain) "Hide Key" else "Show Key"
        btnVaultBiometricLock.text = when {
            !settings.vaultBiometricLockEnabled -> "🔒 Biometric Vault Lock: OFF"
            isVaultUiLocked() -> "🔒 Biometric Vault Lock: LOCKED"
            else -> "🔓 Biometric Vault Lock: UNLOCKED"
        }
        DashboardUiKit.styleToggleBtn(this, btnVaultBiometricLock, settings.vaultBiometricLockEnabled)
        btnSolShieldToggle.text = "🛡️ SolShield™ Integrity: ${DashboardUiKit.onOff(settings.solShieldEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnSolShieldToggle, settings.solShieldEnabled)

        btnUseShortsSlot.text = "Use Slot #2 Key for 9:16 Vertical Shorts: ${DashboardUiKit.onOff(settings.useShortsKeySlot)}"
        DashboardUiKit.styleToggleBtn(this, btnUseShortsSlot, settings.useShortsKeySlot)

        val dualSupported = scanSummary.supportsDualFormatCompanion(primaryCodec = settings.codec)
        val splitSupported = scanSummary.selectCompanionEncoder(primaryCodec = settings.codec, requireH264Only = true) != null
        val splitModeActive = settings.simulcastSplitEncode && splitSupported
        btnSimulcastMode.text = if (splitModeActive) {
            "Simulcast Mode: Dual-Encode Split (YT 1440p HEVC + Aux 1080p H.264)"
        } else {
            "Simulcast Mode: Single-Encode Cool Mode (0% Extra Heat • Shared H.264)"
        }
        DashboardUiKit.styleToggleBtn(this, btnSimulcastMode, splitModeActive, "#13284A", "#38BDF8")
        btnSimulcastTwitch.text = "Simulcast Target #1 (Twitch / Custom): ${DashboardUiKit.onOff(settings.simulcastTwitchEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnSimulcastTwitch, settings.simulcastTwitchEnabled)
        btnSimulcastKick.text = "Simulcast Target #2 (Kick / Rooter / Custom): ${DashboardUiKit.onOff(settings.simulcastKickEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnSimulcastKick, settings.simulcastKickEnabled)

        val compCodecHint = scanSummary.selectCompanionEncoder(settings.codec, requireH264Only = false)?.codecKey
        val companionEffectiveOn = !settings.isVertical && settings.dualFormatCompanionEnabled
        btnDualCompanion.text = "Dual-Format 16:9 + 9:16 Companion: ${DashboardUiKit.onOff(companionEffectiveOn)}" + when {
            settings.isVertical -> " (16:9 Primary Only)"
            !dualSupported -> " (Needs 2-Instance HW)"
            compCodecHint != null -> " ($compCodecHint)"
            else -> ""
        }
        DashboardUiKit.styleToggleBtn(this, btnDualCompanion, companionEffectiveOn)
        btnCompanionBitrate.text = "9:16 Companion Bitrate: ${DashboardSettingsHelper.formatBitrateMbps(settings.dualFormatBitrateKbps)} (2–20M)"
        btnNetTest.isEnabled = !isLive && !DashboardDialogs.isNetworkTestRunning
        btnNetTest.text = if (isLive) "Speed Test Locked While Live" else "Test Internet: Download, Upload, RTT & Advisor"

        // Card 3: Video Engine
        val restartSuffix = if (isLive) " [Next]" else ""
        val av1Available = scanSummary.av1Hardware != null &&
            (scanSummary.av1Hardware?.supports1440p60 == true || scanSummary.av1Hardware?.supports1080p60 == true)
        resPillButtons.forEach { (wKey, btn) ->
            DashboardUiKit.styleToggleBtn(this, btn, longDim == wKey)
            btn.alpha = if (wKey > destMaxLong) 0.42f else 1.0f
        }
        codecPillButtons.forEach { (cKey, btn) ->
            DashboardUiKit.styleToggleBtn(this, btn, cKey == effectiveActiveCodec)
            btn.alpha = if ((strictDest && cKey != "H264") || (cKey == "AV1" && !av1Available)) 0.42f else 1.0f
        }
        fpsPillButtons.forEach { (fVal, btn) -> DashboardUiKit.styleToggleBtn(this, btn, settings.fps == fVal) }
        framingPillButtons.forEach { (fKey, btn) -> DashboardUiKit.styleToggleBtn(this, btn, settings.framingMode.equals(fKey, true)) }

        val frameDisp = if (settings.framingMode == "STRETCH") "STRETCH 16:9" else settings.framingMode
        val statusExtras = buildList {
            if (strictDest) add("Locked for $destName (H.264 CBR <=1080p ${destMaxMbps}M)")
            else if (!av1Available && effectiveActiveCodec != "AV1") add("AV1: No HW")
            if (longDim <= 864 && settings.fps == 60) add("YT 480p plays @30")
            if (isLive) add("Codec/Res/FPS apply [Next]")
        }
        tvVideoStatusLine.text = "Active: $heroResShort • ${settings.fps} FPS • $effectiveActiveCodec • $frameDisp" +
            if (statusExtras.isNotEmpty()) " • ${statusExtras.joinToString(" • ")}" else ""

        btnOrientationFlip.text = if (settings.isVertical) "Format: 9:16 Vertical Shorts$restartSuffix"
        else "Format: 16:9 Wide (${settings.landscapeFlip}° USB-C Flip)"
        btnBitrateCycle.text = if (strictDest) "Target: $mbpsStr (Cap ${destMaxMbps}M)" else "Target: $mbpsStr"
        btnRateControl.text = if (strictDest) "Rate: CBR (Locked for $destName)$restartSuffix"
        else "Rate: ${if (settings.useVbr) "VBR (Test)" else "CBR (Rec)"}$restartSuffix"
        btnAbr.text = "Ping Guard ABR 2.0: ${DashboardUiKit.onOff(settings.adaptiveBitrate)}"
        DashboardUiKit.styleToggleBtn(this, btnAbr, settings.adaptiveBitrate)
        btnUpscaler.text = if (settings.upscalerMode == "BILINEAR") "Scaler: BILINEAR" else "Scaler: ${settings.upscalerMode} (Auto Crisp-RGSS)"
        btnSmartZoom.text = "Zoom: ${settings.smartZoomPercent}% (100–250%)"

        val activeGrade = KeystoreVault.sanitizeCinemaGradeMode(settings.cinemaGradeMode)
        btnFilmic.text = formatCinemaGradeButtonLabel(activeGrade)
        DashboardUiKit.styleToggleBtn(this, btnFilmic, activeGrade != "OFF")
        btnAmoledVivid.text = "SolVivid™ 3.0: ${DashboardUiKit.onOff(settings.amoledVivid)}"
        DashboardUiKit.styleToggleBtn(this, btnAmoledVivid, settings.amoledVivid)
        btnShadowBoost.text = "Adaptive Dark-Corner Boost: ${DashboardUiKit.onOff(settings.shadowBoost)}"
        DashboardUiKit.styleToggleBtn(this, btnShadowBoost, settings.shadowBoost)
        val activeTemp = KeystoreVault.sanitizeColorTempFilter(settings.colorTempFilter)
        btnColorTemp.text = formatColorTempButtonLabel(activeTemp)
        DashboardUiKit.styleToggleBtn(this, btnColorTemp, activeTemp != "NEUTRAL", "#13284A", "#38BDF8")
        btnSharpen.text = if (settings.gpuSharpen) "SolPulse™ Luma-CAS: ON (QP-Adaptive)" else "SolPulse™ Luma-CAS: OFF (Coolest Temp)"
        DashboardUiKit.styleToggleBtn(this, btnSharpen, settings.gpuSharpen)

        val anchorAbove = settings.shortsVerticalAnchor.equals("ABOVE_CHAT", true)
        btnShortsAnchor.text = if (anchorAbove) "9:16 Pos: ABOVE CHAT (+10% Up)" else "9:16 Pos: CENTER (0%)"
        DashboardUiKit.styleToggleBtn(this, btnShortsAnchor, anchorAbove)
        btnShortsHeaderLayout.text = "Shorts Pro Header: ${DashboardUiKit.onOff(settings.shortsHeaderLayout)}"
        DashboardUiKit.styleToggleBtn(this, btnShortsHeaderLayout, settings.shortsHeaderLayout)
        btnShortsScoreLoupe.text = formatShortsScoreLoupeButtonLabel(settings.shortsScoreLoupe)
        DashboardUiKit.styleToggleBtn(this, btnShortsScoreLoupe, !settings.shortsScoreLoupe.equals("OFF", true))
        val mapSuppressed = SolVideoPipeline.isMinimapLoupeSuppressedByShield(
            settings.shortsMinimapLoupe, settings.minimapShieldEnabled, settings.minimapShieldCorner
        )
        btnShortsMinimapLoupe.text = formatShortsMinimapLoupeButtonLabel(settings.shortsMinimapLoupe, mapSuppressed)
        DashboardUiKit.styleToggleBtn(this, btnShortsMinimapLoupe, !settings.shortsMinimapLoupe.equals("OFF", true) && !mapSuppressed)

        val hasActiveLoupes = !settings.shortsScoreLoupe.equals("OFF", true) ||
            (!settings.shortsMinimapLoupe.equals("OFF", true) && !mapSuppressed)
        val tier1920 = settings.framingMode.equals("FILL", true) || (settings.framingMode.equals("SMART", true) && settings.smartZoomPercent >= 175)
        val tier1760 = (settings.framingMode.equals("SMART", true) && settings.smartZoomPercent >= 135) || hasActiveLoupes
        btnShortsCaptureCooler.text = when {
            !settings.shortsCaptureCooler -> "Shorts Capture Cooler: OFF (Full Panel)$restartSuffix"
            shortDim > 1080 -> "Shorts Capture Cooler: ON (Bypassed >1080p)$restartSuffix"
            tier1920 -> "Shorts Capture Cooler (1920p Sharp • -33% BW): ON$restartSuffix"
            tier1760 -> "Shorts Capture Cooler (1760p Balanced • -44% BW): ON$restartSuffix"
            else -> "Shorts Capture Cooler (1600p Cool • -53% BW): ON$restartSuffix"
        }
        DashboardUiKit.styleToggleBtn(this, btnShortsCaptureCooler, settings.shortsCaptureCooler && shortDim <= 1080)

        btnHudTelemetryToggle.text = "SolHUD™ Telemetry: ${DashboardUiKit.onOff(settings.hudTelemetryEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnHudTelemetryToggle, settings.hudTelemetryEnabled)
        btnHudTelemetryCorner.text = "HUD Corner: ${SolStreamService.formatCompactCornerShortTag(settings.hudTelemetryCorner)}"
        if (!etQrOverlayText.hasFocus() && etQrOverlayText.text?.toString() != settings.qrOverlayText) etQrOverlayText.setText(settings.qrOverlayText)
        val qrActive = settings.qrOverlayEnabled && settings.qrOverlayText.isNotBlank()
        btnQrOverlayToggle.text = "Corner QR Overlay: ${DashboardUiKit.onOff(qrActive)}"
        DashboardUiKit.styleToggleBtn(this, btnQrOverlayToggle, qrActive)
        btnQrOverlayCorner.text = "QR Corner: ${SolStreamService.formatCompactCornerShortTag(settings.qrOverlayCorner)}"

        val hasPngIdle = SolSceneAssetStore.hasCustomAsset(this, SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE)
        val hasPngTalk = SolSceneAssetStore.hasCustomAsset(this, SolSceneAssetStore.AssetSlot.PNGTUBER_TALK)
        btnPickPngTuberIdle.text = "Idle PNG (${if (hasPngIdle) "Saved" else "Default"})"
        DashboardUiKit.styleToggleBtn(this, btnPickPngTuberIdle, hasPngIdle, "#13284A", "#38BDF8")
        btnPickPngTuberTalk.text = "Talk PNG (${if (hasPngTalk) "Saved" else "Default"})"
        DashboardUiKit.styleToggleBtn(this, btnPickPngTuberTalk, hasPngTalk, "#13284A", "#38BDF8")
        btnPngTuberToggle.text = "Avatar: ${DashboardUiKit.onOff(settings.pngTuberEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnPngTuberToggle, settings.pngTuberEnabled)
        btnPngTuberCorner.text = "Pos: ${SolStreamService.formatCompactCornerShortTag(settings.pngTuberCorner)}"
        btnPngTuberSize.text = "Size: ${settings.pngTuberSizePercent}%"

        val hasStart = SolSceneAssetStore.hasCustomAsset(this, SolSceneAssetStore.AssetSlot.STARTING_SOON)
        val hasBrb = SolSceneAssetStore.hasCustomAsset(this, SolSceneAssetStore.AssetSlot.BRB_SCENE)
        val hasOv = SolSceneAssetStore.hasCustomAsset(this, SolSceneAssetStore.AssetSlot.OVERLAY_PNG)
        val hasPost = SolSceneAssetStore.hasCustomAsset(this, SolSceneAssetStore.AssetSlot.SHORTS_POSTER)
        btnPickStartImg.text = "Starting Soon Img (${if (hasStart) "Saved" else "Default"})"
        DashboardUiKit.styleToggleBtn(this, btnPickStartImg, hasStart, "#13284A", "#38BDF8")
        btnPickBrbImg.text = "BRB Privacy Img (${if (hasBrb) "Saved" else "Default"})"
        DashboardUiKit.styleToggleBtn(this, btnPickBrbImg, hasBrb, "#13284A", "#38BDF8")
        btnPickOverlayPng.text = "Pick .PNG Logo (${if (hasOv) "Saved" else "None"})"
        DashboardUiKit.styleToggleBtn(this, btnPickOverlayPng, hasOv, "#13284A", "#38BDF8")
        btnOverlayPosition.text = if (!settings.overlayImageEnabled) "Logo Overlay: OFF" else when (settings.overlayPosition) {
            "TOP_LEFT" -> "Logo: Top-Left (TL)"; "TOP_RIGHT" -> "Logo: Top-Right (TR)"
            "BOTTOM_LEFT" -> "Logo: Bottom-Left (BL)"; "BOTTOM_RIGHT" -> "Logo: Bottom-Right (BR)"
            else -> "Logo: Full-Screen Frame"
        }
        DashboardUiKit.styleToggleBtn(this, btnOverlayPosition, settings.overlayImageEnabled)
        btnPickShortsPoster.text = "9:16 Poster (${if (hasPost) "Saved" else "Pick Image"})"
        DashboardUiKit.styleToggleBtn(this, btnPickShortsPoster, hasPost, "#13284A", "#38BDF8")

        if (!etBannerText.hasFocus() && etBannerText.text?.toString() != settings.liveBannerText) etBannerText.setText(settings.liveBannerText)
        btnBannerToggle.text = "Live Text Banner: ${DashboardUiKit.onOff(settings.liveBannerEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnBannerToggle, settings.liveBannerEnabled)
        btnBannerPos.text = "Banner Pos: ${settings.liveBannerPosition}"
        btnShortsBackdrop.text = formatShortsBackdropButtonLabel(settings.shortsBackdropMode)
        btnMinimapShield.text = "Privacy / Minimap Blur Shield: ${DashboardUiKit.onOff(settings.minimapShieldEnabled)} (${settings.minimapShieldCorner})"
        DashboardUiKit.styleToggleBtn(this, btnMinimapShield, settings.minimapShieldEnabled)
        btnAutoBlurKeyboard.text = "Auto-Blur Keyboard (Bottom Half When Typing): ${DashboardUiKit.onOff(settings.autoBlurKeyboard)}"
        DashboardUiKit.styleToggleBtn(this, btnAutoBlurKeyboard, settings.autoBlurKeyboard)

        val glDisp = if (settings.glEngineMode == "ES20") "ES 2.0" else "ES 3.0 SolClarity"
        btnGlEngine.text = "OpenGL Engine: ${settings.glEngineMode} ($glDisp • Max: ES ${scanSummary.maxGlEsVersion})$restartSuffix"
        val hdrSupported = scanSummary.hevcHardware?.supports10BitHdr == true
        btnHdr10.text = when {
            strictDest -> "10-Bit HDR10: OFF (SDR Only on $destName)"
            effectiveActiveCodec != "HEVC" -> "10-Bit HDR10 (HEVC Only): ${DashboardUiKit.onOff(settings.hdr10Enabled)}$restartSuffix"
            !hdrSupported -> "10-Bit HDR10 (HLG): ${DashboardUiKit.onOff(settings.hdr10Enabled)} (8-Bit HW)$restartSuffix"
            else -> "True 10-Bit HDR10 (HLG): ${DashboardUiKit.onOff(settings.hdr10Enabled)}$restartSuffix"
        }
        DashboardUiKit.styleToggleBtn(this, btnHdr10, settings.hdr10Enabled && !strictDest && effectiveActiveCodec == "HEVC")
        btnRoiMode.text = "SolEye™ Hardware ROI: ${settings.roiMode} (Event-Driven -2/+2)"
        DashboardUiKit.styleToggleBtn(this, btnRoiMode, settings.roiMode != "OFF")
        val kfTag = if (strictDest) "${settings.keyframeIntervalSec}s (Locked)" else "${settings.keyframeIntervalSec}s"
        btnKeyframeAndBFrames.text = "IDR Keyframe: $kfTag | B-Frames: 0$restartSuffix"
        val qpLabel = when (settings.qpMaxCap) { 0 -> "Auto (14..51)"; 32 -> "14..32"; 36 -> "14..36"; 38 -> "14..38"; else -> "14..${settings.qpMaxCap}" }
        btnQpAndLatency.text = "QP Range: $qpLabel | Low-Lat: ${DashboardUiKit.onOff(settings.lowLatencyCodecHint)}$restartSuffix"

        // Card 4: Audio Studio
        val selectedMicLabel = micOptions.firstOrNull { it.deviceId == settings.micDeviceId }?.label
            ?: micOptions.firstOrNull()?.label ?: "Auto (Phone Studio Mic Locked)"
        val activeHwAcoustic = SolDualAudioEngine.detectHardwareAcousticMode(this, settings.micDeviceId, settings.speakerAecEnabled)
        btnMicDevice.text = "Mic Input: $selectedMicLabel • [${activeHwAcoustic.title}]"
        btnMicSource.text = "Source: " + when (settings.micAudioSource) {
            1 -> "MIC (Raw)"; 6 -> "VOICE_REC (48kHz)"; 7 -> "VOICE_COMM (AEC)"; else -> "AUTO (48kHz Studio)"
        }
        btnAudioBitrate.text = "Master AAC: ${settings.audioBitrateKbps} kbps${if (strictDest) " (Max 160k)" else ""}$restartSuffix"

        val gProf = settings.voiceGenderProfile.uppercase(Locale.US)
        DashboardUiKit.styleToggleBtn(this, btnGenderNeutral, gProf == "NEUTRAL")
        DashboardUiKit.styleToggleBtn(this, btnGenderMale, gProf == "MALE")
        DashboardUiKit.styleToggleBtn(this, btnGenderFemale, gProf == "FEMALE")
        btnVoicePreset.text = "Voice Preset: ${MicDspProcessor.presetDisplayName(settings.voicePreset)}"
        DashboardUiKit.styleToggleBtn(this, btnVoicePreset, settings.voicePreset != "RAW", "#2E1065", "#8B5CF6")

        val nsModeDesc = when {
            settings.voicePreset == "RAW" -> "Bypassed (RAW Mode)"
            settings.noiseSuppressMode == "RNNOISE" -> if (SolNativeRnnoise.isLibraryLoaded && SolNativeRnnoise.isNeuralModelReady) "Native C 48kHz RNNoise" else "C Bark-MMSE"
            settings.noiseSuppressMode == "LIGHT" -> "Light Spectral Cut"
            settings.noiseSuppressMode == "HW_NS" -> "Phone Chip HW NS"
            else -> "OFF"
        }
        val nsLvlDesc = when (settings.rnnoiseLevel) { 0 -> "OFF (0%)"; 1 -> "Lv1 (65%)"; 2 -> "Lv2 (88%)"; else -> "Lv3 (100%)" }
        val denoiserActive = settings.voicePreset != "RAW" && settings.noiseSuppressMode != "OFF" && settings.rnnoiseLevel > 0
        btnNoiseSuppressMode.text = "Denoiser: $nsModeDesc"
        DashboardUiKit.styleToggleBtn(this, btnNoiseSuppressMode, denoiserActive)
        btnNoiseSuppressLevel.text = "Strength: $nsLvlDesc"
        DashboardUiKit.styleToggleBtn(this, btnNoiseSuppressLevel, denoiserActive)

        btnMicGain.text = "🎙️ Mic Boost: ${settings.micGainPercent}% (Post-DSP + 4× Limiter)"
        btnGameGain.text = "🎮 Game Mix: ${settings.gameGainPercent}% (Up to 250%)"
        suppressSeekBarCallback = true
        seekMicGain.progress = ((settings.micGainPercent.coerceIn(50, 250) - 50) / 5)
        seekGameGain.progress = (settings.gameGainPercent.coerceIn(0, 250) / 5)
        suppressSeekBarCallback = false

        btnDucking.text = if (settings.vadDuckingPercent == 0) "SolPocket™ Duck: OFF" else "SolPocket™ Duck: -${settings.vadDuckingPercent}%"
        DashboardUiKit.styleToggleBtn(this, btnDucking, settings.vadDuckingPercent > 0)
        btnMicDelay.text = "Mic Sync: +${settings.micSyncDelayMs} ms"

        btnGameWide.text = "Cinema 3D Wide (Center-Safe): ${DashboardUiKit.onOff(settings.gameCinemaWideEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnGameWide, settings.gameCinemaWideEnabled)
        btnGameSubPunch.text = "Theater Sub-Punch (62Hz): ${DashboardUiKit.onOff(settings.gameSubPunchEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnGameSubPunch, settings.gameSubPunchEnabled)
        btnGameFootsteps.text = "Footstep Focus (Side-Weighted): ${DashboardUiKit.onOff(settings.gameFootstepFocusEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnGameFootsteps, settings.gameFootstepFocusEnabled)
        btnGameBlastTamer.text = "Blast Tamer (35ms): ${DashboardUiKit.onOff(settings.gameBlastTamerEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnGameBlastTamer, settings.gameBlastTamerEnabled)

        btnStageHpf.text = when {
            settings.hpfCutoffHz == 0 -> "1. Butterworth HPF: OFF"
            settings.hpfAutoMode -> "1. HPF: ${settings.hpfCutoffHz} Hz (Auto)"
            else -> "1. HPF: ${settings.hpfCutoffHz} Hz (Manual)"
        }
        DashboardUiKit.styleToggleBtn(this, btnStageHpf, settings.hpfCutoffHz > 0)
        btnStageTransient.text = "2. <0.6ms Clamper: ${DashboardUiKit.onOff(settings.transientTamerEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageTransient, settings.transientTamerEnabled)
        btnStageGate.text = "3. VAD + Breath Guard: ${DashboardUiKit.onOff(settings.noiseGateEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageGate, settings.noiseGateEnabled)
        btnStageEq.text = "5a. ${settings.voiceGenderProfile} EQ + 16k Air: ${DashboardUiKit.onOff(settings.voiceEqEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageEq, settings.voiceEqEnabled)
        btnStageVelvet.text = "5b. Low-Band Warmth: ${DashboardUiKit.onOff(settings.velvetWarmthEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageVelvet, settings.velvetWarmthEnabled)
        btnStageDeEss.text = "6b. Level-Synced De-Ess: ${DashboardUiKit.onOff(settings.deEsserEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageDeEss, settings.deEsserEnabled)
        btnStageComp.text = "6a. Soft-Knee Leveler: ${DashboardUiKit.onOff(settings.compressorEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageComp, settings.compressorEnabled)
        btnStageWhisper.text = "6a. Quiet-Speech Lift: ${DashboardUiKit.onOff(settings.whisperLiftEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageWhisper, settings.whisperLiftEnabled)
        btnStageSlowAgc.text = "6a. Slow Broadcast AGC: ${DashboardUiKit.onOff(settings.slowAgcEnabled)}"
        DashboardUiKit.styleToggleBtn(this, btnStageSlowAgc, settings.slowAgcEnabled)

        val effectiveAecNow = SolDualAudioEngine.computeEffectiveSpeakerAec(this, settings.speakerAecEnabled, settings.micDeviceId)
        btnStageSpeakerAec.text = when {
            !settings.speakerAecEnabled -> "Speaker Echo-Guard: OFF"
            effectiveAecNow -> "Speaker Echo-Guard: ON (Active)"
            else -> "Speaker Echo-Guard: Paused (Earphones)"
        }
        DashboardUiKit.styleToggleBtn(this, btnStageSpeakerAec, effectiveAecNow)
        btnExtraSafeguards.text = "Scene Mute Mic: ${DashboardUiKit.onOff(settings.brbMuteMicToo)} | Low-Lat Wi-Fi: ${DashboardUiKit.onOff(settings.wifiLowLatencyLock)}"
        DashboardUiKit.styleToggleBtn(this, btnExtraSafeguards, settings.brbMuteMicToo || settings.wifiLowLatencyLock)

        btnRecordMicTest.isEnabled = !isLive
        btnPlayMicTest.isEnabled = !isLive
        btnRecordMicTest.text = if (isLive) "10s Test Locked (Live)" else "Record 10s Test"

        val hasRecoveredCheckpoint = !isLive && DiagnosticsLogger.hasUnfinishedLiveCheckpoint(this)
        btnReportsQuick.text = if (hasRecoveredCheckpoint) "Session Reports (⚡ Recovered 60s)" else "Session Reports (20-Slot)"
        val clipsCount = DiagnosticsLogger.getSavedClipsList(this).size
        btnSavedClipsQuick.text = if (clipsCount > 0) "★ Saved Clips ($clipsCount)" else "★ Saved Clips & AI"

        if (isLive) {
            val stopConfirmActive = lastDashboardStopTapMs > 0L && (SystemClock.uptimeMillis() - lastDashboardStopTapMs) < 2500L
            btnGoLive.text = if (stopConfirmActive) "⚠️ TAP AGAIN WITHIN 2.5s TO STOP LIVE STREAM" else "⏹ STOP LIVE STREAM"
            btnGoLive.background = DashboardUiKit.roundedDrawable(this, "#B71C1C", "#FF1744")
        } else {
            lastDashboardStopTapMs = 0L
            btnGoLive.text = "GO LIVE — START STREAM"
            btnGoLive.background = DashboardUiKit.roundedDrawable(this, "#00695C", "#00E5FF")
        }
        btnBenchmarkApp.text = if (SolStreamService.isBenchmarkRunning) "Stop $benchmarkTargetAppName Bench" else "SolBench™ Other App"
        refreshAccordionHeaders()
    }

    private fun applyChangeResult(res: DashboardSettingsHelper.SettingChangeResult) {
        res.updated?.let { next ->
            updateSetting(next, requiresRestartIfLive = res.requiresRestartIfLive)
            if (res.showFilterClashTip) showFilterClashTipIfAny(next)
        }
        res.toastMessage?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
    }

    private fun updateSetting(
        newSettings: StreamSettings,
        requiresRestartIfLive: Boolean = false,
        userToggledSharp: Boolean = false,
        preserveProfileSlot: Boolean = false
    ) {
        userModifiedSettingsBeforeScan = true
        if (!preserveProfileSlot) activeStudioProfileSlot = -1
        settings = KeystoreVault.enforcePlatformLimits(newSettings).first
        KeystoreVault.saveSettings(this, settings)
        if (SolStreamService.isBroadcastLive) {
            SolStreamService.instance?.applyDashboardSettingsLive(settings)
            if (requiresRestartIfLive) {
                Toast.makeText(this, "Saved for next stream! (Encoder Codec/Res/FPS/HDR/AAC apply on next Go Live.)", Toast.LENGTH_SHORT).show()
            } else if (userToggledSharp && settings.gpuSharpen) {
                Toast.makeText(this, "SolPulse™ Luma-CAS ON live — auto-throttles under high QP.", Toast.LENGTH_SHORT).show()
            }
        }
        refreshAllUi()
    }

    private fun showFilterClashTipIfAny(s: StreamSettings) {
        KeystoreVault.resolveFilterClashTip(s.cinemaGradeMode, s.colorTempFilter, s.amoledVivid)?.let {
            Toast.makeText(this, it, Toast.LENGTH_LONG).show()
        }
    }

    private fun openGlossaryGuide() = DashboardDialogs.showPlainEnglishGlossaryDialog(this, appVersionName) {
        DashboardSettingsHelper.openBatteryUnrestricted(this)
    }

    private fun openAllBrandSetupGuide() = DashboardDialogs.showAllBrandSetupGuide(
        activity = this,
        onOpenBatteryUnrestricted = { DashboardSettingsHelper.openBatteryUnrestricted(this) },
        onOpenAccessibilityDisclosure = { showPlayStoreCompliantAccessibilityDisclosure(false) }
    )

    private fun refreshHardwareAndMicsAsync() {
        if (SolStreamService.isBroadcastLive || CodecCapabilityProbe.isBroadcastStartingOrLive) {
            micOptions = CodecCapabilityProbe.listAvailableMicInputs(this)
            refreshAllUi()
            Toast.makeText(this, "Mic list refreshed live! (HW encoder scan skipped while live.)", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hwScanBusy.compareAndSet(false, true)) return
        Toast.makeText(this, "Scanning hardware encoders & microphones...", Toast.LENGTH_SHORT).show()
        CodecCapabilityProbe.scanDeviceAsync(this, forceRefresh = true) { freshScan ->
            hwScanBusy.set(false)
            if (!isFinishing && !isDestroyed) {
                scanSummary = freshScan
                micOptions = CodecCapabilityProbe.listAvailableMicInputs(this)
                tvHeaderSubtitle.text = "${scanSummary.friendlyHardwareLine()}\n${scanSummary.toBadgeText()}"
                refreshAllUi()
                Toast.makeText(this, "Hardware & mic list refreshed!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadStudioProfileSlot(slotIndex: Int) {
        val loaded = KeystoreVault.loadStudioProfile(this, slotIndex, settings, scanSummary)
        val next = KeystoreVault.enforcePlatformLimits(loaded.settings).first
        val needsRestart = next.codec != settings.codec || next.width != settings.width || next.height != settings.height ||
            next.fps != settings.fps || next.isVertical != settings.isVertical || next.hdr10Enabled != settings.hdr10Enabled ||
            next.audioBitrateKbps != settings.audioBitrateKbps || next.shortsCaptureCooler != settings.shortsCaptureCooler
        activeStudioProfileSlot = slotIndex
        updateSetting(next, requiresRestartIfLive = needsRestart, preserveProfileSlot = true)
        val resTag = "${min(next.width, next.height)}p${next.fps}"
        Toast.makeText(this, "Loaded Profile: ${loaded.name} ($resTag • ${next.codec} • ${DashboardSettingsHelper.formatBitrateMbps(next.targetBitrateKbps)})", Toast.LENGTH_SHORT).show()
    }

    private fun showSaveStudioProfileDialog(slotIndex: Int) {
        val existing = KeystoreVault.loadStudioProfile(this, slotIndex, settings, scanSummary)
        val nameInput = DashboardUiKit.styledEditText(this, existing.name, isPassword = false).apply { hint = "Profile Name (max 20 chars)" }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(4))
            addView(DashboardUiKit.bodyText(this@MainActivity, "Save current settings into Slot #${slotIndex + 1}. (Stream Keys are never saved inside profiles.)"))
            addView(nameInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Studio Profile Slot #${slotIndex + 1}")
            .setView(wrap)
            .setPositiveButton("Save Current Setup") { _, _ ->
                saveVaultInputs(showToast = false)
                val chosenName = nameInput.text?.toString()?.trim()?.take(20).orEmpty().ifBlank { existing.name }
                if (KeystoreVault.saveStudioProfile(this, slotIndex, chosenName, settings)) {
                    activeStudioProfileSlot = slotIndex
                    refreshAllUi()
                    Toast.makeText(this, "Saved current setup to \"$chosenName\"!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Reset Default") { _, _ ->
                KeystoreVault.resetStudioProfile(this, slotIndex)
                if (activeStudioProfileSlot == slotIndex) activeStudioProfileSlot = -1
                refreshAllUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleQrOverlayFromDashboard() {
        val rawText = etQrOverlayText.text?.toString()?.trim()?.take(KeystoreVault.MAX_QR_OVERLAY_CHARS) ?: ""
        val nextEnabled = !(settings.qrOverlayEnabled && settings.qrOverlayText.isNotBlank())
        if (nextEnabled) {
            if (rawText.isEmpty()) {
                Toast.makeText(this, "Enter a YouTube, Discord, or creator link in the QR box first!", Toast.LENGTH_LONG).show()
                return
            }
            val utf8Bytes = rawText.toByteArray(StandardCharsets.UTF_8).size
            if (utf8Bytes > SolHudAndQrRenderer.MAX_QR_UTF8_BYTES) {
                Toast.makeText(this, "QR link is $utf8Bytes bytes (max ${SolHudAndQrRenderer.MAX_QR_UTF8_BYTES}). Shorten the link!", Toast.LENGTH_LONG).show()
                return
            }
        }
        updateSetting(settings.copy(qrOverlayText = rawText, qrOverlayEnabled = nextEnabled))
    }

    private fun selectPlatformPreset(platformKey: String) {
        val p = platformKey.uppercase(Locale.US)
        val prevPlat = settings.platformPreset.uppercase(Locale.US)
        val newUrl = when (p) {
            "YOUTUBE" -> KeystoreVault.DEFAULT_YOUTUBE_RTMPS
            "TWITCH" -> KeystoreVault.DEFAULT_TWITCH_RTMPS
            "KICK" -> KeystoreVault.DEFAULT_KICK_RTMPS
            else -> etRtmpsUrl.text?.toString() ?: KeystoreVault.DEFAULT_YOUTUBE_RTMPS
        }
        etRtmpsUrl.setText(newUrl)
        saveVaultInputs(showToast = false)

        val updated = when (p) {
            "TWITCH" -> KeystoreVault.enforcePlatformLimits(settings.copy(platformPreset = "TWITCH")).first
            "KICK" -> KeystoreVault.enforcePlatformLimits(settings.copy(platformPreset = "KICK")).first
            "YOUTUBE" -> {
                if (prevPlat in setOf("TWITCH", "KICK") && settings.targetBitrateKbps <= 8000) {
                    KeystoreVault.applyPlatformAndVoiceAwareTierPreset(settings.copy(platformPreset = "YOUTUBE"), DeviceTier.fromId(settings.deviceTier), scanSummary)
                } else {
                    val hevcOk = scanSummary.hevcHardware != null
                    settings.copy(platformPreset = "YOUTUBE", codec = if (hevcOk && !KeystoreVault.isSingleEncodeSimulcast(settings)) "HEVC" else settings.codec)
                }
            }
            else -> settings.copy(platformPreset = "CUSTOM")
        }
        updateSetting(updated, requiresRestartIfLive = true)
    }

    private fun toggleSimulcastSplitMode() {
        val nextSplit = !settings.simulcastSplitEncode
        val splitSupported = scanSummary.selectCompanionEncoder(primaryCodec = settings.codec, requireH264Only = true) != null
        if (nextSplit && !splitSupported) {
            Toast.makeText(this, "Dual-Encode Split requires 8GB+ RAM and 2+ concurrent H.264 encoder instances.", Toast.LENGTH_LONG).show()
            return
        }
        updateSetting(settings.copy(simulcastSplitEncode = nextSplit), requiresRestartIfLive = true)
    }

    private fun toggleSimulcastTarget(isTwitch: Boolean) {
        val updated = KeystoreVault.enforcePlatformLimits(
            settings.copy(
                simulcastTwitchEnabled = if (isTwitch) !settings.simulcastTwitchEnabled else settings.simulcastTwitchEnabled,
                simulcastKickEnabled = if (!isTwitch) !settings.simulcastKickEnabled else settings.simulcastKickEnabled
            )
        ).first
        updateSetting(updated, requiresRestartIfLive = true)
    }

    private fun toggleDualFormatCompanion() {
        if (settings.isVertical) {
            Toast.makeText(this, "Dual-Format Companion requires 16:9 Landscape as your Primary format.", Toast.LENGTH_LONG).show()
            if (settings.dualFormatCompanionEnabled) updateSetting(settings.copy(dualFormatCompanionEnabled = false), requiresRestartIfLive = true)
            return
        }
        val nextState = !settings.dualFormatCompanionEnabled
        if (nextState) {
            if (!scanSummary.supportsDualFormatCompanion(primaryCodec = settings.codec)) {
                Toast.makeText(this, "Dual-Format Companion requires 2+ concurrent hardware encoder instances.", Toast.LENGTH_LONG).show()
                return
            }
            if (!KeystoreVault.hasDistinctCompanionShortsKey(this)) {
                Toast.makeText(this, "Paste a separate Stream Key into Slot #2 (9:16 Shorts Key) first!", Toast.LENGTH_LONG).show()
            }
        }
        updateSetting(settings.copy(dualFormatCompanionEnabled = nextState), requiresRestartIfLive = true)
    }

    private fun cycleMicInputDevice() {
        micOptions = CodecCapabilityProbe.listAvailableMicInputs(this)
        if (micOptions.isEmpty()) return
        val curIdx = micOptions.indexOfFirst { it.deviceId == settings.micDeviceId }
        updateSetting(settings.copy(micDeviceId = micOptions[(curIdx + 1) % micOptions.size].deviceId))
    }

    private fun copyPresetToClipboard() {
        DashboardDialogs.copyPlainTextToClipboard(this, "SolStream Ultra Preset", KeystoreVault.exportPresetJson(settings))
        Toast.makeText(this, "Settings Preset copied! (Stream Keys are NEVER included — safe to share!)", Toast.LENGTH_LONG).show()
    }

    private fun importPresetFromClipboard() {
        val raw = DashboardSettingsHelper.readClipboardTextSafely(this)
        if (raw.isNullOrBlank()) {
            Toast.makeText(this, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        val imported = KeystoreVault.importPresetJson(raw, settings)
        if (imported != null) {
            val (clamped, wasAdapted) = KeystoreVault.clampImportedSettingsToHardware(imported, scanSummary)
            activeStudioProfileSlot = -1
            updateSetting(clamped, requiresRestartIfLive = true)
            Toast.makeText(this, if (wasAdapted) "Preset imported & adapted to your hardware!" else "Preset imported!", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "Clipboard does not contain a valid SolStream Preset JSON.", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveVaultInputs(
        showToast: Boolean,
        autoEnableShortsIfNewlyAdded: Boolean = true,
        refreshUi: Boolean = true
    ): Boolean {
        if (!::etRtmpsUrl.isInitialized || !::etStreamKey.isInitialized) return false
        val normalizedUrl = KeystoreVault.normalizeIngestUrl(etRtmpsUrl.text?.toString() ?: KeystoreVault.DEFAULT_YOUTUBE_RTMPS)
        if (etRtmpsUrl.text?.toString() != normalizedUrl) etRtmpsUrl.setText(normalizedUrl)

        var allSavedOk = true
        var autoEnabledShortsSlot = false
        var cleanKey = ""
        var cleanShortsKey = ""
        var updatedSettings = settings
        var settingsChanged = false

        // Strictly never overwrite encrypted Keystore secrets from locked or unpopulated EditTexts
        if (shouldPersistVaultKeyFields(isVaultUiLocked(), vaultFieldsPopulated)) {
            cleanKey = KeystoreVault.sanitizeStreamKeyInput(etStreamKey.text?.toString() ?: "")
            val prevShortsKey = KeystoreVault.getShortsStreamKey(this)
            cleanShortsKey = KeystoreVault.sanitizeStreamKeyInput(etShortsKey.text?.toString() ?: "")
            val okPrimary = KeystoreVault.saveEndpointAndKey(this, normalizedUrl, cleanKey)
            val okShorts = KeystoreVault.saveShortsStreamKey(this, cleanShortsKey)
            val okTwitch = KeystoreVault.saveTwitchUrlAndKey(
                this,
                etTwitchUrl.text?.toString() ?: KeystoreVault.DEFAULT_TWITCH_RTMPS,
                etTwitchKey.text?.toString() ?: ""
            )
            val okKick = KeystoreVault.saveKickUrlAndKey(
                this,
                etKickUrl.text?.toString() ?: KeystoreVault.DEFAULT_KICK_RTMPS,
                etKickKey.text?.toString() ?: ""
            )
            allSavedOk = okPrimary && okShorts && okTwitch && okKick

            val shouldAutoEnableShorts = autoEnableShortsIfNewlyAdded &&
                okShorts &&
                cleanShortsKey.isNotEmpty() &&
                !updatedSettings.useShortsKeySlot &&
                (prevShortsKey.isEmpty() || cleanKey.isEmpty())
            if (shouldAutoEnableShorts) {
                updatedSettings = updatedSettings.copy(useShortsKeySlot = true)
                settingsChanged = true
                autoEnabledShortsSlot = true
            }
        } else {
            // Preserve existing encrypted primary key while updating only the non-secret Ingest URL
            val existingKey = KeystoreVault.getStreamKey(this)
            KeystoreVault.saveEndpointAndKey(this, normalizedUrl, existingKey)
        }

        if (::etBannerText.isInitialized) {
            val bannerTxt = etBannerText.text?.toString()?.trim()?.take(80) ?: ""
            if (bannerTxt != updatedSettings.liveBannerText) {
                updatedSettings = updatedSettings.copy(liveBannerText = bannerTxt)
                settingsChanged = true
                SolSceneAssetStore.bumpRevision()
            }
        }
        if (::etQrOverlayText.isInitialized) {
            val qrTxt = etQrOverlayText.text?.toString()?.trim()?.take(KeystoreVault.MAX_QR_OVERLAY_CHARS) ?: ""
            if (qrTxt != updatedSettings.qrOverlayText) {
                val keepQrOn = updatedSettings.qrOverlayEnabled && qrTxt.isNotEmpty() &&
                    qrTxt.toByteArray(StandardCharsets.UTF_8).size <= SolHudAndQrRenderer.MAX_QR_UTF8_BYTES
                updatedSettings = updatedSettings.copy(qrOverlayText = qrTxt, qrOverlayEnabled = keepQrOn)
                settingsChanged = true
            }
        }
        if (settingsChanged) {
            settings = KeystoreVault.enforcePlatformLimits(updatedSettings).first
            KeystoreVault.saveSettings(this, settings)
            if (SolStreamService.isBroadcastLive) SolStreamService.instance?.applyDashboardSettingsLive(settings)
        }
        if (refreshUi) refreshAllUi()

        if (!allSavedOk) {
            if (showToast) Toast.makeText(this, "Warning: Android Keystore encryption failed!", Toast.LENGTH_LONG).show()
            return false
        }
        if (showToast) {
            val msg = when {
                autoEnabledShortsSlot -> "Saved! Slot #2 Shorts Key auto-enabled for 9:16 Vertical streams."
                cleanKey.isEmpty() && cleanShortsKey.isNotEmpty() && !isVaultUiLocked() ->
                    "Slot #2 Shorts Key encrypted & saved in Android Hardware Keystore!"
                cleanKey.isEmpty() && !isVaultUiLocked() -> "Ingest URL saved (Primary Key box is empty)."
                else -> "All Stream Keys encrypted in Android Hardware Keystore!"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun clearStreamKeyInput() {
        etStreamKey.setText("")
        KeystoreVault.clearStreamKey(this)
        refreshAllUi()
        Toast.makeText(this, "Primary Stream Key cleared.", Toast.LENGTH_SHORT).show()
    }

    private fun pasteStreamKeyFromClipboard() {
        val rawClip = DashboardSettingsHelper.readClipboardTextSafely(this)
        if (rawClip.isNullOrEmpty()) {
            Toast.makeText(this, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        if (KeystoreVault.isLikelyRtmpUrl(rawClip)) {
            etRtmpsUrl.setText(KeystoreVault.normalizeIngestUrl(rawClip))
            etRtmpsUrl.setSelection(etRtmpsUrl.text?.length ?: 0)
            saveVaultInputs(showToast = false)
            Toast.makeText(this, "Detected Server URL — pasted into Ingest URL box! Now copy your Stream Key.", Toast.LENGTH_LONG).show()
            return
        }
        etStreamKey.setText(KeystoreVault.sanitizeStreamKeyInput(rawClip))
        etStreamKey.setSelection(etStreamKey.text?.length ?: 0)
        saveVaultInputs(showToast = true)
    }

    private fun showPlayStoreCompliantAccessibilityDisclosure(allowSkipToStream: Boolean) {
        if (isAccessibilityServiceEnabled()) {
            DashboardSettingsHelper.openAccessibilitySettingsDirect(this, alreadyEnabled = true)
            return
        }
        DashboardDialogs.showAccessibilityDisclosureDialog(
            activity = this,
            allowSkipToStream = allowSkipToStream,
            onAcceptOpenSettings = { DashboardSettingsHelper.openAccessibilitySettingsDirect(this, alreadyEnabled = false) },
            onOpenAppInfoRestricted = { openAppInfoForSetup() },
            onSkipToStream = { requestScreenCaptureAndGoLive() }
        )
    }

    private fun openAppInfoForSetup() {
        Toast.makeText(this, "Opening App Info — check Battery (Unrestricted) and Permissions here.", Toast.LENGTH_LONG).show()
        DashboardSettingsHelper.openAppInfoSettings(this)
    }

    private fun onGoLiveClicked() {
        if (SolStreamService.isBroadcastLive) {
            val now = SystemClock.uptimeMillis()
            if (now - lastDashboardStopTapMs < 2500L) {
                lastDashboardStopTapMs = 0L
                uiHandler.removeCallbacks(dashboardStopResetRunnable)
                val liveSvc = SolStreamService.instance
                if (liveSvc != null) liveSvc.stopLiveBroadcast("Stopped from dashboard")
                else startService(Intent(this, SolStreamService::class.java).apply { action = SolStreamService.ACTION_STOP_STREAM })
            } else {
                lastDashboardStopTapMs = now
                btnGoLive.text = "⚠️ TAP AGAIN WITHIN 2.5s TO STOP LIVE STREAM"
                Toast.makeText(this, "Tap STOP again to end your live broadcast.", Toast.LENGTH_SHORT).show()
                uiHandler.removeCallbacks(dashboardStopResetRunnable)
                uiHandler.postDelayed(dashboardStopResetRunnable, 2500L)
            }
            return
        }

        if (!saveVaultInputs(showToast = false)) {
            Toast.makeText(this, "Warning: Android Keystore could not save your Stream Key.", Toast.LENGTH_LONG).show()
            return
        }
        val (enforced, wasClamped) = KeystoreVault.enforcePlatformLimits(settings)
        if (wasClamped) {
            settings = enforced
            KeystoreVault.saveSettings(this, enforced)
            refreshAllUi()
        }
        val savedPrimaryKey = KeystoreVault.getStreamKey(this)
        val savedShortsKey = KeystoreVault.getShortsStreamKey(this)
        if (settings.isVertical && !settings.useShortsKeySlot && savedPrimaryKey.isBlank() && savedShortsKey.isNotBlank()) {
            settings = settings.copy(useShortsKeySlot = true)
            KeystoreVault.saveSettings(this, settings)
            refreshAllUi()
        }
        if (KeystoreVault.buildActivePrimaryEndpoint(this, settings).isNullOrBlank()) {
            val msg = if (!settings.isVertical && savedShortsKey.isNotBlank()) {
                "Primary Stream Key is empty (Slot #2 Shorts Key is used in 9:16 Vertical Shorts mode)."
            } else {
                "Please paste or type your Stream Key first!"
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }
        if (!settings.isVertical && settings.dualFormatCompanionEnabled && !KeystoreVault.hasDistinctCompanionShortsKey(this)) {
            Toast.makeText(this, "Dual-Format 9:16 Companion needs a separate 2nd Stream Key in Slot #2!", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestRuntimePermissions()
            Toast.makeText(this, "Grant Microphone permission first, then tap GO LIVE.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 || settings.gameGainPercent == 0) {
                Toast.makeText(this, "Heads up: Phone Media Volume or Game Mix is at 0% (game audio will be silent!).", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
        }

        SolStreamService.cancelReconnectPromptIfVisible(this)
        if (!isAccessibilityServiceEnabled()) {
            showPlayStoreCompliantAccessibilityDisclosure(allowSkipToStream = true)
            return
        }
        requestScreenCaptureAndGoLive()
    }

    private fun launchScreenCapturePromptSafely() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            CodecCapabilityProbe.isBroadcastStartingOrLive = false
            Toast.makeText(this, "Could not open screen capture prompt (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestScreenCaptureAndGoLive() {
        CodecCapabilityProbe.isBroadcastStartingOrLive = true
        if (CodecCapabilityProbe.isHardwareProbeCurrentlyRunning()) {
            if (!goLiveWaitBusy.compareAndSet(false, true)) return
            Toast.makeText(this, "Finishing hardware encoder check—launching stream...", Toast.LENGTH_SHORT).show()
            Thread({
                try {
                    var waitedMs = 0
                    while (CodecCapabilityProbe.isHardwareProbeCurrentlyRunning() && waitedMs < 5000) {
                        try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                        waitedMs += 50
                    }
                } finally {
                    runOnUiThread {
                        goLiveWaitBusy.set(false)
                        if (!isFinishing && !isDestroyed && !SolStreamService.isBroadcastLive) launchScreenCapturePromptSafely()
                        else CodecCapabilityProbe.isBroadcastStartingOrLive = false
                    }
                }
            }, "SolWaitProbeBeforeLive").start()
            return
        }
        if (goLiveWaitBusy.get()) return
        launchScreenCapturePromptSafely()
    }

    private fun runTenSecMicCalibration() {
        if (SolStreamService.isBroadcastLive || CodecCapabilityProbe.isBroadcastStartingOrLive) {
            Toast.makeText(this, "Mic is already live on stream!", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestRuntimePermissions()
            return
        }
        if (!micTestBusy.compareAndSet(false, true)) {
            Toast.makeText(this, "10s calibration is already running...", Toast.LENGTH_SHORT).show()
            return
        }
        tvMicTestStatus.text = "Starting 10-second Studio Voice Calibration..."
        SolDualAudioEngine.recordGuidedTenSecondMicTest(
            context = this,
            settings = settings,
            onProgress = { msg -> runOnUiThread { if (!isFinishing && !isDestroyed) tvMicTestStatus.text = msg } },
            onComplete = { _, summary, _ ->
                micTestBusy.set(false)
                runOnUiThread { if (!isFinishing && !isDestroyed) tvMicTestStatus.text = summary }
            }
        )
    }

    private fun playMicTestSample() {
        if (SolStreamService.isBroadcastLive) {
            Toast.makeText(this, "Stop live stream before playing test sample.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!micTestBusy.compareAndSet(false, true)) {
            Toast.makeText(this, "Audio test busy...", Toast.LENGTH_SHORT).show()
            return
        }
        tvMicTestStatus.text = "Playing recorded 10s studio sample..."
        SolDualAudioEngine.playRecordedMicTest(this) { msg ->
            micTestBusy.set(false)
            runOnUiThread { if (!isFinishing && !isDestroyed) tvMicTestStatus.text = msg }
        }
    }

    private fun toggleCompetitorBenchmark() {
        if (SolStreamService.isBroadcastLive) {
            Toast.makeText(this, "Stop SolStream live broadcast before benchmarking another app.", Toast.LENGTH_SHORT).show()
            return
        }
        if (SolStreamService.isBenchmarkRunning) {
            val liveSvc = SolStreamService.instance
            if (liveSvc != null) liveSvc.stopLiveBroadcast("Stopped benchmark from dashboard")
            else startService(Intent(this, SolStreamService::class.java).apply { action = SolStreamService.ACTION_STOP_STREAM })
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestRuntimePermissions()
            Toast.makeText(this, "Grant Microphone permission first to start SolBench™.", Toast.LENGTH_LONG).show()
            return
        }

        val modes = arrayOf(
            "Passive Profiler (Thermal + Watts + RAM • Zero Capture)",
            "Pro FPS Profiler (64×64 Zero-GL True FPS + 1% Low + Watts)"
        )
        AlertDialog.Builder(this)
            .setTitle("SolBench™ Competitor / App Profiler")
            .setItems(modes) { _, which ->
                benchmarkTargetAppName = if (which == 1) "Pro FPS App" else "Other Streaming App"
                DiagnosticsLogger.log("BENCH_TARGET", "Selected ${modes[which]} for SolBench™ comparison.")
                if (which == 1) {
                    try {
                        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        benchmarkProjectionLauncher.launch(mpm.createScreenCaptureIntent())
                    } catch (_: Exception) {
                        startBenchmarkService(Activity.RESULT_CANCELED, null)
                    }
                } else {
                    startBenchmarkService(Activity.RESULT_CANCELED, null)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startBenchmarkService(resultCode: Int, resultData: Intent?) {
        try {
            val svcIntent = Intent(this, SolStreamService::class.java).apply {
                action = SolStreamService.ACTION_START_BENCHMARK
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    putExtra(SolStreamService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(SolStreamService.EXTRA_RESULT_DATA, resultData)
                }
            }
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start SolBench™ (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
        }
        refreshAllUi()
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (SolStreamService.isAccessibilityEnabled(this)) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains("$packageName/${SolStreamService::class.java.name}") ||
            enabled.contains("$packageName/.SolStreamService")
    }

    private fun dp(v: Int): Int = DashboardUiKit.dp(this, v)

    companion object {
        internal fun shouldTrimHiddenDashboardUi(trimLevel: Int): Boolean =
            trimLevel >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

        internal fun shouldLoadVaultFieldsFromKeystore(
            isVaultLocked: Boolean,
            fieldsAlreadyPopulated: Boolean,
            primaryFieldEnabled: Boolean
        ): Boolean = !isVaultLocked && (!fieldsAlreadyPopulated || !primaryFieldEnabled)

        internal fun shouldPersistVaultKeyFields(
            isVaultLocked: Boolean,
            fieldsAlreadyPopulated: Boolean
        ): Boolean = !isVaultLocked && fieldsAlreadyPopulated

        internal fun formatCinemaGradeButtonLabel(mode: String): String = when (KeystoreVault.sanitizeCinemaGradeMode(mode)) {
            "SOL_CINEMA" -> "Cinema: Sol Cinema"
            "BLOCKBUSTER" -> "Cinema: RRR Blockbuster"
            "ANIME_KANTI" -> "Cinema: Anime Kanti"
            "APSARA_GLOW" -> "Cinema: Apsara Glow"
            "ESPORTS" -> "Cinema: Esports Clarity"
            else -> "Cinema Grade: OFF"
        }

        internal fun formatColorTempButtonLabel(temp: String): String = when (KeystoreVault.sanitizeColorTempFilter(temp)) {
            "ICY" -> "Temp: ICY (7500K)"
            "COOL" -> "Temp: COOL (6800K)"
            "GOLDEN" -> "Temp: GOLDEN (5600K)"
            "WARM" -> "Temp: WARM (4800K)"
            else -> "Temp: NEUTRAL (6500K)"
        }

        internal fun formatShortsBackdropButtonLabel(mode: String): String = when (mode.trim().uppercase(Locale.US)) {
            "DARK" -> "9:16 Shorts Canvas: DARK (0% Extra GPU — Coolest)"
            "POSTER" -> "9:16 Shorts Canvas: POSTER (Static Image — Low GPU)"
            else -> "9:16 Shorts Canvas: BLUR (40% Cooler Scissor Blur)"
        }

        internal fun formatShortsScoreLoupeButtonLabel(mode: String): String = when (mode.trim().uppercase(Locale.US)) {
            "TOP_LEFT_FEED" -> "Score+Feed Loupe: Top-Left + Killfeed"
            "TOP_LEFT" -> "Score+Feed Loupe: Top-Left Score/Squad"
            "TOP_CENTER" -> "Score+Feed Loupe: Top-Center Timer"
            else -> "Score+Feed Loupe: OFF"
        }

        internal fun formatShortsMinimapLoupeButtonLabel(mode: String, suppressedByShield: Boolean = false): String {
            val base = when (mode.trim().uppercase(Locale.US)) {
                "TOP_RIGHT" -> "Minimap Loupe: Top-Right Radar"
                "TOP_LEFT" -> "Minimap Loupe: Top-Left Radar"
                else -> return "Minimap Loupe: OFF"
            }
            return if (suppressedByShield) "$base (Paused by Blur)" else base
        }
    }
}

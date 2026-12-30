/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.app.ActivityManager
import android.content.Context
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import com.solgaming.solstreamstudio.diagnostics.SolSessionReportManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.roundToInt

data class SessionEvent(
    val timestamp: String,
    val tag: String,
    val plainMessage: String,
    val technicalDetail: String = ""
)

data class BenchmarkSnapshot(
    val label: String,
    val durationMinutes: Int,
    val startBatteryTempC: Float,
    val peakBatteryTempC: Float,
    val worstThermalStatus: Int,
    val peakPssMb: Int,
    val droppedFrames: Int,
    val reconnects: Int
) {
    fun toSummaryLine(): String {
        val tempSpan = if (startBatteryTempC > 0f && peakBatteryTempC > 0f) {
            String.format(Locale.US, "%.1f°C -> Peak %.1f°C", startBatteryTempC, peakBatteryTempC)
        } else {
            "N/A"
        }
        val therm = DiagnosticsLogger.thermalStatusName(worstThermalStatus)
        return "$label (${durationMinutes}m): Start $tempSpan | Worst Thermal: $therm | App PSS: ${peakPssMb} MB | Sender Drops: $droppedFrames | Reconnects: $reconnects"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("label", label)
        put("durationMinutes", durationMinutes)
        put("startBatteryTempC", startBatteryTempC.toDouble())
        put("peakBatteryTempC", peakBatteryTempC.toDouble())
        put("worstThermalStatus", worstThermalStatus)
        put("peakPssMb", peakPssMb)
        put("droppedFrames", droppedFrames)
        put("reconnects", reconnects)
    }

    companion object {
        fun fromJson(raw: String?): BenchmarkSnapshot? {
            if (raw.isNullOrBlank()) return null
            return try {
                val j = JSONObject(raw)
                BenchmarkSnapshot(
                    label = j.optString("label", "Session"),
                    durationMinutes = j.optInt("durationMinutes", 0),
                    startBatteryTempC = j.optDouble("startBatteryTempC", 0.0).toFloat(),
                    peakBatteryTempC = j.optDouble("peakBatteryTempC", 0.0).toFloat(),
                    worstThermalStatus = j.optInt("worstThermalStatus", 0),
                    peakPssMb = j.optInt("peakPssMb", 0),
                    droppedFrames = j.optInt("droppedFrames", 0),
                    reconnects = j.optInt("reconnects", 0)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

object DiagnosticsLogger {

    const val ENGINE_VERSION = "v1.7.1"
    const val RECONNECT_FRESH_WINDOW_MS = 180_000L // 3 minutes (60s checkpoint + OS restart headroom)

    // Standard AOSP ApplicationExitInfo reason codes (pure constants for Android 10 & JVM unit test safety)
    internal const val EXIT_REASON_EXIT_SELF = 1
    internal const val EXIT_REASON_SIGNALED = 2
    internal const val EXIT_REASON_LOW_MEMORY = 3
    internal const val EXIT_REASON_CRASH = 4
    internal const val EXIT_REASON_CRASH_NATIVE = 5
    internal const val EXIT_REASON_ANR = 6
    internal const val EXIT_REASON_INITIALIZATION_FAILURE = 7
    internal const val EXIT_REASON_PERMISSION_CHANGE = 8
    internal const val EXIT_REASON_EXCESSIVE_RESOURCE_USAGE = 9
    internal const val EXIT_REASON_USER_REQUESTED = 10
    internal const val EXIT_REASON_USER_STOPPED = 11
    internal const val EXIT_REASON_DEPENDENCY_DIED = 12
    internal const val EXIT_REASON_OTHER = 13
    internal const val EXIT_REASON_FREEZER = 14
    internal const val EXIT_REASON_PACKAGE_STATE_CHANGE = 15
    internal const val EXIT_REASON_PACKAGE_UPDATED = 16
    internal const val EXIT_REASON_MEMORY_LIMITER = SolSessionReportManager.EXIT_REASON_MEMORY_LIMITER // 17
    internal const val EXIT_REASON_ANOMALY = 18

    private const val MAX_EVENTS = 160
    private const val MAX_CLIPS = 60
    private const val PREFS_BENCH = "solstream_benchmarks"
    private const val KEY_LAST_SOL_BENCH = "last_solstream_bench_json"
    private const val KEY_LAST_GLIP_BENCH = "last_glip_bench_json"
    private const val KEY_LAST_CRASH = "last_uncaught_exception"
    private const val KEY_SAVED_CLIPS_JSON = "saved_stream_clips_json"

    // Legacy SharedPreferences checkpoint keys (read-fallback & cleanup only; writes atomically via SolSessionReportManager)
    private const val KEY_LIVE_CHECKPOINT_ACTIVE = "live_checkpoint_active"
    private const val KEY_LIVE_CHECKPOINT_REPORT = "live_checkpoint_report_text"
    private const val KEY_LIVE_CHECKPOINT_LABEL = "live_checkpoint_label"
    private const val KEY_LIVE_CHECKPOINT_SAVED_MS = "live_checkpoint_saved_ms"

    private val events = ArrayDeque<SessionEvent>(MAX_EVENTS)
    private val clipHighlights = ArrayList<String>(MAX_CLIPS)
    private val timeFmtLock = Any()
    private val timeFmt = SimpleDateFormat("hh:mm:ss a", Locale.US)

    private val secretUrlRegex = Regex("(rtmps?://[^/\\s]+/[^/\\s]+/)([^\\s?\"']+)", RegexOption.IGNORE_CASE)
    private val queryKeyRegex = Regex("(stream_?key=|key=|token=|auth=)([^&\\s\"']+)", RegexOption.IGNORE_CASE)

    @Volatile private var crashHandlerInstalled = false
    @Volatile private var lastPssSampleRealtimeMs: Long = 0L
    @Volatile private var lastAiClutchRealtimeMs: Long = 0L
    @Volatile private var finalMicStatusSnapshot: String = ""

    @Volatile private var cachedSocThermalZones: IntArray = IntArray(0)
    @Volatile private var socThermalZonesProbed: Boolean = false
    @Volatile private var lastSocTempPollRealtimeMs: Long = 0L
    @Volatile private var lastSocTempValueC: Float = -1f

    @Volatile var sessionStartMs: Long = 0L
    @Volatile var sessionEndMs: Long = 0L
    @Volatile var isSessionFinalized: Boolean = false
    @Volatile var activeSessionModeLabel: String = "Live Broadcast"
    @Volatile var activePipelineDesc: String = "Idle (Not Streaming)"
    @Volatile var activeAudioDspDesc: String = "SolLuxe™ 3.2 Pure 32-Bit Float + Native C RNNoise"
    @Volatile var activeSimulcastDesc: String = "Primary Only"
    @Volatile var activeOverlaysDesc: String = "None"
    @Volatile var startTempC: Float = 0f
    @Volatile var peakTempC: Float = 0f
    @Volatile var peakSocTempC: Float = -1f
    @Volatile var worstThermalState: Int = 0
    @Volatile var lastThermalHeadroom: Float = -1f
    @Volatile var peakThermalHeadroom: Float = -1f

    @Volatile var lastBatteryPercent: Int = 100
    @Volatile var startPowerSourceLabel: String = "Battery"
    @Volatile var lastPowerSourceLabel: String = "Battery"
    @Volatile private var bypassPowerTicksCount: Long = 0L
    @Volatile private var totalPowerTicksCount: Long = 0L
    @Volatile var peakTotalPssMb: Int = 0
    @Volatile var lastJavaHeapMb: Int = 0
    @Volatile var lastNativeHeapMb: Int = 0

    // Latched GL Render / Audio DSP / HAL-Shift compute telemetry (survives post-stop pipeline teardown)
    @Volatile var lastSessionAvgGlMs: Float = 0f
    @Volatile var lastSessionPeakGlMs: Float = 0f
    @Volatile var lastSessionAvgAudioMixMs: Float = 0f
    @Volatile var lastSessionPeakAudioMixMs: Float = 0f
    @Volatile var lastMicHalShiftCount: Int = 0

    @Volatile var droppedVideoFrames: Int = 0
    @Volatile var droppedAudioFrames: Int = 0
    @Volatile var reconnectAttempts: Int = 0
    @Volatile var lastBitrateKbps: Int = 0
    @Volatile private var bitrateSamplesSumKbps: Long = 0L
    @Volatile private var bitrateSamplesCount: Long = 0L
    @Volatile var lastEncodedFps: Int = 0
    @Volatile private var fpsSamplesSum: Long = 0L
    @Volatile private var fpsSamplesCount: Long = 0L
    @Volatile var lastOnePercentLowFps: Int = -1
    @Volatile var lastPowerWatts: Float = -1f
    @Volatile private var powerWattsSum: Double = 0.0
    @Volatile private var powerWattsCount: Long = 0L
    @Volatile var freshCaptureFps: Int = 0
    @Volatile var repeatedFramesCount: Long = 0L
    @Volatile var lastAverageQp: Int = -1
    @Volatile var lastQueueBytes: Long = 0L
    @Volatile var lastQueueFrames: Int = 0
    @Volatile var lastQueueCapacity: Int = 60
    @Volatile var lastSendLatencyMs: Long = 0L
    @Volatile var lastRttMs: Long = -1L
    @Volatile var lastRttSourceLabel: String = ""
    @Volatile var avDriftMs: Long = 0L
    @Volatile var micStatusLabel: String = "Ready"
    @Volatile var lastActiveAudioPolicySnapshot: String = ""

    internal fun formatWallClock12Hour(timeMs: Long, timeZone: TimeZone? = null): String {
        if (timeZone != null) {
            val fmt = SimpleDateFormat("hh:mm:ss a", Locale.US)
            fmt.timeZone = timeZone
            return fmt.format(Date(timeMs))
        }
        synchronized(timeFmtLock) {
            timeFmt.timeZone = TimeZone.getDefault()
            return timeFmt.format(Date(timeMs))
        }
    }

    private fun formatWallClockNow(): String = formatWallClock12Hour(System.currentTimeMillis())

    private fun formatTempOrNa(tempC: Float): String {
        return if (tempC > 0f) String.format(Locale.US, "%.1f°C", tempC) else "N/A"
    }

    internal fun shouldSampleHealthOnReport(isLive: Boolean): Boolean {
        return isLive || sessionStartMs == 0L || !isSessionFinalized
    }

    internal fun resolveBenchmarkSectionHeader(hasCompetitorBenchmark: Boolean): String {
        return if (hasCompetitorBenchmark) {
            "--- COMPETITOR vs. SOLSTREAM BENCHMARK COMPARISON ---"
        } else {
            "--- PREVIOUS SOLSTREAM SESSION BENCHMARK ---"
        }
    }

    /**
     * Suppresses misleading low trickle-charge Watt averages when Bypass Charging (USB-PD)
     * dominated the session (>=50% of health polls or sparse <3 battery samples ending in Bypass).
     */
    internal fun resolveEffectiveReportPowerWatts(
        avgPowerWatts: Float,
        bypassTicks: Long,
        totalTicks: Long,
        powerWattsSampleCount: Long,
        lastPowerLabel: String
    ): Float {
        if (!avgPowerWatts.isFinite() || avgPowerWatts <= 0.1f) return -1f
        val bypassDominated = totalTicks > 0L && (bypassTicks * 2L >= totalTicks)
        val sparseBypassTransition = lastPowerLabel.contains("Bypass", ignoreCase = true) && powerWattsSampleCount < 3L
        return if (bypassDominated || sparseBypassTransition) -1f else avgPowerWatts
    }

    internal fun isCheckpointFreshForReconnect(
        savedMs: Long,
        nowMs: Long,
        maxAgeMs: Long = RECONNECT_FRESH_WINDOW_MS
    ): Boolean {
        if (savedMs <= 0L || maxAgeMs <= 0L) return false
        val ageMs = nowMs - savedMs
        return ageMs in -15_000L..maxAgeMs
    }

    /**
     * Translates an Android 11–18 ApplicationExitInfo record into a plain-English diagnostic verdict
     * including Android 17 QPR2 / 18 REASON_MEMORY_LIMITER (17) and One UI 9 <100 MB RSS LMKD analysis.
     */
    internal fun formatApplicationExitSummary(
        reason: Int,
        status: Int,
        pssKb: Long,
        rssKb: Long,
        description: String?,
        timestampMs: Long,
        timeZone: TimeZone? = null
    ): String {
        val reasonText = when (reason) {
            EXIT_REASON_LOW_MEMORY ->
                "Killed by Android Low Memory Killer (LMKD) — Game + OS filled device RAM"
            EXIT_REASON_MEMORY_LIMITER ->
                "Killed by Android 17/18 Memory Limiter (REASON_MEMORY_LIMITER — per-process RAM cap exceeded)"
            EXIT_REASON_SIGNALED -> {
                if (status == 9) {
                    "Terminated by OS kernel signal SIGKILL (9) — Memory (LMKD) or OEM thermal/battery reaper"
                } else {
                    "Terminated by OS signal ($status)"
                }
            }
            EXIT_REASON_CRASH_NATIVE ->
                "Native C / GPU driver crash (status=$status)"
            EXIT_REASON_CRASH ->
                "Unhandled Java/Kotlin exception crash"
            EXIT_REASON_ANR ->
                "Main thread timeout (ANR)"
            EXIT_REASON_EXCESSIVE_RESOURCE_USAGE ->
                "Killed by OS for excessive CPU/thermal resource usage"
            EXIT_REASON_USER_REQUESTED ->
                "Closed by user (swiped from Recents or Force Stopped)"
            EXIT_REASON_USER_STOPPED ->
                "Stopped because Android user profile stopped"
            EXIT_REASON_FREEZER ->
                "Killed while frozen by Android Cached App Freezer"
            EXIT_REASON_PERMISSION_CHANGE ->
                "Restarted after runtime permission change"
            EXIT_REASON_PACKAGE_STATE_CHANGE, EXIT_REASON_PACKAGE_UPDATED ->
                "Stopped due to app update or package state change"
            EXIT_REASON_DEPENDENCY_DIED ->
                "Stopped because a system dependency process died"
            EXIT_REASON_EXIT_SELF ->
                "Process exited normally (status=$status)"
            EXIT_REASON_ANOMALY ->
                "Terminated by Android OS resource anomaly monitor (REASON_ANOMALY)"
            EXIT_REASON_OTHER -> {
                if (description?.contains("memorylimiter", ignoreCase = true) == true) {
                    "Killed by Android 17 Memory Limiter (AnonSwap / device RAM limit exceeded)"
                } else {
                    "Killed by Android / OEM background manager (REASON_OTHER)"
                }
            }
            else -> {
                if (description?.contains("memorylimiter", ignoreCase = true) == true) {
                    "Killed by Android 17 Memory Limiter (AnonSwap / device RAM limit exceeded)"
                } else {
                    "OS Exit Reason #$reason (status=$status)"
                }
            }
        }
        val memParts = mutableListOf<String>()
        if (pssKb > 0L) memParts.add("PSS ${pssKb / 1024L} MB")
        if (rssKb > 0L) memParts.add("RSS ${rssKb / 1024L} MB")
        val memStr = if (memParts.isNotEmpty()) " | At Exit: ${memParts.joinToString(", ")}" else ""
        val cleanDesc = redactSecrets(description?.trim().orEmpty()).take(120)
        val descStr = if (cleanDesc.isNotEmpty()) " | OS Detail: $cleanDesc" else ""
        val timeStr = if (timestampMs > 0L) " at ${formatWallClock12Hour(timestampMs, timeZone)}" else ""
        val smartHint = if (reason == EXIT_REASON_LOW_MEMORY || reason == EXIT_REASON_MEMORY_LIMITER) {
            SolSessionReportManager.buildLowFootprintLmkdHint(reason, rssKb, description)
        } else {
            ""
        }
        return "$reasonText$timeStr$memStr$descStr$smartHint"
    }

    internal fun formatShortKillReasonBannerHint(
        reason: Int,
        status: Int,
        description: String?
    ): String {
        val descLow = description?.lowercase(Locale.US).orEmpty()
        return when {
            reason == EXIT_REASON_MEMORY_LIMITER || descLow.contains("memorylimiter") -> "Android 17 RAM Limit"
            reason == EXIT_REASON_LOW_MEMORY || descLow.contains("lmk") -> "Low RAM (LMKD)"
            reason == EXIT_REASON_SIGNALED && status == 9 -> "OS SIGKILL / RAM"
            reason == EXIT_REASON_EXCESSIVE_RESOURCE_USAGE || descLow.contains("therm") -> "Thermal / CPU Limit"
            reason == EXIT_REASON_ANOMALY -> "OS Resource Limit"
            reason == EXIT_REASON_CRASH_NATIVE -> "GPU / Native Crash"
            reason == EXIT_REASON_ANR -> "App Timeout (ANR)"
            reason == EXIT_REASON_CRASH -> "App Crash"
            reason == EXIT_REASON_FREEZER -> "OS App Freezer"
            reason == EXIT_REASON_OTHER -> "OEM Reaper"
            else -> "OS Closed App"
        }
    }

    fun readLastOsKillDiagnosis(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val appCtx = context.applicationContext ?: context
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val reasons = am.getHistoricalProcessExitReasons(appCtx.packageName, 0, 5)
            val exit = reasons.firstOrNull() ?: return null
            formatApplicationExitSummary(
                reason = exit.reason,
                status = exit.status,
                pssKb = exit.pss,
                rssKb = exit.rss,
                description = exit.description,
                timestampMs = exit.timestamp
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun readShortOsKillBannerHint(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val appCtx = context.applicationContext ?: context
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val exit = am.getHistoricalProcessExitReasons(appCtx.packageName, 0, 3).firstOrNull() ?: return null
            formatShortKillReasonBannerHint(exit.reason, exit.status, exit.description)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun isVerifiedSocThermalZoneType(rawType: String): Boolean {
        val t = rawType.trim().lowercase(Locale.US)
        if (t.isEmpty()) return false
        val excluded = listOf("batt", "battery", "usb", "chg", "charger", "skin", "quiet", "pa_therm", "xo_therm", "pmic", "flash", "camera")
        if (excluded.any { t.contains(it) }) return false
        val socMarkers = listOf("cpu", "soc", "gpu", "g3d", "big", "little", "mid", "prime", "cluster", "tsens", "ap_", "exynos", "mtktscpu")
        return socMarkers.any { t.contains(it) }
    }

    internal fun parseThermalZoneTempC(rawValue: Long): Float {
        val degC = when {
            rawValue >= 10_000L -> rawValue / 1000.0f
            rawValue in 200L..1150L -> rawValue / 10.0f
            else -> rawValue.toFloat()
        }
        return if (degC in 20.0f..115.0f) degC else -1f
    }

    @Synchronized
    internal fun resetSessionLifecycleForTests() {
        sessionStartMs = 0L
        sessionEndMs = 0L
        isSessionFinalized = false
        activeSessionModeLabel = "Live Broadcast"
        activeOverlaysDesc = "None"
        startTempC = 0f
        peakTempC = 0f
        worstThermalState = 0
        lastThermalHeadroom = -1f
        peakThermalHeadroom = -1f
        startPowerSourceLabel = "Battery"
        lastPowerSourceLabel = "Battery"
        bypassPowerTicksCount = 0L
        totalPowerTicksCount = 0L
        peakTotalPssMb = 0
        lastSessionAvgGlMs = 0f
        lastSessionPeakGlMs = 0f
        lastSessionAvgAudioMixMs = 0f
        lastSessionPeakAudioMixMs = 0f
        lastMicHalShiftCount = 0
        lastActiveAudioPolicySnapshot = ""
        droppedVideoFrames = 0
        droppedAudioFrames = 0
        reconnectAttempts = 0
        lastBitrateKbps = 0
        bitrateSamplesSumKbps = 0L
        bitrateSamplesCount = 0L
        lastEncodedFps = 0
        fpsSamplesSum = 0L
        fpsSamplesCount = 0L
        lastOnePercentLowFps = -1
        lastPowerWatts = -1f
        powerWattsSum = 0.0
        powerWattsCount = 0L
        lastRttMs = -1L
        lastRttSourceLabel = ""
        events.clear()
        clipHighlights.clear()
    }

    fun installPrivacySafeCrashHandler(context: Context) {
        if (crashHandlerInstalled) return
        synchronized(this) {
            if (crashHandlerInstalled) return
            val appCtx = context.applicationContext ?: context
            loadPersistedClipsIfEmpty(appCtx)
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val safeMsg = redactSecrets(throwable.message ?: "no message")
                    val topFrame = throwable.stackTrace.firstOrNull()?.let {
                        "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                    } ?: "unknown"
                    val summary = "${formatWallClockNow()} [${thread.name}] ${throwable.javaClass.simpleName}: $safeMsg (@ $topFrame)"
                    appCtx.getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_CRASH, summary.take(280))
                        .commit()
                } catch (_: Throwable) {
                }
                previousHandler?.uncaughtException(thread, throwable)
            }
            crashHandlerInstalled = true
        }
    }

    private fun redactSecrets(input: String): String {
        if (input.isEmpty()) return input
        return input
            .replace(secretUrlRegex, "$1[REDACTED_KEY]")
            .replace(queryKeyRegex, "$1[REDACTED]")
    }

    @Synchronized
    fun recordBitrateSample(kbps: Int) {
        lastBitrateKbps = kbps
        if (kbps > 0) {
            bitrateSamplesSumKbps += kbps.toLong()
            bitrateSamplesCount++
        }
        val fpsNow = lastEncodedFps
        if (fpsNow > 0) {
            fpsSamplesSum += fpsNow.toLong()
            fpsSamplesCount++
        }
    }

    @Synchronized
    fun recordFpsSample(fps: Int) {
        if (fps > 0) {
            lastEncodedFps = fps
            fpsSamplesSum += fps.toLong()
            fpsSamplesCount++
        }
    }

    @Synchronized
    fun getSessionAverageFps(): Int {
        return if (fpsSamplesCount > 0L) {
            (fpsSamplesSum / fpsSamplesCount).toInt()
        } else {
            lastEncodedFps
        }
    }

    @Synchronized
    fun recordPowerWattsSample(watts: Float) {
        if (watts.isFinite() && watts in 0.1f..30.0f) {
            lastPowerWatts = watts
            powerWattsSum += watts.toDouble()
            powerWattsCount++
        }
    }

    @Synchronized
    fun getSessionAveragePowerWatts(): Float {
        return if (powerWattsCount > 0L) {
            (powerWattsSum / powerWattsCount.toDouble()).toFloat()
        } else {
            lastPowerWatts
        }
    }

    @Synchronized
    fun getSessionAverageBitrateKbps(): Int {
        return if (bitrateSamplesCount > 0L) {
            (bitrateSamplesSumKbps / bitrateSamplesCount).toInt()
        } else {
            lastBitrateKbps
        }
    }

    @Synchronized
    fun lockFinalMicStatusBeforeStop() {
        val current = micStatusLabel.trim()
        if (current.isNotBlank() && !current.contains("STOPPED", ignoreCase = true)) {
            finalMicStatusSnapshot = current
        }
    }

    private fun latchEngineTimingSnapshotFromService() {
        val svc = SolStreamService.instance ?: return
        val avgGl = svc.currentSessionAvgGlMs
        val peakGl = svc.currentSessionPeakGlMs
        val avgAud = svc.currentSessionAvgAudioMixMs
        val peakAud = svc.currentSessionPeakAudioMixMs
        val shifts = svc.currentMicHalShiftCount
        if (avgGl > 0f) lastSessionAvgGlMs = avgGl
        if (peakGl > lastSessionPeakGlMs) lastSessionPeakGlMs = peakGl
        if (avgAud > 0f) lastSessionAvgAudioMixMs = avgAud
        if (peakAud > lastSessionPeakAudioMixMs) lastSessionPeakAudioMixMs = peakAud
        if (shifts > lastMicHalShiftCount) lastMicHalShiftCount = shifts
    }

    @Synchronized
    fun markClipHighlight(
        elapsedStreamSec: Long,
        label: String = "Manual ★ Highlight",
        context: Context? = null
    ): String {
        val safeSec = max(0L, elapsedStreamSec)
        val hh = safeSec / 3600L
        val mm = (safeSec % 3600L) / 60L
        val ss = safeSec % 60L
        val streamStamp = String.format(Locale.US, "%02d:%02d:%02d", hh, mm, ss)
        val wallStamp = formatWallClockNow()
        val index = clipHighlights.size + 1
        val entry = "Clip #$index — $streamStamp into stream (Clock $wallStamp) • $label"
        if (clipHighlights.size < MAX_CLIPS) {
            clipHighlights.add(entry)
        }
        context?.let { persistSavedClips(it) }
        log("CLIP_MARK", "Saved stream highlight marker #$index at $streamStamp.", label)
        return streamStamp
    }

    @Synchronized
    fun markAiClutchHighlight(
        elapsedStreamSec: Long,
        detail: String = "🤖 AI Clutch Moment (Gunfight + Voice Callout)",
        context: Context? = null
    ): String? {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastAiClutchRealtimeMs < 45_000L) return null
        lastAiClutchRealtimeMs = nowMs
        return markClipHighlight(elapsedStreamSec, detail, context)
    }

    @Synchronized
    fun getClipHighlightCount(): Int = clipHighlights.size

    @Synchronized
    fun getSavedClipsList(context: Context? = null): List<String> {
        if (clipHighlights.isEmpty() && context != null) {
            loadPersistedClipsIfEmpty(context)
        }
        return clipHighlights.toList()
    }

    @Synchronized
    fun clearSavedClips(context: Context) {
        clipHighlights.clear()
        try {
            (context.applicationContext ?: context).getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_SAVED_CLIPS_JSON)
                .apply()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun buildSavedClipsPlainEnglishSummary(context: Context): String {
        val list = getSavedClipsList(context)
        if (list.isEmpty()) {
            return "No saved clip timestamps yet.\n\n" +
                "• While streaming, tap '★ Clip' inside the Floating Pill anytime you hit a great play.\n" +
                "• Plus, SolStream's 🤖 AI Auto-Clutch Detector automatically marks intense gunfight + voice callout moments for you!"
        }
        val sb = StringBuilder()
        sb.appendLine("=== ★ SAVED STREAM CLIP TIMESTAMPS (${list.size} Total) ===")
        sb.appendLine("Open your YouTube Live VOD or video editor and jump straight to these exact stream times:")
        sb.appendLine()
        for (item in list) {
            sb.appendLine("• $item")
        }
        return sb.toString().trimEnd()
    }

    @Synchronized
    private fun persistSavedClips(context: Context) {
        try {
            val arr = JSONArray()
            for (c in clipHighlights) arr.put(c)
            (context.applicationContext ?: context).getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SAVED_CLIPS_JSON, arr.toString())
                .apply()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun loadPersistedClipsIfEmpty(context: Context) {
        if (clipHighlights.isNotEmpty()) return
        try {
            val raw = (context.applicationContext ?: context)
                .getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
                .getString(KEY_SAVED_CLIPS_JSON, null) ?: return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotBlank() && clipHighlights.size < MAX_CLIPS) {
                    clipHighlights.add(item)
                }
            }
        } catch (_: Exception) {
        }
    }

    // === ATOMIC 60-SECOND STORAGE AUTO-CHECKPOINT (SURVIVES SUDDEN OS LMKD KILLS MID-WRITE) ===

    @Synchronized
    fun saveLiveCheckpoint(context: Context, skipHealthResample: Boolean = true) {
        if (sessionStartMs <= 0L || isSessionFinalized) return
        try {
            latchEngineTimingSnapshotFromService()
            if (clipHighlights.isNotEmpty()) {
                persistSavedClips(context)
            }
            val durMin = max(1, ((System.currentTimeMillis() - sessionStartMs) / 60_000L).toInt())
            val label = "SolStream (${durMin}m • Peak ${formatTempOrNa(peakTempC)} • LIVE / INCOMPLETE)"
            val reportText = buildShareableReportInternal(
                context = context,
                isLiveCheckpoint = true,
                skipHealthResample = skipHealthResample
            )
            SolSessionReportManager.saveLiveCheckpointAtomically(
                context = context,
                label = label,
                reportText = reportText,
                savedAtMs = System.currentTimeMillis()
            )
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun clearLiveCheckpoint(context: Context) {
        SolSessionReportManager.clearLiveCheckpointAtomically(context)
        try {
            (context.applicationContext ?: context).getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_LIVE_CHECKPOINT_ACTIVE, false)
                .remove(KEY_LIVE_CHECKPOINT_LABEL)
                .remove(KEY_LIVE_CHECKPOINT_REPORT)
                .remove(KEY_LIVE_CHECKPOINT_SAVED_MS)
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun readCheckpointUnified(context: Context): SolSessionReportManager.LiveCheckpointRecord? {
        SolSessionReportManager.loadLiveCheckpointAtomically(context)?.let { return it }
        return try {
            val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_LIVE_CHECKPOINT_ACTIVE, false)) return null
            val rep = prefs.getString(KEY_LIVE_CHECKPOINT_REPORT, null)?.takeIf { it.isNotBlank() } ?: return null
            val lbl = prefs.getString(KEY_LIVE_CHECKPOINT_LABEL, null)?.takeIf { it.isNotBlank() }
                ?: "SolStream (LIVE / INCOMPLETE)"
            SolSessionReportManager.LiveCheckpointRecord(
                label = lbl,
                reportText = rep,
                savedAtMs = prefs.getLong(KEY_LIVE_CHECKPOINT_SAVED_MS, 0L)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun hasUnfinishedLiveCheckpoint(context: Context): Boolean {
        return readCheckpointUnified(context) != null
    }

    fun hasFreshUnfinishedLiveCheckpoint(
        context: Context,
        maxAgeMs: Long = RECONNECT_FRESH_WINDOW_MS
    ): Boolean {
        val cp = readCheckpointUnified(context) ?: return false
        return isCheckpointFreshForReconnect(cp.savedAtMs, System.currentTimeMillis(), maxAgeMs)
    }

    fun getRecoveredLiveCheckpointSummaryLabel(context: Context): String? {
        return readCheckpointUnified(context)?.label
    }

    fun getRecoveredLiveCheckpointReport(context: Context): String? {
        val cp = readCheckpointUnified(context) ?: return null
        val exitVerdict = readLastOsKillDiagnosis(context)
        val exitLine = if (!exitVerdict.isNullOrBlank()) {
            "OS Kill Verdict (Android ApplicationExitInfo): $exitVerdict\n"
        } else {
            ""
        }
        return "=== RECOVERED 60s LIVE CHECKPOINT (Session Ended Unexpectedly by OS) ===\n$exitLine${cp.reportText}"
    }

    @Synchronized
    fun startNewSession(
        context: Context,
        modeTitle: String,
        pipelineDesc: String,
        saveInitialCheckpoint: Boolean = true
    ) {
        events.clear()
        clipHighlights.clear()
        persistSavedClips(context)
        finalMicStatusSnapshot = ""
        lastAiClutchRealtimeMs = 0L
        lastPssSampleRealtimeMs = 0L
        sessionStartMs = System.currentTimeMillis()
        sessionEndMs = 0L
        isSessionFinalized = false
        activeSessionModeLabel = modeTitle.ifBlank { "Live Broadcast" }
        activePipelineDesc = pipelineDesc
        activeOverlaysDesc = "None"

        val liveHealth = CodecCapabilityProbe.readLiveHardwareHealth(context)
        val temp = liveHealth.batteryTempC
        startTempC = temp
        peakTempC = temp
        peakSocTempC = readOptionalSocTempC(force = true)
        worstThermalState = liveHealth.thermalStatus
        val initHr = if (liveHealth.thermalHeadroomRatio.isNaN() || liveHealth.thermalHeadroomRatio <= 0f) {
            -1f
        } else {
            liveHealth.thermalHeadroomRatio
        }
        lastThermalHeadroom = initHr
        peakThermalHeadroom = initHr
        lastBatteryPercent = readBatteryPercentage(context)
        startPowerSourceLabel = liveHealth.powerSourceLabel
        lastPowerSourceLabel = liveHealth.powerSourceLabel
        totalPowerTicksCount = 1L
        bypassPowerTicksCount = if (liveHealth.powerSourceLabel.contains("Bypass", ignoreCase = true)) 1L else 0L

        lastSessionAvgGlMs = 0f
        lastSessionPeakGlMs = 0f
        lastSessionAvgAudioMixMs = 0f
        lastSessionPeakAudioMixMs = 0f
        lastMicHalShiftCount = 0

        peakTotalPssMb = 0
        sampleMemoryFootprint(forcePssWalk = true)
        droppedVideoFrames = 0
        droppedAudioFrames = 0
        reconnectAttempts = 0
        lastBitrateKbps = 0
        bitrateSamplesSumKbps = 0L
        bitrateSamplesCount = 0L
        lastEncodedFps = 0
        fpsSamplesSum = 0L
        fpsSamplesCount = 0L
        lastOnePercentLowFps = -1
        lastPowerWatts = -1f
        powerWattsSum = 0.0
        powerWattsCount = 0L
        freshCaptureFps = 0
        repeatedFramesCount = 0L
        lastAverageQp = -1
        lastQueueBytes = 0L
        lastQueueFrames = 0
        lastQueueCapacity = 60
        lastSendLatencyMs = 0L
        lastRttMs = -1L
        lastRttSourceLabel = ""
        avDriftMs = 0L
        lastActiveAudioPolicySnapshot = ""
        captureLiveAudioPolicySnapshot(context)
        log(
            "SESSION",
            "$modeTitle started ($pipelineDesc).",
            "startTemp=${formatTempOrNa(temp)} batt=${lastBatteryPercent}% power=$startPowerSourceLabel thermal=${thermalStatusName(worstThermalState)}"
        )
        if (saveInitialCheckpoint) {
            saveLiveCheckpoint(context, skipHealthResample = true)
        }
    }

    @Synchronized
    fun updateActivePipelineAndCheckpoint(context: Context, pipelineDesc: String) {
        activePipelineDesc = pipelineDesc
        log("PIPELINE_READY", "Broadcast pipeline ready ($pipelineDesc).")
        saveLiveCheckpoint(context, skipHealthResample = true)
    }

    @Synchronized
    fun log(tag: String, plainMessage: String, technicalDetail: String = "") {
        if (events.size >= MAX_EVENTS) {
            events.removeFirst()
        }
        events.addLast(
            SessionEvent(
                timestamp = formatWallClockNow(),
                tag = tag,
                plainMessage = redactSecrets(plainMessage),
                technicalDetail = redactSecrets(technicalDetail)
            )
        )
    }

    fun captureLiveAudioPolicySnapshot(context: Context) {
        try {
            val am = (context.applicationContext ?: context).getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val configs: List<AudioRecordingConfiguration> = am.activeRecordingConfigurations
            if (configs.isNotEmpty()) {
                lastActiveAudioPolicySnapshot = configs.joinToString(" | ") { cfg ->
                    val dev = cfg.audioDevice
                    val devLabel = if (dev != null) {
                        "${dev.productName} (${audioDeviceTypeName(dev.type)})"
                    } else {
                        "Default Routing"
                    }
                    val silenced = if (cfg.isClientSilenced) "SILENCED" else "ACTIVE"
                    val fmt = cfg.format
                    "Session#${cfg.clientAudioSessionId}: $silenced via $devLabel (${fmt.sampleRate}Hz/${fmt.channelCount}ch)"
                }
            }
        } catch (_: Exception) {
        }
    }

    fun recordDeviceHealthFromSnapshot(
        context: Context,
        health: LiveHardwareHealth
    ): Pair<Float, Int> {
        val t = health.batteryTempC
        val s = health.thermalStatus
        if (t > peakTempC) peakTempC = t
        if (startTempC <= 0f && t > 0f) startTempC = t
        val socT = readOptionalSocTempC(force = false)
        if (socT > peakSocTempC) peakSocTempC = socT
        if (s > worstThermalState) worstThermalState = s
        if (health.thermalHeadroomRatio.isFinite() && health.thermalHeadroomRatio > 0f) {
            lastThermalHeadroom = health.thermalHeadroomRatio
            if (health.thermalHeadroomRatio > peakThermalHeadroom) {
                peakThermalHeadroom = health.thermalHeadroomRatio
            }
        }
        lastPowerSourceLabel = health.powerSourceLabel
        totalPowerTicksCount++
        if (health.powerSourceLabel.contains("Bypass", ignoreCase = true)) {
            bypassPowerTicksCount++
        }
        val battPct = readBatteryPercentage(context)
        if (battPct in 1..100) lastBatteryPercent = battPct
        if (SolStreamService.isBroadcastLive) {
            val currentMic = micStatusLabel.trim()
            if (currentMic.isNotBlank() && !currentMic.contains("STOPPED", ignoreCase = true)) {
                finalMicStatusSnapshot = currentMic
            }
        }
        sampleMemoryFootprint(forcePssWalk = false)
        return t to s
    }

    fun sampleDeviceHealth(context: Context): Pair<Float, Int> {
        val health = CodecCapabilityProbe.readLiveHardwareHealth(context)
        return recordDeviceHealthFromSnapshot(context, health)
    }

    private fun sampleMemoryFootprint(forcePssWalk: Boolean = false) {
        try {
            val rt = Runtime.getRuntime()
            lastJavaHeapMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()
            lastNativeHeapMb = (Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)).toInt()
            val nowMs = SystemClock.elapsedRealtime()
            val totalMb = if (forcePssWalk || nowMs - lastPssSampleRealtimeMs >= 15_000L || peakTotalPssMb == 0) {
                lastPssSampleRealtimeMs = nowMs
                val pssKb = Debug.getPss()
                if (pssKb > 0L) (pssKb / 1024L).toInt() else (lastJavaHeapMb + lastNativeHeapMb)
            } else {
                max(peakTotalPssMb, lastJavaHeapMb + lastNativeHeapMb)
            }
            if (totalMb > peakTotalPssMb) peakTotalPssMb = totalMb
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun finishAndSaveBenchmark(context: Context, isGlipBaseline: Boolean): BenchmarkSnapshot {
        latchEngineTimingSnapshotFromService()
        sampleDeviceHealth(context)
        val nowMs = System.currentTimeMillis()
        sessionEndMs = nowMs
        isSessionFinalized = true
        if (clipHighlights.isNotEmpty()) {
            persistSavedClips(context)
        }

        val durMin = if (sessionStartMs > 0L) {
            max(1, ((nowMs - sessionStartMs) / 60_000L).toInt())
        } else {
            1
        }
        val snap = BenchmarkSnapshot(
            label = if (isGlipBaseline) "Competitor Baseline" else "SolStream",
            durationMinutes = durMin,
            startBatteryTempC = startTempC,
            peakBatteryTempC = peakTempC,
            worstThermalStatus = worstThermalState,
            peakPssMb = peakTotalPssMb,
            droppedFrames = droppedVideoFrames,
            reconnects = reconnectAttempts
        )
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(if (isGlipBaseline) KEY_LAST_GLIP_BENCH else KEY_LAST_SOL_BENCH, snap.toJson().toString())
            .apply()
        clearLiveCheckpoint(context)
        return snap
    }

    fun readBatteryTempC(context: Context): Float {
        return try {
            val intent = (context.applicationContext ?: context).registerReceiver(null, IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            if (tenths in 50..850) tenths / 10.0f else 0f
        } catch (_: Exception) {
            0f
        }
    }

    private fun readOptionalSocTempC(force: Boolean = false): Float {
        if (!socThermalZonesProbed) {
            val verified = ArrayList<Int>(6)
            for (idx in 0..25) {
                try {
                    val typeFile = File("/sys/class/thermal/thermal_zone$idx/type")
                    if (!typeFile.canRead()) continue
                    val zoneType = typeFile.readText().trim()
                    if (!isVerifiedSocThermalZoneType(zoneType)) continue
                    val tempFile = File("/sys/class/thermal/thermal_zone$idx/temp")
                    if (!tempFile.canRead()) continue
                    verified.add(idx)
                } catch (_: Throwable) {
                    continue
                }
            }
            cachedSocThermalZones = verified.toIntArray()
            socThermalZonesProbed = true
        }

        val zones = cachedSocThermalZones
        if (zones.isEmpty()) return -1f

        val nowMs = SystemClock.elapsedRealtime()
        if (!force && lastSocTempPollRealtimeMs > 0L && nowMs - lastSocTempPollRealtimeMs < 10_000L) {
            return lastSocTempValueC
        }
        lastSocTempPollRealtimeMs = nowMs

        var maxSocTemp = -1f
        for (idx in zones) {
            try {
                val raw = File("/sys/class/thermal/thermal_zone$idx/temp").readText().trim().toLongOrNull() ?: continue
                val degC = parseThermalZoneTempC(raw)
                if (degC > maxSocTemp) {
                    maxSocTemp = degC
                }
            } catch (_: Throwable) {
                continue
            }
        }
        lastSocTempValueC = maxSocTemp
        return maxSocTemp
    }

    fun readBatteryPercentage(context: Context): Int {
        return try {
            val intent = (context.applicationContext ?: context).registerReceiver(null, IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        } catch (_: Exception) {
            100
        }
    }

    fun isBatteryChargingOrPlugged(context: Context): Boolean {
        return try {
            val intent = (context.applicationContext ?: context).registerReceiver(null, IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            plugged != 0
        } catch (_: Exception) {
            false
        }
    }

    fun readThermalStatus(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return try {
            val pm = (context.applicationContext ?: context).getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.currentThermalStatus
        } catch (_: Exception) {
            0
        }
    }

    fun readThermalHeadroom(context: Context): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return -1f
        val hr = CodecCapabilityProbe.readLiveHardwareHealth(context).thermalHeadroomRatio
        return if (hr.isNaN() || hr <= 0f) -1f else hr
    }

    fun thermalStatusName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "Normal (None)"
        PowerManager.THERMAL_STATUS_LIGHT -> "Light Warmth"
        PowerManager.THERMAL_STATUS_MODERATE -> "Moderate Warmth"
        PowerManager.THERMAL_STATUS_SEVERE -> "Severe (Throttling Risk)"
        PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
        else -> "Status $status"
    }

    fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
        else -> "AudioDev($type)"
    }

    private fun buildActiveAudioPolicySummary(context: Context): String {
        if (SolStreamService.isBroadcastLive) {
            captureLiveAudioPolicySnapshot(context)
        }
        if (lastActiveAudioPolicySnapshot.isNotBlank()) {
            return if (SolStreamService.isBroadcastLive) {
                lastActiveAudioPolicySnapshot
            } else {
                "$lastActiveAudioPolicySnapshot (Captured Live)"
            }
        }
        return "No active AudioRecord sessions"
    }

    @Synchronized
    fun buildShareableReport(context: Context): String {
        if (!SolStreamService.isBroadcastLive && sessionStartMs == 0L) {
            getRecoveredLiveCheckpointReport(context)?.let { return it }
        }
        return buildShareableReportInternal(context, isLiveCheckpoint = false, skipHealthResample = false)
    }

    private fun buildShareableReportInternal(
        context: Context,
        isLiveCheckpoint: Boolean,
        skipHealthResample: Boolean
    ): String {
        latchEngineTimingSnapshotFromService()
        if (!skipHealthResample && shouldSampleHealthOnReport(SolStreamService.isBroadcastLive)) {
            sampleDeviceHealth(context)
        }
        loadPersistedClipsIfEmpty(context)
        val scan = CodecCapabilityProbe.peekCachedOrPlaceholder(context)
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_BENCH, Context.MODE_PRIVATE)
        val lastSol = BenchmarkSnapshot.fromJson(prefs.getString(KEY_LAST_SOL_BENCH, null))
        val lastGlip = BenchmarkSnapshot.fromJson(prefs.getString(KEY_LAST_GLIP_BENCH, null))
        val lastCrash = prefs.getString(KEY_LAST_CRASH, null)

        val effectiveMicLabel = if (!SolStreamService.isBroadcastLive &&
            micStatusLabel.contains("STOPPED", ignoreCase = true) &&
            finalMicStatusSnapshot.isNotBlank()
        ) {
            "$finalMicStatusSnapshot (Completed Cleanly)"
        } else {
            micStatusLabel
        }

        val endMs = if (isSessionFinalized && sessionEndMs >= sessionStartMs) {
            sessionEndMs
        } else {
            System.currentTimeMillis()
        }
        val durationSuffix = if (sessionStartMs > 0L) {
            val totalSec = max(0L, (endMs - sessionStartMs) / 1000L)
            val hh = totalSec / 3600L
            val mm = (totalSec % 3600L) / 60L
            val ss = totalSec % 60L
            String.format(Locale.US, " | Duration: %02d:%02d:%02d", hh, mm, ss)
        } else {
            ""
        }

        val avgBitrateMbpsFloat = getSessionAverageBitrateKbps() / 1000.0f
        val powerSummary = if (startPowerSourceLabel == lastPowerSourceLabel) {
            lastPowerSourceLabel
        } else {
            "$startPowerSourceLabel -> $lastPowerSourceLabel"
        }
        val effectiveReportWatts = resolveEffectiveReportPowerWatts(
            avgPowerWatts = getSessionAveragePowerWatts(),
            bypassTicks = bypassPowerTicksCount,
            totalTicks = totalPowerTicksCount,
            powerWattsSampleCount = powerWattsCount,
            lastPowerLabel = lastPowerSourceLabel
        )

        val sb = StringBuilder()
        sb.appendLine("=== SOLSTREAM STUDIO ULTRA $ENGINE_VERSION (SolApex™ HyperStream Engine) — AUTOMATIC SESSION REPORT ===")
        if (sessionStartMs > 0L) {
            val execCard = SolSessionReportManager.buildExecutiveCard(
                SolSessionReportManager.ExecutiveCardInput(
                    appOrModeLabel = activeSessionModeLabel,
                    startMs = sessionStartMs,
                    endMs = endMs,
                    isIncompleteOrKilled = isLiveCheckpoint,
                    avgFps = getSessionAverageFps(),
                    onePercentLowFps = lastOnePercentLowFps,
                    avgBitrateMbps = avgBitrateMbpsFloat,
                    avgPowerWatts = effectiveReportWatts,
                    powerSourceSummary = powerSummary,
                    startTempC = startTempC,
                    peakTempC = peakTempC,
                    worstThermalStatus = worstThermalState,
                    peakPssMb = peakTotalPssMb,
                    senderDrops = droppedVideoFrames,
                    audioDrops = droppedAudioFrames,
                    reconnects = reconnectAttempts
                )
            )
            sb.appendLine(execCard)
            sb.appendLine()
        }
        if (isLiveCheckpoint) {
            sb.appendLine("Checkpoint Status: LIVE / INCOMPLETE (Auto-saved at ${formatWallClockNow()} — survives sudden OS memory/thermal kills)")
        }
        sb.appendLine("Engine Architecture: SolApex™ HyperStream (Video: SolClarity™ 3.0 (10-Bit 3D LUT) | Audio: SolLuxe™ 3.2 Pure | Broadcast: SolRelay Omega | Silicon: SolCodec)")
        sb.appendLine("Privacy Guarantee: Stream keys, notifications, and voice audio are NEVER included.")
        sb.appendLine(
            "Device: ${scan.friendlyHardwareLine()} | RAM: ${scan.totalRamGb}GB | Display: ${scan.maxDisplayHz}Hz | GL: ${scan.maxGlEsVersion}"
        )
        sb.appendLine(
            "Vault Security: ${KeystoreVault.getKeySecurityDescription()} | Targets: $activeSimulcastDesc | Power: $startPowerSourceLabel -> $lastPowerSourceLabel$durationSuffix"
        )
        sb.appendLine("Active Pipeline: $activePipelineDesc | Audio DSP: $activeAudioDspDesc | Overlays: $activeOverlaysDesc")

        val latestMbps = String.format(Locale.US, "%.2f Mbps", lastBitrateKbps / 1000.0)
        val avgMbps = String.format(Locale.US, "%.2f Mbps", avgBitrateMbpsFloat.toDouble())
        val safeQFrames = max(0, lastQueueFrames)
        val safeQCap = max(30, lastQueueCapacity)
        val safeEnqueueMs = max(0L, lastSendLatencyMs)
        val queueStr = if (lastQueueBytes > 0L) {
            "$safeQFrames/$safeQCap frames (${lastQueueBytes / 1024} KB, ${safeEnqueueMs}ms enqueue)"
        } else {
            "$safeQFrames/$safeQCap frames (${safeEnqueueMs}ms enqueue)"
        }
        val rttLabel = if (lastRttSourceLabel.isNotBlank()) "Ingest RTT ($lastRttSourceLabel)" else "Ingest RTT"
        val rttStr = if (lastRttMs > 0L) "${lastRttMs} ms" else "N/A"
        val qpStr = if (lastAverageQp >= 0) "$lastAverageQp" else "N/A"
        val audioDropStr = if (droppedAudioFrames > 0) " | Audio Drops: $droppedAudioFrames" else ""

        sb.appendLine(
            "Latest Live Metrics: $latestMbps (Session Avg: $avgMbps) | Out FPS: $lastEncodedFps (Session Avg FPS: ${getSessionAverageFps()}, Fresh Game FPS: $freshCaptureFps, Repeat Paced: $repeatedFramesCount, Avg QP: $qpStr) | Media Queue (A+V): $queueStr | $rttLabel: $rttStr | A/V Sync Offset: ${avDriftMs} ms$audioDropStr | Mic: $effectiveMicLabel"
        )

        val headroomStr = if (lastThermalHeadroom > 0f || peakThermalHeadroom > 0f) {
            val curHr = if (lastThermalHeadroom > 0f) lastThermalHeadroom else peakThermalHeadroom
            val peakHr = max(curHr, peakThermalHeadroom)
            val curPct = (curHr * 100f).roundToInt()
            val peakPct = (peakHr * 100f).roundToInt()
            if (peakPct > curPct) {
                " | Android OS Thermal Headroom (PowerManager): $curPct% of Severe (Peak $peakPct%)"
            } else {
                " | Android OS Thermal Headroom (PowerManager): $curPct% of Severe"
            }
        } else {
            ""
        }
        val socTempStr = if (peakSocTempC > 0f) {
            String.format(Locale.US, " | Peak Verified SoC Sensor: %.1f°C", peakSocTempC)
        } else {
            ""
        }
        sb.appendLine(
            "Battery Temp & Memory: Start ${formatTempOrNa(startTempC)} -> Peak ${formatTempOrNa(peakTempC)}$socTempStr | Worst Thermal State: ${thermalStatusName(worstThermalState)}$headroomStr | App Process PSS: ${peakTotalPssMb} MB (Java Heap: ${lastJavaHeapMb} MB | Native Heap: ${lastNativeHeapMb} MB)"
        )

        if (lastSessionAvgGlMs > 0f || lastSessionAvgAudioMixMs > 0f || lastMicHalShiftCount > 0) {
            val parts = mutableListOf<String>()
            if (lastSessionAvgGlMs > 0f) {
                parts.add(String.format(Locale.US, "GL Render: %.2f ms avg (Peak %.2f ms)", lastSessionAvgGlMs, lastSessionPeakGlMs))
            }
            if (lastSessionAvgAudioMixMs > 0f) {
                parts.add(String.format(Locale.US, "Audio DSP: %.2f ms avg (Peak %.2f ms)", lastSessionAvgAudioMixMs, lastSessionPeakAudioMixMs))
            }
            if (lastMicHalShiftCount > 0) {
                parts.add("Mic HAL Shifts: $lastMicHalShiftCount")
            }
            sb.appendLine("Engine Compute Timing: ${parts.joinToString(" | ")}")
        }

        sb.appendLine("Active Audio Policy: ${buildActiveAudioPolicySummary(context)}")
        if (!lastCrash.isNullOrBlank()) {
            sb.appendLine("Last Recorded Exception: $lastCrash")
        }

        if (clipHighlights.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("--- ★ SAVED STREAM CLIP HIGHLIGHTS & AI CLUTCH MOMENTS (FOR SHORTS / VODS) ---")
            for (clip in clipHighlights) {
                sb.appendLine("• $clip")
            }
        }

        if (lastSol != null || lastGlip != null) {
            sb.appendLine()
            sb.appendLine(resolveBenchmarkSectionHeader(hasCompetitorBenchmark = lastGlip != null))
            lastSol?.let { sb.appendLine("• ${it.toSummaryLine()}") }
            lastGlip?.let { sb.appendLine("• ${it.toSummaryLine()}") }
        }

        if (events.isEmpty()) {
            sb.appendLine()
            sb.appendLine("--- PLAIN-ENGLISH SESSION NOTES (CHRONOLOGICAL) ---")
            sb.appendLine("• No active stream events recorded yet.")
        } else {
            sb.appendLine()
            sb.appendLine("--- PLAIN-ENGLISH SESSION NOTES (CHRONOLOGICAL) ---")
            for (ev in events) {
                val tech = if (ev.technicalDetail.isNotBlank()) " [${ev.technicalDetail}]" else ""
                sb.appendLine("${ev.timestamp} [${ev.tag}] ${ev.plainMessage}$tech")
            }
        }
        return sb.toString()
    }
}

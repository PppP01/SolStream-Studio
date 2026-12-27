/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.diagnostics

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

/**
 * Atomic 20-Session Report Archive & Executive Card Formatter (v1.7.0):
 * - Stores up to 20 session reports in a dedicated internal JSON file (filesDir/sol_session_reports_v2.json)
 *   using atomic .tmp -> fsync -> rename swaps so sudden Samsung One UI 9 LMKD kills never corrupt history.
 * - Silently migrates legacy 10-slot SharedPreferences archive on first read/write.
 * - Provides atomic 60-second Live Checkpoint persistence (filesDir/sol_live_checkpoint_v2.json).
 * - Formats human-readable Executive Session Cards (Calendar Date, Start–End Time, Health Badge,
 *   FPS / 1% Low FPS, Real Watts, Temp, Peak RAM, Android 17.2/18 REASON_MEMORY_LIMITER (17) & <100 MB RSS LMKD hints).
 */
internal object SolSessionReportManager {

    const val MAX_ARCHIVED_REPORTS = 20

    // Verified official Android 17 QPR2 (SDK 37.2) & Android 18 ApplicationExitInfo.REASON_MEMORY_LIMITER = 17 (0x00000011)
    const val EXIT_REASON_MEMORY_LIMITER = 17
    const val EXIT_REASON_LOW_MEMORY = 3
    const val SMALL_FOOTPRINT_RSS_KB_THRESHOLD = 100L * 1024L

    private const val ARCHIVE_FILE_NAME = "sol_session_reports_v2.json"
    private const val CHECKPOINT_FILE_NAME = "sol_live_checkpoint_v2.json"

    // Legacy 10-slot SharedPreferences keys for seamless 1-time migration
    private const val LEGACY_PREFS_NAME = "solstream_overlay_ui_prefs"
    private const val LEGACY_ARCHIVE_JSON_KEY = "archived_session_reports_json"

    private val ioLock = Any()

    data class ArchivedReport(
        val id: Long,
        val header: String,
        val body: String,
        val savedAtMs: Long
    )

    data class LiveCheckpointRecord(
        val label: String,
        val reportText: String,
        val savedAtMs: Long
    )

    data class ExecutiveCardInput(
        val appOrModeLabel: String,
        val startMs: Long,
        val endMs: Long,
        val isIncompleteOrKilled: Boolean,
        val avgFps: Int,
        val onePercentLowFps: Int = -1,
        val avgBitrateMbps: Float = -1f,
        val avgPowerWatts: Float = -1f,
        val powerSourceSummary: String = "Battery",
        val startTempC: Float = 0f,
        val peakTempC: Float = 0f,
        val worstThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
        val peakPssMb: Int = 0,
        val senderDrops: Int = 0,
        val audioDrops: Int = 0,
        val reconnects: Int = 0
    )

    // === ATOMIC FILE I/O HELPERS (SURVIVES SUDDEN OS LMKD KILLS MID-WRITE) ===

    private fun archiveFile(context: Context): File =
        File((context.applicationContext ?: context).filesDir, ARCHIVE_FILE_NAME)

    private fun checkpointFile(context: Context): File =
        File((context.applicationContext ?: context).filesDir, CHECKPOINT_FILE_NAME)

    internal fun writeTextAtomically(targetFile: File, content: String): Boolean {
        val parent = targetFile.parentFile ?: return false
        if (!parent.exists()) parent.mkdirs()
        val tmpFile = File(parent, "${targetFile.name}.${System.nanoTime()}.tmp")
        val bakFile = File(parent, "${targetFile.name}.bak")
        return try {
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                try { fos.fd.sync() } catch (_: Throwable) {}
            }
            if (!tmpFile.exists() || tmpFile.length() != bytes.size.toLong()) {
                return false
            }
            if (tmpFile.renameTo(targetFile)) {
                if (bakFile.exists()) try { bakFile.delete() } catch (_: Exception) {}
                return true
            }
            // Fallback swap on strict filesystems that disallow rename over existing destination
            if (bakFile.exists()) bakFile.delete()
            val hadExisting = targetFile.exists()
            if (hadExisting && !targetFile.renameTo(bakFile)) {
                return false
            }
            if (tmpFile.renameTo(targetFile)) {
                if (bakFile.exists()) try { bakFile.delete() } catch (_: Exception) {}
                true
            } else {
                if (hadExisting && bakFile.exists()) {
                    try { bakFile.renameTo(targetFile) } catch (_: Exception) {}
                }
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            if (tmpFile.exists()) {
                try { tmpFile.delete() } catch (_: Exception) {}
            }
        }
    }

    // === 20-SESSION REPORT ARCHIVE ===

    fun saveReport(context: Context, header: String, body: String, savedAtMs: Long = System.currentTimeMillis()) {
        synchronized(ioLock) {
            try {
                val existing = loadReportsUnlocked(context)
                val nextList = ArrayList<ArchivedReport>(MAX_ARCHIVED_REPORTS)
                nextList.add(
                    ArchivedReport(
                        id = savedAtMs,
                        header = header,
                        body = body,
                        savedAtMs = savedAtMs
                    )
                )
                for (i in 0 until min(MAX_ARCHIVED_REPORTS - 1, existing.size)) {
                    nextList.add(existing[i])
                }
                persistReportsUnlocked(context, nextList)
            } catch (_: Throwable) {
            }
        }
    }

    fun loadReports(context: Context): List<ArchivedReport> = synchronized(ioLock) {
        loadReportsUnlocked(context)
    }

    fun loadReportPairs(context: Context): List<Pair<String, String>> =
        loadReports(context).map { it.header to it.body }

    fun clearReports(context: Context) {
        synchronized(ioLock) {
            try {
                val f = archiveFile(context)
                if (f.exists()) f.delete()
                (context.applicationContext ?: context)
                    .getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(LEGACY_ARCHIVE_JSON_KEY)
                    .apply()
            } catch (_: Throwable) {
            }
        }
    }

    private fun persistReportsUnlocked(context: Context, list: List<ArchivedReport>) {
        val arr = JSONArray()
        for (item in list.take(MAX_ARCHIVED_REPORTS)) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("header", item.header)
                    put("body", item.body)
                    put("savedAtMs", item.savedAtMs)
                }
            )
        }
        writeTextAtomically(archiveFile(context), arr.toString())
    }

    private fun loadReportsUnlocked(context: Context): List<ArchivedReport> {
        val file = archiveFile(context)
        if (file.exists() && file.length() > 2L) {
            return parseReportsJson(
                try { file.readText(StandardCharsets.UTF_8) } catch (_: Throwable) { "" }
            )
        }
        // One-time silent migration from legacy 10-slot SharedPreferences archive
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val legacyRaw = prefs.getString(LEGACY_ARCHIVE_JSON_KEY, null)
        if (!legacyRaw.isNullOrBlank()) {
            val migrated = parseReportsJson(legacyRaw)
            if (migrated.isNotEmpty()) {
                persistReportsUnlocked(context, migrated)
                prefs.edit().remove(LEGACY_ARCHIVE_JSON_KEY).apply()
            }
            return migrated
        }
        return emptyList()
    }

    internal fun parseReportsJson(rawJson: String): List<ArchivedReport> {
        if (rawJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            val out = ArrayList<ArchivedReport>(min(MAX_ARCHIVED_REPORTS, arr.length()))
            for (i in 0 until min(MAX_ARCHIVED_REPORTS, arr.length())) {
                val obj = arr.optJSONObject(i) ?: continue
                val savedMs = obj.optLong("savedAtMs", 0L)
                out.add(
                    ArchivedReport(
                        id = obj.optLong("id", savedMs),
                        header = obj.optString("header", "Session"),
                        body = obj.optString("body", ""),
                        savedAtMs = savedMs
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // === ATOMIC 60-SECOND LIVE CHECKPOINT FILE ===

    fun saveLiveCheckpointAtomically(
        context: Context,
        label: String,
        reportText: String,
        savedAtMs: Long = System.currentTimeMillis()
    ) {
        synchronized(ioLock) {
            val json = JSONObject().apply {
                put("label", label)
                put("report", reportText)
                put("savedAtMs", savedAtMs)
            }.toString()
            writeTextAtomically(checkpointFile(context), json)
        }
    }

    fun loadLiveCheckpointAtomically(context: Context): LiveCheckpointRecord? = synchronized(ioLock) {
        val f = checkpointFile(context)
        if (!f.exists() || f.length() <= 2L) return@synchronized null
        return@synchronized try {
            val j = JSONObject(f.readText(StandardCharsets.UTF_8))
            val report = j.optString("report", "")
            if (report.isBlank()) return@synchronized null
            LiveCheckpointRecord(
                label = j.optString("label", "SolStream (LIVE / INCOMPLETE)"),
                reportText = report,
                savedAtMs = j.optLong("savedAtMs", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clearLiveCheckpointAtomically(context: Context) {
        synchronized(ioLock) {
            try {
                val f = checkpointFile(context)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {
            }
        }
    }

    // === EXECUTIVE HUMAN-READABLE SUMMARY CARD & COPY FORMATTERS ===

    fun computeHealthBadge(
        isIncompleteOrKilled: Boolean,
        worstThermalStatus: Int,
        senderDrops: Int,
        reconnects: Int
    ): String {
        return when {
            isIncompleteOrKilled -> "🔴 OS KILLED / INTERRUPTED"
            worstThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || senderDrops > 30 || reconnects >= 3 ->
                "🟠 HEAVY LOAD / THROTTLED"
            worstThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || senderDrops > 5 || reconnects >= 1 ->
                "🟡 WARM / STABLE"
            else -> "🟢 EXCELLENT"
        }
    }

    fun formatCalendarDateAndSpan(
        startMs: Long,
        endMs: Long,
        timeZone: TimeZone? = null
    ): String {
        if (startMs <= 0L) return "Date N/A"
        val tz = timeZone ?: TimeZone.getDefault()
        val dateFmt = SimpleDateFormat("dd MMM yyyy", Locale.US).apply { this.timeZone = tz }
        val clockFmt = SimpleDateFormat("hh:mm a", Locale.US).apply { this.timeZone = tz }
        val safeEnd = max(startMs, endMs)
        val totalMin = max(1L, (safeEnd - startMs) / 60_000L)
        val durTag = if (totalMin >= 60L) {
            "${totalMin / 60L}h ${totalMin % 60L}m"
        } else {
            "${totalMin}m"
        }
        return "${dateFmt.format(Date(startMs))} • ${clockFmt.format(Date(startMs))} – ${clockFmt.format(Date(safeEnd))} ($durTag)"
    }

    fun buildExecutiveCard(
        input: ExecutiveCardInput,
        timeZone: TimeZone? = null
    ): String {
        val badge = computeHealthBadge(
            isIncompleteOrKilled = input.isIncompleteOrKilled,
            worstThermalStatus = input.worstThermalStatus,
            senderDrops = input.senderDrops,
            reconnects = input.reconnects
        )
        val dateSpan = formatCalendarDateAndSpan(input.startMs, input.endMs, timeZone)
        val fpsPart = buildString {
            append("FPS: ${max(0, input.avgFps)}")
            if (input.onePercentLowFps > 0) append(" (1% Low: ${input.onePercentLowFps})")
        }
        val bitratePart = if (input.avgBitrateMbps > 0f) {
            String.format(Locale.US, " | Avg Bitrate: %.2f Mbps", input.avgBitrateMbps)
        } else {
            ""
        }
        val powerPart = if (input.avgPowerWatts > 0.05f) {
            String.format(Locale.US, " | Power: %.2f W (%s)", input.avgPowerWatts, input.powerSourceSummary)
        } else {
            " | Power: ${input.powerSourceSummary}"
        }
        val tempPart = if (input.startTempC > 0f && input.peakTempC > 0f) {
            String.format(Locale.US, "%.1f°C -> %.1f°C", input.startTempC, input.peakTempC)
        } else {
            "N/A"
        }

        return buildString {
            appendLine("=== EXECUTIVE SUMMARY CARD ===")
            appendLine("Health: $badge | Session: ${input.appOrModeLabel}")
            appendLine("Date & Time: $dateSpan")
            appendLine("$fpsPart$bitratePart$powerPart")
            append("Temp: $tempPart | Peak App RAM: ${input.peakPssMb} MB | Video Drops: ${input.senderDrops} | Audio Drops: ${input.audioDrops} | Reconnects: ${input.reconnects}")
        }
    }

    /**
     * Appends smart One UI 9 / Android 17-18 diagnostic context when LMKD kills SolStream
     * despite a tiny (<100 MB RSS) process footprint.
     */
    fun buildLowFootprintLmkdHint(reason: Int, rssKb: Long, description: String?): String {
        val descLow = description?.lowercase(Locale.US).orEmpty()
        val isMemoryLimiter = (reason == EXIT_REASON_MEMORY_LIMITER) || descLow.contains("memorylimiter")
        if (isMemoryLimiter) {
            return " (Android Memory Limiter cap triggered — close background apps & keep internal storage <80%.)"
        }
        if (reason == EXIT_REASON_LOW_MEMORY && rssKb in 1L until SMALL_FOOTPRINT_RSS_KB_THRESHOLD) {
            return " (SolStream footprint was tiny <100 MB RSS — OS/GPU memory thrashing killed the process, not an app leak. Add SolStream & game to Excluded apps & keep storage <80%.)"
        }
        return ""
    }

    fun formatSingleReportForCopy(report: ArchivedReport): String {
        return "=== ${report.header} ===\n${report.body}"
    }

    fun formatAllReportsForCopy(reports: List<ArchivedReport>): String {
        if (reports.isEmpty()) {
            return "No saved session reports yet."
        }
        return reports.mapIndexed { idx, r ->
            "=== SAVED SESSION #${idx + 1}: ${r.header} ===\n${r.body}"
        }.joinToString("\n\n--------------------------------------------\n\n")
    }
}

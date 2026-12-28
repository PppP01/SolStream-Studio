/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.benchmark

import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.Arrays
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * SolBench™ Ultra-Lightweight True Frame-Time, 1% Low FPS & Power Profiler (v1.7.0):
 * - Optional 64x64 zero-GL VirtualDisplay + ImageReader surface (~0.1% CPU, <16 KB RAM) measures
 *   real delivered game FPS & 1% Low FPS with static menu pauses (>250 ms) automatically excluded.
 * - Aggregates real-time Wattage (W), Thermal Temp, Peak App PSS, and FPS-per-Watt efficiency
 *   so SolStream vs. competitor stream benchmarks are objective, reproducible, and saved to the 20-session archive.
 */
internal class SolAppBenchmarker {

    data class FrameMetricsSnapshot(
        val liveFps: Int,
        val sessionAvgFps: Int,
        val onePercentLowFps: Int,
        val activeFrameCount: Long,
        val severeJankPercent: Float
    )

    data class BenchmarkPowerSummary(
        val frameMetrics: FrameMetricsSnapshot,
        val avgPowerWatts: Float,
        val peakPowerWatts: Float,
        val fpsPerWatt: Float,
        val usedVirtualDisplayFps: Boolean
    ) {
        fun formatReportLine(): String {
            val fpsStr = if (usedVirtualDisplayFps && frameMetrics.sessionAvgFps > 0) {
                val lowStr = if (frameMetrics.onePercentLowFps > 0) " (1% Low: ${frameMetrics.onePercentLowFps} FPS)" else ""
                val jankStr = String.format(Locale.US, " • Jank(>33ms): %.1f%%", frameMetrics.severeJankPercent)
                "True Game FPS: ${frameMetrics.sessionAvgFps}$lowStr$jankStr"
            } else {
                "Passive Thermal/RAM/Power Mode"
            }
            val pwrStr = if (avgPowerWatts > 0.1f) {
                val effStr = if (fpsPerWatt > 0.1f) String.format(Locale.US, " (%.1f FPS/W)", fpsPerWatt) else ""
                String.format(Locale.US, " | Avg Power: %.2f W (Peak %.2f W)%s", avgPowerWatts, peakPowerWatts, effStr)
            } else {
                " | Power: Bypass PD / N/A"
            }
            return "SolBench™ Telemetry: $fpsStr$pwrStr"
        }
    }

    /**
     * Zero-allocation rolling frame-interval engine.
     * Excludes static screen pauses (>250 ms) and sub-2 ms SurfaceFlinger duplicate wakeups.
     */
    class FrameTimeMetricsEngine(private val ringCapacity: Int = 2048) {
        private val lock = Any()
        private val deltasNs = LongArray(ringCapacity)
        private val scratchSort = LongArray(ringCapacity)
        private var writeIdx = 0
        private var ringCount = 0

        private var lastTimestampNs = 0L
        private var totalActiveFrames = 0L
        private var totalActiveDurationNs = 0L
        private var severeJankFrames = 0L

        private var windowStartNs = 0L
        private var windowFrameCount = 0
        @Volatile private var cachedLiveFps = 0

        fun reset() {
            synchronized(lock) {
                writeIdx = 0
                ringCount = 0
                lastTimestampNs = 0L
                totalActiveFrames = 0L
                totalActiveDurationNs = 0L
                severeJankFrames = 0L
                windowStartNs = 0L
                windowFrameCount = 0
                cachedLiveFps = 0
            }
        }

        fun recordFrameTimestampNs(nowNs: Long) {
            synchronized(lock) {
                if (lastTimestampNs <= 0L) {
                    lastTimestampNs = nowNs
                    windowStartNs = nowNs
                    windowFrameCount = 0
                    return
                }
                val dtNs = nowNs - lastTimestampNs
                lastTimestampNs = nowNs

                // Ignore SurfaceFlinger duplicate burst (<2 ms) and static lobby/menu pauses (>250 ms)
                if (dtNs < MIN_VALID_FRAME_INTERVAL_NS) return
                if (dtNs > STATIC_PAUSE_EXCLUDE_NS) {
                    windowStartNs = nowNs
                    windowFrameCount = 0
                    return
                }

                deltasNs[writeIdx] = dtNs
                writeIdx = (writeIdx + 1) % ringCapacity
                if (ringCount < ringCapacity) ringCount++

                totalActiveFrames++
                totalActiveDurationNs += dtNs
                if (dtNs > SEVERE_JANK_THRESHOLD_NS) {
                    severeJankFrames++
                }

                windowFrameCount++
                val winElapsed = nowNs - windowStartNs
                if (winElapsed >= 1_000_000_000L) {
                    cachedLiveFps = ((windowFrameCount * 1_000_000_000.0) / winElapsed.toDouble())
                        .roundToInt()
                        .coerceIn(1, 240)
                    windowStartNs = nowNs
                    windowFrameCount = 0
                }
            }
        }

        fun snapshot(): FrameMetricsSnapshot = synchronized(lock) {
            val avgFps = if (totalActiveFrames >= 5L && totalActiveDurationNs > 0L) {
                ((totalActiveFrames.toDouble() * 1_000_000_000.0) / totalActiveDurationNs.toDouble())
                    .roundToInt()
                    .coerceIn(1, 240)
            } else {
                cachedLiveFps
            }

            val onePctLow = if (ringCount >= 10) {
                System.arraycopy(deltasNs, 0, scratchSort, 0, ringCount)
                Arrays.sort(scratchSort, 0, ringCount)
                val worstCount = max(1, ringCount / 100)
                var worstSumNs = 0L
                for (i in (ringCount - worstCount) until ringCount) {
                    worstSumNs += scratchSort[i]
                }
                val avgWorstNs = max(1L, worstSumNs / worstCount.toLong())
                (1_000_000_000.0 / avgWorstNs.toDouble()).roundToInt().coerceIn(1, 240)
            } else {
                -1
            }

            val jankPct = if (totalActiveFrames > 0L) {
                ((severeJankFrames.toDouble() * 100.0) / totalActiveFrames.toDouble()).toFloat()
            } else {
                0.0f
            }

            FrameMetricsSnapshot(
                liveFps = cachedLiveFps,
                sessionAvgFps = avgFps,
                onePercentLowFps = onePctLow,
                activeFrameCount = totalActiveFrames,
                severeJankPercent = jankPct
            )
        }
    }

    val frameEngine = FrameTimeMetricsEngine()

    private val stateLock = Any()
    private var readerThread: HandlerThread? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile var isVirtualDisplayActive: Boolean = false
        private set

    private var powerWattsSum = 0.0
    private var powerWattsSamples = 0L
    private var peakPowerWatts = -1f

    fun resetSession() {
        frameEngine.reset()
        synchronized(stateLock) {
            powerWattsSum = 0.0
            powerWattsSamples = 0L
            peakPowerWatts = -1f
        }
    }

    fun recordPowerWatts(watts: Float) {
        if (!watts.isFinite() || watts <= 0.1f) return
        synchronized(stateLock) {
            powerWattsSum += watts.toDouble()
            powerWattsSamples++
            if (watts > peakPowerWatts) peakPowerWatts = watts
        }
    }

    /**
     * Attaches an ultra-lightweight 64x64 zero-GL VirtualDisplay + ImageReader to measure
     * real on-screen game FPS & 1% Low FPS without running OpenGL or MediaCodec.
     */
    @SuppressLint("WrongConstant")
    fun startZeroGlFrameProfiler(mediaProjection: MediaProjection?): Boolean {
        stopZeroGlFrameProfiler()
        if (mediaProjection == null) return false
        return synchronized(stateLock) {
            try {
                val thread = HandlerThread("SolBenchFrameReader").apply { start() }
                val handler = Handler(thread.looper)
                val reader = ImageReader.newInstance(
                    BENCH_SURFACE_DIM,
                    BENCH_SURFACE_DIM,
                    PixelFormat.RGBA_8888,
                    2
                )
                reader.setOnImageAvailableListener({ r ->
                    try {
                        r.acquireLatestImage()?.close()
                        frameEngine.recordFrameTimestampNs(SystemClock.elapsedRealtimeNanos())
                    } catch (_: Throwable) {
                    }
                }, handler)

                val vDisplay = mediaProjection.createVirtualDisplay(
                    "SolBench64",
                    BENCH_SURFACE_DIM,
                    BENCH_SURFACE_DIM,
                    160,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler
                )
                readerThread = thread
                imageReader = reader
                virtualDisplay = vDisplay
                isVirtualDisplayActive = (vDisplay != null)
                isVirtualDisplayActive
            } catch (_: Throwable) {
                stopZeroGlFrameProfilerLocked()
                false
            }
        }
    }

    fun stopZeroGlFrameProfiler() {
        synchronized(stateLock) {
            stopZeroGlFrameProfilerLocked()
        }
    }

    private fun stopZeroGlFrameProfilerLocked() {
        isVirtualDisplayActive = false
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try { readerThread?.quitSafely() } catch (_: Throwable) {}
        readerThread = null
    }

    fun buildSummary(): BenchmarkPowerSummary {
        val fm = frameEngine.snapshot()
        return synchronized(stateLock) {
            val avgW = if (powerWattsSamples > 0L) {
                (powerWattsSum / powerWattsSamples.toDouble()).toFloat()
            } else {
                -1f
            }
            val eff = if (avgW > 0.1f && fm.sessionAvgFps > 0) {
                fm.sessionAvgFps.toFloat() / avgW
            } else {
                -1f
            }
            BenchmarkPowerSummary(
                frameMetrics = fm,
                avgPowerWatts = avgW,
                peakPowerWatts = peakPowerWatts,
                fpsPerWatt = eff,
                usedVirtualDisplayFps = (isVirtualDisplayActive || fm.activeFrameCount >= 5L)
            )
        }
    }

    companion object {
        internal const val BENCH_SURFACE_DIM = 64
        internal const val MIN_VALID_FRAME_INTERVAL_NS = 2_000_000L       // Ignore <2 ms duplicate burst
        internal const val STATIC_PAUSE_EXCLUDE_NS = 250_000_000L         // Exclude >250 ms static menus
        internal const val SEVERE_JANK_THRESHOLD_NS = 33_333_333L         // >33.3 ms frame stutter
    }
}

/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.thermal

import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * SolTempGuard™ 2.0 Unified Thermal Governor (v1.7.1):
 * - Stage 1 (SolTempGuard™ 2.0): Heating-velocity PID damping (dT/dt in °C/min over a 30s window),
 *   60s post-release cooldown, 5.0 Mbps minimum engagement floor, >=93% high-headroom QP-release hold,
 *   and API 35+ device-calibrated thresholds.
 * - Stage 2 & 3 (SEVERE / CRITICAL + 43.8°C 30s Physical Backstop): CFR-Safe Cool Mode, 90s cooldown
 *   hold, sticky-SEVERE recovery guard, NaN-safe headroom checks, and Critical companion-pause arbitration.
 * - Single-owner bitrate arbitration: effectiveBps = max(400_000, min(userTarget, abrTarget, thermalTarget)).
 * - Complete thermal transition tracker (includes cooling back to Normal (None)).
 */
internal object SolThermalGovernor {

    const val MIN_SAFE_BITRATE_BPS = 400_000
    const val MIN_TEMP_GUARD_BITRATE_BPS = 5_000_000 // Never squeeze <5 Mbps mobile-data streams by -15%

    const val ENTRY_STREAK_TICKS = 3            // 3 x 2s = 6s entry dwell
    const val EXIT_QP_STREAK_TICKS = 3          // 3 x 2s = 6s sustained QP >= 22 exit
    const val MIN_HOLD_MS = 90_000L             // 90s minimum hold once engaged (except < MODERATE)
    const val POST_RELEASE_COOLDOWN_MS = 60_000L // 60s anti-flap cooldown after release
    const val MAX_ENTRY_QUEUE_FRAMES = 20       // never engage during Wi-Fi queue buildup
    const val STICKY_SEVERE_GRACE_MS = 60_000L

    // Stage 2 Physical Backstop when OEM Thermal HAL lags at MODERATE during heavy 120 FPS gameplay
    const val PHYSICAL_BACKSTOP_TEMP_C = 43.8f
    const val PHYSICAL_BACKSTOP_HEADROOM = 0.92f
    const val PHYSICAL_BACKSTOP_NO_HEADROOM_TEMP_C = 44.5f
    const val PHYSICAL_BACKSTOP_DWELL_MS = 30_000L

    // Heating-velocity PID & high-headroom hold thresholds
    const val COOLING_VELOCITY_BLOCK_C_PER_MIN = -0.15f
    const val RAPID_HEATING_VELOCITY_C_PER_MIN = 0.60f
    const val HIGH_HEADROOM_HOLD_THRESHOLD = 0.93f

    const val DEFAULT_ENTRY_HEADROOM = 0.88f
    const val DEFAULT_EXIT_HEADROOM = 0.82f

    data class TempGuardState(
        val active: Boolean = false,
        val enteredElapsedMs: Long = 0L,
        val entryStreak: Int = 0,
        val highQpStreak: Int = 0,
        val lastReleasedElapsedMs: Long = 0L
    )

    data class Stage2ThermalState(
        val autoCoolMode60Active: Boolean = false,
        val autoNative30BitrateTrimActive: Boolean = false,
        val severeEnteredElapsedMs: Long = 0L,
        val stickySevereOverrideUntilElapsedMs: Long = 0L,
        val physicalHotSinceElapsedMs: Long = -1L,
        val engagedByPhysicalBackstop: Boolean = false
    ) {
        val anyAutoStage2Active: Boolean
            get() = autoCoolMode60Active || autoNative30BitrateTrimActive
    }

    data class Stage2ThermalDecision(
        val nextState: Stage2ThermalState,
        val shouldPauseCompanion: Boolean = false,
        val shouldResumeCompanion: Boolean = false,
        val shouldDisableAutoGpuSharpen: Boolean = false,
        val syncPipelineCoolThrottle30: Boolean? = null,
        val logMessage: String? = null
    )

    data class DeviceHeadroomThresholds(
        val moderateEntryHeadroom: Float = DEFAULT_ENTRY_HEADROOM,
        val moderateExitHeadroom: Float = DEFAULT_EXIT_HEADROOM,
        val severeHeadroom: Float = 1.00f,
        val fromApi35: Boolean = false
    )

    /**
     * Zero-allocation 8-slot rolling temperature ring buffer for stable 30-second dT/dt (°C/min)
     * heating-velocity estimation without 0.1°C sensor quantization jitter.
     * Automatically resets stale velocity to 0.0f after >50s sensor gaps.
     */
    class TempVelocityTracker {
        private val cap = 8
        private val timesMs = LongArray(cap)
        private val tempsC = FloatArray(cap)
        private var writeIdx = 0
        private var count = 0

        @Volatile var lastVelocityCPerMin: Float = 0.0f
            private set

        fun reset() {
            writeIdx = 0
            count = 0
            lastVelocityCPerMin = 0.0f
        }

        fun recordSample(nowElapsedMs: Long, tempC: Float): Float {
            if (!tempC.isFinite() || tempC <= 1.0f) {
                return lastVelocityCPerMin
            }
            if (count > 0) {
                val prevIdx = (writeIdx - 1 + cap) % cap
                val prevDt = nowElapsedMs - timesMs[prevIdx]
                if (prevDt < 5_000L) {
                    return lastVelocityCPerMin
                }
                if (prevDt > 50_000L) {
                    lastVelocityCPerMin = 0.0f
                }
            }
            timesMs[writeIdx] = nowElapsedMs
            tempsC[writeIdx] = tempC
            writeIdx = (writeIdx + 1) % cap
            if (count < cap) count++

            var bestIdx = -1
            var bestDistFrom30s = Long.MAX_VALUE
            for (i in 0 until count) {
                val idx = (writeIdx - 1 - i + cap) % cap
                val dtMs = nowElapsedMs - timesMs[idx]
                if (dtMs in 20_000L..50_000L) {
                    val dist = abs(dtMs - 30_000L)
                    if (dist < bestDistFrom30s) {
                        bestDistFrom30s = dist
                        bestIdx = idx
                    }
                }
            }
            if (bestIdx >= 0) {
                val dtMin = (nowElapsedMs - timesMs[bestIdx]).toFloat() / 60_000.0f
                val v = ((tempC - tempsC[bestIdx]) / dtMin).coerceIn(-5.0f, 5.0f)
                lastVelocityCPerMin = v
            }
            return lastVelocityCPerMin
        }
    }

    /**
     * Tracks Android PowerManager thermal transitions cleanly across ALL levels (including
     * cooling back to Normal (None)), preventing duplicate consecutive "Light Warmth" log spam.
     */
    class ThermalTransitionTracker {
        private var lastLoggedStatus: Int = -1

        fun reset(initialStatus: Int = PowerManager.THERMAL_STATUS_NONE) {
            lastLoggedStatus = initialStatus
        }

        fun shouldLogTransition(newStatus: Int): Boolean {
            if (newStatus < 0) return false
            if (lastLoggedStatus == newStatus) return false
            if (lastLoggedStatus == -1 && newStatus == PowerManager.THERMAL_STATUS_NONE) {
                lastLoggedStatus = newStatus
                return false
            }
            lastLoggedStatus = newStatus
            return true
        }
    }

    internal fun isHeadroomUnavailableOrAtMost(headroomRatio: Float, limit: Float): Boolean {
        return !headroomRatio.isFinite() || headroomRatio <= 0.0f || headroomRatio <= limit
    }

    /**
     * Guards against OEM devices whose getCurrentThermalStatus() stays stuck at THERMAL_STATUS_NONE
     * even while getThermalHeadroom() confirms active throttling (official Android ADPF heuristic).
     */
    fun resolveEffectiveThermalStatus(
        reportedStatus: Int,
        headroomRatio: Float,
        thresholds: DeviceHeadroomThresholds = DeviceHeadroomThresholds()
    ): Int {
        if (reportedStatus != PowerManager.THERMAL_STATUS_NONE) return reportedStatus
        if (!headroomRatio.isFinite() || headroomRatio <= 0.0f) return reportedStatus
        val severeFallback = max(1.05f, thresholds.severeHeadroom + 0.05f)
        return when {
            headroomRatio >= severeFallback -> PowerManager.THERMAL_STATUS_SEVERE
            headroomRatio >= 0.95f -> PowerManager.THERMAL_STATUS_MODERATE
            else -> reportedStatus
        }
    }

    /**
     * Reads device-specific thermal headroom thresholds on Android 15+ (API 35+) via
     * PowerManager.getThermalHeadroomThresholds(), clamping cleanly into safe broadcast bounds.
     */
    fun readDeviceThermalThresholds(context: Context): DeviceHeadroomThresholds {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return DeviceHeadroomThresholds()
        }
        return try {
            val pm = (context.applicationContext ?: context)
                .getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return DeviceHeadroomThresholds()
            val map = pm.getThermalHeadroomThresholds()
            if (map.isEmpty()) return DeviceHeadroomThresholds()

            val rawMod = map[PowerManager.THERMAL_STATUS_MODERATE]
            val rawSev = map[PowerManager.THERMAL_STATUS_SEVERE]
            val modThr = if (rawMod != null && rawMod.isFinite() && rawMod in 0.65f..0.96f) {
                rawMod
            } else {
                DEFAULT_ENTRY_HEADROOM
            }
            val sevThr = if (rawSev != null && rawSev.isFinite() && rawSev in 0.85f..1.25f) {
                rawSev
            } else {
                1.00f
            }
            val entry = max(modThr, 0.84f).coerceIn(0.82f, 0.92f)
            val exit = (entry - 0.06f).coerceIn(0.74f, entry - 0.04f)
            DeviceHeadroomThresholds(
                moderateEntryHeadroom = entry,
                moderateExitHeadroom = exit,
                severeHeadroom = sevThr,
                fromApi35 = true
            )
        } catch (_: Throwable) {
            DeviceHeadroomThresholds()
        }
    }

    /**
     * Single-owner bitrate arbiter ensuring ABR, SolTempGuard™, Cool Mode, and User Target
     * never overwrite each other — the safest (lowest) ceiling always wins, floored at 400 kbps.
     */
    fun arbitrateEffectiveBitrateBps(
        userTargetBps: Int,
        abrTargetBps: Int,
        thermalCeilingBps: Int
    ): Int {
        val lowest = min(userTargetBps, min(abrTargetBps, thermalCeilingBps))
        return max(MIN_SAFE_BITRATE_BPS, lowest)
    }

    /**
     * Stage 2 & 3 Thermal Evaluator (SEVERE / CRITICAL CFR-Safe Cool Mode, 43.8°C 30s Physical
     * Backstop when OEM HAL lags at MODERATE, sticky-SEVERE cooldown, NaN-safe headroom guard,
     * exact ceiling-matched log Mbps, and Critical companion pause).
     */
    fun evaluateStage2SevereTransition(
        state: Stage2ThermalState,
        nowElapsedMs: Long,
        thermalStatus: Int,
        tempC: Float,
        headroomRatio: Float,
        thresholds: DeviceHeadroomThresholds,
        activeNegotiatedFps: Int,
        maxConfiguredBitrateBps: Int,
        minAbrFloorBps: Int,
        native30FloorBps: Int,
        manualCoolModeEnabled: Boolean,
        hasCompanionTarget: Boolean,
        companionPausedByThermal: Boolean,
        canAutoDisableGpuSharpen: Boolean
    ): Stage2ThermalDecision {
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            val pauseComp = thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL &&
                hasCompanionTarget &&
                !companionPausedByThermal
            val disableSharp = canAutoDisableGpuSharpen

            val headroomCalm = isHeadroomUnavailableOrAtMost(headroomRatio, thresholds.moderateEntryHeadroom)
            val physicallyCooledUnderStickySevere =
                state.anyAutoStage2Active &&
                    state.severeEnteredElapsedMs > 0L &&
                    (nowElapsedMs - state.severeEnteredElapsedMs >= MIN_HOLD_MS) &&
                    tempC in 1.0f..42.6f &&
                    headroomCalm &&
                    thermalStatus == PowerManager.THERMAL_STATUS_SEVERE

            if (physicallyCooledUnderStickySevere) {
                val next = Stage2ThermalState(
                    autoCoolMode60Active = false,
                    autoNative30BitrateTrimActive = false,
                    severeEnteredElapsedMs = 0L,
                    stickySevereOverrideUntilElapsedMs = nowElapsedMs + STICKY_SEVERE_GRACE_MS,
                    physicalHotSinceElapsedMs = -1L,
                    engagedByPhysicalBackstop = false
                )
                val tempStr = String.format(Locale.US, "%.1f°C", tempC)
                val syncCool = if (state.autoCoolMode60Active) {
                    manualCoolModeEnabled && activeNegotiatedFps > 30
                } else {
                    null
                }
                val logMsg = when {
                    state.autoCoolMode60Active && !manualCoolModeEnabled ->
                        "Physical temp cooled to $tempStr; restored full 60 Hz capture, Crisp-RGSS & 100% target bitrate."
                    state.autoNative30BitrateTrimActive ->
                        "Physical temp cooled to $tempStr; restored 100% target bitrate on 30 FPS stream."
                    else -> null
                }
                return Stage2ThermalDecision(
                    nextState = next,
                    shouldPauseCompanion = pauseComp,
                    shouldDisableAutoGpuSharpen = disableSharp,
                    syncPipelineCoolThrottle30 = syncCool,
                    logMessage = logMsg
                )
            }

            val stickyGraceHeadroomCap = (thresholds.moderateEntryHeadroom + 0.04f).coerceIn(0.88f, 0.94f)
            val inStickyGrace = nowElapsedMs < state.stickySevereOverrideUntilElapsedMs &&
                tempC in 1.0f..43.3f &&
                isHeadroomUnavailableOrAtMost(headroomRatio, stickyGraceHeadroomCap) &&
                thermalStatus == PowerManager.THERMAL_STATUS_SEVERE

            if (!inStickyGrace) {
                if (activeNegotiatedFps > 30) {
                    if (!state.autoCoolMode60Active) {
                        val next = state.copy(
                            autoCoolMode60Active = true,
                            severeEnteredElapsedMs = nowElapsedMs,
                            physicalHotSinceElapsedMs = -1L,
                            engagedByPhysicalBackstop = false
                        )
                        val exactCoolBps = computeThermalBitrateCeilingBps(
                            maxConfiguredBps = maxConfiguredBitrateBps,
                            minAbrFloorBps = minAbrFloorBps,
                            native30FloorBps = native30FloorBps,
                            activeNegotiatedFps = activeNegotiatedFps,
                            coolModeActive = true,
                            tempGuardActive = false
                        )
                        val propMbps = String.format(Locale.US, "%.1f", exactCoolBps / 1_000_000.0)
                        return Stage2ThermalDecision(
                            nextState = next,
                            shouldPauseCompanion = pauseComp,
                            shouldDisableAutoGpuSharpen = disableSharp,
                            syncPipelineCoolThrottle30 = true,
                            logMessage = "Phone reached Severe warmth; engaged CFR-Safe Cool Mode (locked 60 FPS CFR • 30 Hz capture • $propMbps Mbps, zero flicker)."
                        )
                    }
                } else if (!state.autoNative30BitrateTrimActive && maxConfiguredBitrateBps > native30FloorBps) {
                    val next = state.copy(
                        autoNative30BitrateTrimActive = true,
                        severeEnteredElapsedMs = nowElapsedMs,
                        physicalHotSinceElapsedMs = -1L,
                        engagedByPhysicalBackstop = false
                    )
                    val trimmedBps = computeThermalBitrateCeilingBps(
                        maxConfiguredBps = maxConfiguredBitrateBps,
                        minAbrFloorBps = minAbrFloorBps,
                        native30FloorBps = native30FloorBps,
                        activeNegotiatedFps = activeNegotiatedFps,
                        coolModeActive = true,
                        tempGuardActive = false
                    )
                    val propMbps = String.format(Locale.US, "%.1f", trimmedBps / 1_000_000.0)
                    return Stage2ThermalDecision(
                        nextState = next,
                        shouldPauseCompanion = pauseComp,
                        shouldDisableAutoGpuSharpen = disableSharp,
                        logMessage = "Phone reached Severe warmth on 30 FPS stream; trimmed high bitrate to $propMbps Mbps (-25% encoder heat)."
                    )
                }
            }

            return Stage2ThermalDecision(
                nextState = state.copy(physicalHotSinceElapsedMs = -1L),
                shouldPauseCompanion = pauseComp,
                shouldDisableAutoGpuSharpen = disableSharp
            )
        }

        if (thermalStatus <= PowerManager.THERMAL_STATUS_MODERATE) {
            val resumeComp = companionPausedByThermal && thermalStatus <= PowerManager.THERMAL_STATUS_LIGHT

            // 43.8°C (30s sustained) Physical Battery Backstop when OEM HAL lags at MODERATE
            val hasValidHeadroom = headroomRatio.isFinite() && headroomRatio > 0.0f
            val physicalBackstopHot = tempC.isFinite() &&
                tempC >= PHYSICAL_BACKSTOP_TEMP_C &&
                ((hasValidHeadroom && headroomRatio >= PHYSICAL_BACKSTOP_HEADROOM) ||
                    (!hasValidHeadroom && tempC >= PHYSICAL_BACKSTOP_NO_HEADROOM_TEMP_C))

            if (physicalBackstopHot && !state.anyAutoStage2Active) {
                val hotStartMs = if (state.physicalHotSinceElapsedMs >= 0L) {
                    state.physicalHotSinceElapsedMs
                } else {
                    nowElapsedMs
                }
                val hotDwellMs = (nowElapsedMs - hotStartMs).coerceAtLeast(0L)
                if (hotDwellMs >= PHYSICAL_BACKSTOP_DWELL_MS) {
                    val tempStr = String.format(Locale.US, "%.1f°C", tempC)
                    val pressureTag = if (hasValidHeadroom) {
                        "${(headroomRatio * 100f).roundToInt()}% thermal pressure"
                    } else {
                        "sustained heat"
                    }
                    if (activeNegotiatedFps > 30) {
                        val next = state.copy(
                            autoCoolMode60Active = true,
                            severeEnteredElapsedMs = nowElapsedMs,
                            physicalHotSinceElapsedMs = -1L,
                            engagedByPhysicalBackstop = true
                        )
                        val exactCoolBps = computeThermalBitrateCeilingBps(
                            maxConfiguredBps = maxConfiguredBitrateBps,
                            minAbrFloorBps = minAbrFloorBps,
                            native30FloorBps = native30FloorBps,
                            activeNegotiatedFps = activeNegotiatedFps,
                            coolModeActive = true,
                            tempGuardActive = false
                        )
                        val propMbps = String.format(Locale.US, "%.1f", exactCoolBps / 1_000_000.0)
                        return Stage2ThermalDecision(
                            nextState = next,
                            shouldResumeCompanion = resumeComp,
                            shouldDisableAutoGpuSharpen = canAutoDisableGpuSharpen,
                            syncPipelineCoolThrottle30 = true,
                            logMessage = "Battery held $tempStr ($pressureTag) for 30s; engaged CFR-Safe Cool Mode (locked 60 FPS CFR • 30 Hz capture • $propMbps Mbps, zero flicker)."
                        )
                    } else if (maxConfiguredBitrateBps > native30FloorBps) {
                        val next = state.copy(
                            autoNative30BitrateTrimActive = true,
                            severeEnteredElapsedMs = nowElapsedMs,
                            physicalHotSinceElapsedMs = -1L,
                            engagedByPhysicalBackstop = true
                        )
                        val trimmedBps = computeThermalBitrateCeilingBps(
                            maxConfiguredBps = maxConfiguredBitrateBps,
                            minAbrFloorBps = minAbrFloorBps,
                            native30FloorBps = native30FloorBps,
                            activeNegotiatedFps = activeNegotiatedFps,
                            coolModeActive = true,
                            tempGuardActive = false
                        )
                        val propMbps = String.format(Locale.US, "%.1f", trimmedBps / 1_000_000.0)
                        return Stage2ThermalDecision(
                            nextState = next,
                            shouldResumeCompanion = resumeComp,
                            shouldDisableAutoGpuSharpen = canAutoDisableGpuSharpen,
                            logMessage = "Battery held $tempStr ($pressureTag) for 30s on 30 FPS stream; trimmed high bitrate to $propMbps Mbps (-25% encoder heat)."
                        )
                    }
                }
                return Stage2ThermalDecision(
                    nextState = state.copy(physicalHotSinceElapsedMs = hotStartMs),
                    shouldResumeCompanion = resumeComp
                )
            }

            val clearedBackstopState = if (state.physicalHotSinceElapsedMs >= 0L) {
                state.copy(physicalHotSinceElapsedMs = -1L)
            } else {
                state
            }

            val minCooldownHoldMet = clearedBackstopState.severeEnteredElapsedMs == 0L ||
                (nowElapsedMs - clearedBackstopState.severeEnteredElapsedMs >= MIN_HOLD_MS)
            val physicallyCooled = if (tempC > 1.0f) {
                tempC <= 42.8f && isHeadroomUnavailableOrAtMost(headroomRatio, thresholds.moderateEntryHeadroom)
            } else {
                thermalStatus <= PowerManager.THERMAL_STATUS_LIGHT
            }
            val cooldownSatisfied = minCooldownHoldMet && physicallyCooled

            if (cooldownSatisfied && clearedBackstopState.anyAutoStage2Active) {
                val next = clearedBackstopState.copy(
                    autoCoolMode60Active = false,
                    autoNative30BitrateTrimActive = false,
                    severeEnteredElapsedMs = 0L,
                    physicalHotSinceElapsedMs = -1L,
                    engagedByPhysicalBackstop = false
                )
                val tempTag = if (tempC > 1.0f) String.format(Locale.US, "%.1f°C", tempC) else "cool"
                val syncCool = if (clearedBackstopState.autoCoolMode60Active) {
                    manualCoolModeEnabled && activeNegotiatedFps > 30
                } else {
                    null
                }
                val logMsg = when {
                    clearedBackstopState.autoCoolMode60Active && !manualCoolModeEnabled ->
                        "Device cooled safely ($tempTag); restored full 60 Hz capture, Crisp-RGSS & 100% target bitrate."
                    clearedBackstopState.autoNative30BitrateTrimActive ->
                        "Device cooled safely ($tempTag); restored 100% target bitrate on 30 FPS stream."
                    else -> null
                }
                return Stage2ThermalDecision(
                    nextState = next,
                    shouldResumeCompanion = resumeComp,
                    syncPipelineCoolThrottle30 = syncCool,
                    logMessage = logMsg
                )
            }

            return Stage2ThermalDecision(
                nextState = clearedBackstopState,
                shouldResumeCompanion = resumeComp
            )
        }

        return Stage2ThermalDecision(nextState = state)
    }

    /**
     * Stage 1 SolTempGuard™ 2.0 Predictive QP-Saturated Cushion with dT/dt PID Velocity Damping:
     * - Skips/releases immediately below 5.0 Mbps (never squeezes low-bitrate mobile-data streams).
     * - Enforces a 60s post-release cooldown so flat-temp lobbies never ping-pong every 6-8 seconds.
     * - Holds cushion on brief QP >= 22 gunfights while thermal headroom is >= 93% (prevents uncushioned 14M spikes).
     * - Never engages while actively cooling (heatingVelocityCPerMin <= -0.15 °C/min).
     * - Anticipates rapid heating (heatingVelocityCPerMin >= +0.60 °C/min) by lowering entry headroom by 0.03.
     * - Preserves strict 6s dwell, 90s minimum hold, sustained QP >= 22 release, and ABR/queue safety.
     */
    fun evaluateSolTempGuardTransition(
        state: TempGuardState,
        nowElapsedMs: Long,
        thermalStatus: Int,
        headroomRatio: Float,
        avgQp: Int,
        severeCoolModeActive: Boolean,
        isLiveScene: Boolean,
        activeBitrateBps: Int,
        cushionedCeilingBps: Int,
        sendQueueFrames: Int,
        heatingVelocityCPerMin: Float = 0.0f,
        entryHeadroomThreshold: Float = DEFAULT_ENTRY_HEADROOM,
        exitHeadroomThreshold: Float = DEFAULT_EXIT_HEADROOM
    ): TempGuardState {
        if (severeCoolModeActive ||
            thermalStatus < PowerManager.THERMAL_STATUS_MODERATE ||
            avgQp !in 1..63 ||
            activeBitrateBps < MIN_TEMP_GUARD_BITRATE_BPS
        ) {
            val nextReleasedMs = if (state.active) nowElapsedMs else state.lastReleasedElapsedMs
            return TempGuardState(lastReleasedElapsedMs = nextReleasedMs)
        }

        if (!state.active) {
            val inPostReleaseCooldown = state.lastReleasedElapsedMs > 0L &&
                (nowElapsedMs - state.lastReleasedElapsedMs) in 0L until POST_RELEASE_COOLDOWN_MS
            if (inPostReleaseCooldown) {
                return TempGuardState(lastReleasedElapsedMs = state.lastReleasedElapsedMs)
            }
            if (!headroomRatio.isFinite()) {
                return TempGuardState(lastReleasedElapsedMs = state.lastReleasedElapsedMs)
            }
            if (heatingVelocityCPerMin.isFinite() && heatingVelocityCPerMin <= COOLING_VELOCITY_BLOCK_C_PER_MIN) {
                return TempGuardState(lastReleasedElapsedMs = state.lastReleasedElapsedMs)
            }
            val effectiveEntryHeadroom = if (heatingVelocityCPerMin.isFinite() &&
                heatingVelocityCPerMin >= RAPID_HEATING_VELOCITY_C_PER_MIN
            ) {
                (entryHeadroomThreshold - 0.03f).coerceAtLeast(0.80f)
            } else {
                entryHeadroomThreshold
            }

            val entryOk = isLiveScene &&
                headroomRatio >= effectiveEntryHeadroom &&
                avgQp <= 15 &&
                sendQueueFrames <= MAX_ENTRY_QUEUE_FRAMES &&
                activeBitrateBps > cushionedCeilingBps
            if (!entryOk) {
                return TempGuardState(lastReleasedElapsedMs = state.lastReleasedElapsedMs)
            }
            val nextStreak = state.entryStreak + 1
            return if (nextStreak >= ENTRY_STREAK_TICKS) {
                TempGuardState(
                    active = true,
                    enteredElapsedMs = nowElapsedMs,
                    entryStreak = 0,
                    highQpStreak = 0,
                    lastReleasedElapsedMs = 0L
                )
            } else {
                TempGuardState(
                    active = false,
                    enteredElapsedMs = 0L,
                    entryStreak = nextStreak,
                    highQpStreak = 0,
                    lastReleasedElapsedMs = state.lastReleasedElapsedMs
                )
            }
        }

        val nextHighQpStreak = if (avgQp >= 22) state.highQpStreak + 1 else 0
        val holdElapsedMs = (nowElapsedMs - state.enteredElapsedMs).coerceAtLeast(0L)
        val minHoldMet = holdElapsedMs >= MIN_HOLD_MS
        val headroomBelowExit = !headroomRatio.isFinite() || headroomRatio < exitHeadroomThreshold
        val cooledByVelocity = heatingVelocityCPerMin.isFinite() &&
            heatingVelocityCPerMin <= -0.35f &&
            isHeadroomUnavailableOrAtMost(headroomRatio, entryHeadroomThreshold)
        val highHeadroomHold = max(HIGH_HEADROOM_HOLD_THRESHOLD, entryHeadroomThreshold + 0.02f).coerceAtMost(0.95f)
        val highQpReleaseAllowed = nextHighQpStreak >= EXIT_QP_STREAK_TICKS &&
            isHeadroomUnavailableOrAtMost(headroomRatio, highHeadroomHold - 0.0001f)
        val shouldRelease = minHoldMet &&
            (headroomBelowExit || cooledByVelocity || highQpReleaseAllowed)
        return if (shouldRelease) {
            TempGuardState(lastReleasedElapsedMs = nowElapsedMs)
        } else {
            state.copy(
                active = true,
                entryStreak = 0,
                highQpStreak = nextHighQpStreak
            )
        }
    }

    fun shouldRestoreBitrateOnThermalCeilingRelease(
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

    fun computeThermalBitrateCeilingBps(
        maxConfiguredBps: Int,
        minAbrFloorBps: Int,
        native30FloorBps: Int,
        activeNegotiatedFps: Int,
        coolModeActive: Boolean,
        tempGuardActive: Boolean
    ): Int {
        val safeFloor = max(MIN_SAFE_BITRATE_BPS, minAbrFloorBps)
        return when {
            coolModeActive && activeNegotiatedFps > 30 ->
                max(safeFloor, (maxConfiguredBps * 65) / 100)
            coolModeActive -> {
                if (maxConfiguredBps > native30FloorBps) {
                    max(max(MIN_SAFE_BITRATE_BPS, native30FloorBps), (maxConfiguredBps * 75) / 100)
                } else {
                    max(MIN_SAFE_BITRATE_BPS, maxConfiguredBps)
                }
            }
            tempGuardActive ->
                max(safeFloor, (maxConfiguredBps * 85) / 100)
            else -> max(MIN_SAFE_BITRATE_BPS, maxConfiguredBps)
        }
    }

    fun shouldBlockManual30FpsRelease(
        requestingThrottleOff: Boolean,
        autoThermalActive: Boolean,
        currentThermalStatus: Int
    ): Boolean {
        return requestingThrottleOff &&
            autoThermalActive &&
            currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }
}

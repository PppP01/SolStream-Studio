/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.content.ComponentCallbacks2
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolStreamV167Tests {

    @Test
    fun local3dClarity2Tap_cancelsLinearRampsAndPreservesEdgeReliefAndHudGuard() {
        // 1. Flat wall and linear sky/lighting gradients stay exact 0.000 (zero phase shift)
        assertEquals(0.0f, GlShaderBank.computeLocalClarity2TapDeltaCpu(0.50f, 0.50f, 0.50f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarity2TapDeltaCpu(0.50f, 0.35f, 0.65f), 1e-6f)

        // 2. Dark shadow noise and sharp 1px white HUD text remain halo-free (exact 0.000)
        assertEquals(0.0f, GlShaderBank.computeLocalClarity2TapDeltaCpu(0.04f, 0.14f, 0.14f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarity2TapDeltaCpu(0.95f, 0.25f, 0.25f), 1e-6f)

        // 3. Medium-scale 3D edges pop gently (±0.045 max) and match the core clarity curve 1:1
        val brightEdge = GlShaderBank.computeLocalClarity2TapDeltaCpu(0.40f, 0.26f, 0.26f)
        assertTrue("2-tap bright 3D edge ($brightEdge) must lift gently in [0.025..0.035]", brightEdge in 0.025f..0.035f)
        assertEquals(GlShaderBank.computeLocalClarityDeltaCpu(0.40f, 0.26f), brightEdge, 1e-6f)

        val darkEdge = GlShaderBank.computeLocalClarity2TapDeltaCpu(0.30f, 0.44f, 0.44f)
        assertTrue("2-tap dark 3D edge ($darkEdge) must deepen gently in [-0.035..-0.025]", darkEdge in -0.035f..-0.025f)

        // 4. v1.6.8 65/35 Hybrid 360° Clarity: exact 0.000 on ramps/HUD/dark noise + recovers 45° ridge blind spot
        assertEquals(0.0f, GlShaderBank.computeLocalClarityHybridDeltaCpu(0.50f, 0.35f, 0.65f, 0.50f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarityHybridDeltaCpu(0.04f, 0.14f, 0.14f, 0.14f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarityHybridDeltaCpu(0.95f, 0.25f, 0.25f, 0.25f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarity2TapDeltaCpu(0.45f, 0.45f, 0.45f), 1e-6f)
        val diagRidgeHybrid = GlShaderBank.computeLocalClarityHybridDeltaCpu(0.45f, 0.45f, 0.45f, 0.325f)
        assertTrue("Hybrid 360° Clarity must lift 45° diagonal ridge ($diagRidgeHybrid) in [0.006..0.010]", diagRidgeHybrid in 0.006f..0.010f)
    }

    @Test
    fun videoPipelineV167_adaptivePacketPoolAndDownwardOnlyFallbackLadderAcrossAllResolutions() {
        // 1. Adaptive DirectByteBuffer pool saves ~3.1 MB per <=1080p encoder and scales up for 2K/4K
        assertEquals(262_144, SolVideoPipeline.resolveInitialPacketPoolSlotBytes(640))
        assertEquals(262_144, SolVideoPipeline.resolveInitialPacketPoolSlotBytes(848))
        assertEquals(262_144, SolVideoPipeline.resolveInitialPacketPoolSlotBytes(1280))
        assertEquals(262_144, SolVideoPipeline.resolveInitialPacketPoolSlotBytes(1920))
        assertEquals(786_432, SolVideoPipeline.resolveInitialPacketPoolSlotBytes(2560))
        assertEquals(786_432, SolVideoPipeline.resolveInitialPacketPoolSlotBytes(3840))

        // 2. Fallback ladder strictly steps downward for 720p/480p/360p (never upscales a failed 480p to 1080p)
        val fullEnc = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.test.hevc.encoder",
            supports4k60 = true,
            supports4k30 = true,
            supports1440p60 = true,
            supports1440p30 = true,
            supports1080p60 = true,
            supports1080p30 = true,
            supports720p60 = true,
            supports720p30 = true,
            supports480p = true,
            supports360p = true,
            supportsCbr = true,
            supportsVbr = true,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )

        val ladder720 = SolVideoPipeline.buildResolutionFallbackLadder(fullEnc, 1280, 720, 60)
        assertEquals(Triple(1280, 720, 60), ladder720[0])
        assertEquals(Triple(1280, 720, 30), ladder720[1])
        assertFalse("720p fallback must never upscale to 1080p+", ladder720.any { it.first > 1280 })

        val ladder480 = SolVideoPipeline.buildResolutionFallbackLadder(fullEnc, 854, 480, 30)
        assertEquals(Triple(854, 480, 30), ladder480[0])
        assertEquals(Triple(640, 360, 30), ladder480[1])
        assertEquals(Triple(1280, 720, 30), ladder480.last())
        assertFalse("480p fallback must never try 1080p", ladder480.contains(Triple(1920, 1080, 30)))
    }

    @Test
    fun mainActivityTrimMemory_triggersOnUiHiddenAndBackgroundOnly() {
        assertFalse(MainActivity.shouldTrimHiddenDashboardUi(0))
        assertFalse(MainActivity.shouldTrimHiddenDashboardUi(15))
        assertTrue(MainActivity.shouldTrimHiddenDashboardUi(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertTrue(MainActivity.shouldTrimHiddenDashboardUi(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
    }

    @Test
    fun streamServiceV167_10sHardwareHealthCadenceAnd30sBypassPdStartPromotion() {
        // 0. v1.6.8 90-second SolTempGuard™ minimum hold matches Stage 2 Cool Mode
        assertEquals(90_000L, SolStreamService.SOL_TEMP_GUARD_MIN_HOLD_MS)

        // 1. 10-second full hardware health poll gate
        assertTrue(SolStreamService.shouldPollFullHardwareHealth(0L, 2_000L))
        assertFalse(SolStreamService.shouldPollFullHardwareHealth(10_000L, 12_000L))
        assertFalse(
            SolStreamService.shouldPollFullHardwareHealth(
                10_000L,
                10_000L + SolStreamService.HARDWARE_HEALTH_POLL_INTERVAL_MS - 1L
            )
        )
        assertTrue(
            SolStreamService.shouldPollFullHardwareHealth(
                10_000L,
                10_000L + SolStreamService.HARDWARE_HEALTH_POLL_INTERVAL_MS
            )
        )

        // 2. 30-second Bypass PD start-label promotion corrects AC Fast Power -> Bypass PD without altering Battery
        assertTrue(
            SolStreamService.shouldPromoteStartPowerToBypassPd(
                currentStartLabel = "AC Fast Power",
                livePowerLabel = "Bypass Charging (USB-PD)",
                elapsedSinceStartMs = 10_000L
            )
        )
        assertTrue(
            SolStreamService.shouldPromoteStartPowerToBypassPd(
                currentStartLabel = "AC Fast Power",
                livePowerLabel = "Bypass Charging (USB-PD)",
                elapsedSinceStartMs = SolStreamService.BYPASS_PD_START_RECHECK_WINDOW_MS
            )
        )
        assertFalse(
            SolStreamService.shouldPromoteStartPowerToBypassPd(
                currentStartLabel = "AC Fast Power",
                livePowerLabel = "Bypass Charging (USB-PD)",
                elapsedSinceStartMs = SolStreamService.BYPASS_PD_START_RECHECK_WINDOW_MS + 1L
            )
        )
        assertFalse(
            SolStreamService.shouldPromoteStartPowerToBypassPd(
                currentStartLabel = "Battery",
                livePowerLabel = "Bypass Charging (USB-PD)",
                elapsedSinceStartMs = 10_000L
            )
        )
        assertFalse(
            SolStreamService.shouldPromoteStartPowerToBypassPd(
                currentStartLabel = "Bypass Charging (USB-PD)",
                livePowerLabel = "Bypass Charging (USB-PD)",
                elapsedSinceStartMs = 10_000L
            )
        )
    }

    @Test
    fun diagnosticsLoggerV167_versionAndAndroid17MemoryLimiterExitVerdicts() {
        assertEquals("v1.6.8", DiagnosticsLogger.ENGINE_VERSION)
        assertEquals(105.0f, DiagnosticsLogger.parseThermalZoneTempC(1050L), 0.01f)

        val memLimitSummary = DiagnosticsLogger.formatApplicationExitSummary(
            reason = DiagnosticsLogger.EXIT_REASON_OTHER,
            status = 0,
            pssKb = 220_160L,
            rssKb = 286_720L,
            description = "MemoryLimiter:AnonSwap",
            timestampMs = 0L
        )
        assertTrue("Must identify Android 17 Memory Limiter", memLimitSummary.contains("Android 17 Memory Limiter"))
        assertEquals(
            "Android 17 RAM Limit",
            DiagnosticsLogger.formatShortKillReasonBannerHint(
                DiagnosticsLogger.EXIT_REASON_OTHER,
                0,
                "MemoryLimiter:AnonSwap"
            )
        )
    }
}

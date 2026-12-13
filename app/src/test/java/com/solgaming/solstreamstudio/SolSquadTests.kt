/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio (private-squad) — Squad Voice Unit Tests
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

package com.solgaming.solstreamstudio

import com.solgaming.solstreamstudio.squad.SolSquadPrefs
import com.solgaming.solstreamstudio.squad.SolSquadVoiceEngine
import com.solgaming.solstreamstudio.squad.SquadVoiceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolSquadTests {

    @Test
    fun squadPrefs_sanitizesAppIdRoomCodeAndMasksSecretsCleanly() {
        val cleanId = SolSquadPrefs.sanitizeAppId("  abcd1234\u200Befgh5678\n")
        assertEquals("abcd1234efgh5678", cleanId)
        assertEquals("abcd••••5678", SolSquadPrefs.maskAppIdForDisplay(cleanId))
        assertEquals("Not Set", SolSquadPrefs.maskAppIdForDisplay("short"))

        assertEquals("SOL_MC-99_", SolSquadPrefs.sanitizeRoomName("  SOL MC-99!  "))
        assertEquals("", SolSquadPrefs.sanitizeRoomName("   "))

        assertFalse(SquadVoiceConfig(appId = "too_short", roomName = "SOL_1").isConfigured)
        assertFalse(SquadVoiceConfig(appId = cleanId, roomName = "").isConfigured)
        assertTrue(SquadVoiceConfig(appId = cleanId, roomName = "SOL_1").isConfigured)
    }

    @Test
    fun squadStatusLabelAndPcmFrameMath_match48kHzMono10msInvariant() {
        assertEquals(48_000, SolSquadVoiceEngine.SAMPLE_RATE)
        assertEquals(1, SolSquadVoiceEngine.CHANNELS)
        assertEquals(480, SolSquadVoiceEngine.MONO_SAMPLES_PER_10MS)
        assertEquals(960, SolSquadVoiceEngine.FRAME_BYTES)

        val unconfigured = SquadVoiceConfig()
        assertTrue(SolSquadPrefs.buildMaskedStatusLabel(unconfigured, active = false, remoteCount = 0).contains("Not configured"))

        val readyCfg = SquadVoiceConfig(appId = "abcd1234efgh5678", roomName = "SOL_MC")
        assertEquals(
            "Ready (SOL_MC • ID abcd••••5678)",
            SolSquadPrefs.buildMaskedStatusLabel(readyCfg, active = false, remoteCount = 0)
        )
        assertEquals(
            "Room SOL_MC • Waiting for friends...",
            SolSquadPrefs.buildMaskedStatusLabel(readyCfg, active = true, remoteCount = 0)
        )
        assertEquals(
            "Room SOL_MC • 1 friend connected",
            SolSquadPrefs.buildMaskedStatusLabel(readyCfg, active = true, remoteCount = 1)
        )
        assertEquals(
            "Room SOL_MC • 3 friends connected",
            SolSquadPrefs.buildMaskedStatusLabel(readyCfg, active = true, remoteCount = 3)
        )
    }

    @Test
    fun coolModeThermalFloor_clamps500kbpsTargetAt400kbpsInsteadOf325kbps() {
        val coolFloorBps = SolStreamService.computeThermalBitrateCeilingBps(
            maxConfiguredBps = 500_000,
            minAbrFloorBps = 400_000,
            native30FloorBps = 8_000_000,
            activeNegotiatedFps = 60,
            coolModeActive = true,
            tempGuardActive = false
        )
        assertEquals(400_000, coolFloorBps)
    }
}

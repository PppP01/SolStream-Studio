/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio (private-squad) — Squad Voice & AccessToken2 Unit Tests
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

package com.solgaming.solstreamstudio

import com.solgaming.solstreamstudio.squad.SolAgoraTokenBuilder
import com.solgaming.solstreamstudio.squad.SolSquadPrefs
import com.solgaming.solstreamstudio.squad.SolSquadVoiceEngine
import com.solgaming.solstreamstudio.squad.SquadVoiceConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.Inflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolSquadTests {

    @Test
    fun squadPrefs_sanitizesAppIdCertRoomCodeAndMasksSecretsCleanly() {
        val cleanId = SolSquadPrefs.sanitizeAppId("  abcd1234\u200Befgh5678\n")
        assertEquals("abcd1234efgh5678", cleanId)
        assertEquals("abcd••••5678", SolSquadPrefs.maskAppIdForDisplay(cleanId))
        assertEquals("Not Set", SolSquadPrefs.maskAppIdForDisplay("short"))

        val cleanCert = SolSquadPrefs.sanitizeCertificate(" 5cf21a3b\uFEFF99887766\t")
        assertEquals("5cf21a3b99887766", cleanCert)

        assertEquals("SOL_MC-99_", SolSquadPrefs.sanitizeRoomName("  SOL MC-99!  "))
        assertEquals("", SolSquadPrefs.sanitizeRoomName("   "))

        assertFalse(SquadVoiceConfig(appId = "too_short", roomName = "SOL_1").isConfigured)
        assertFalse(SquadVoiceConfig(appId = cleanId, roomName = "").isConfigured)
        assertTrue(SquadVoiceConfig(appId = cleanId, roomName = "SOL_1").isConfigured)
        assertFalse(SquadVoiceConfig(appId = cleanId, appCertificate = "", roomName = "SOL_1").hasCertificate)
        assertTrue(SquadVoiceConfig(appId = cleanId, appCertificate = cleanCert, roomName = "SOL_1").hasCertificate)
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
        val secureCfg = readyCfg.copy(appCertificate = "1122334455667788")
        assertEquals(
            "Ready (SOL_MC • ID abcd••••5678 • Secure Token Auto)",
            SolSquadPrefs.buildMaskedStatusLabel(secureCfg, active = false, remoteCount = 0)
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
    fun agoraTokenBuilder_returnsNullWithoutCertificate_andBuildsValid007BinaryTokenWithWildcardUid() {
        val appId = "970CA35de60c44645bbae8a215061b33"
        val cert = "5CFd2fd1755d40ecb72977518be15d3b"
        val channel = "SOL_9670"
        val issueTs = 1_765_640_000L
        val expire = 86_400
        val salt = 12_345_678

        // Blank certificate preserves App ID-only Testing Mode
        assertNull(SolAgoraTokenBuilder.buildRtcPublisherToken(appId, "", channel))

        val token = SolAgoraTokenBuilder.buildRtcPublisherToken(
            appId = appId,
            appCertificate = cert,
            channelName = channel,
            uid = 0L,
            expireSeconds = expire,
            issueTsSeconds = issueTs,
            saltOverride = salt
        )
        assertNotNull(token)
        assertTrue(token!!.startsWith("007"))

        val compressed = Base64.getDecoder().decode(token.substring(3))
        // RFC 1950 zlib header starts with 0x78
        assertEquals(0x78, compressed[0].toInt() and 0xFF)

        val raw = zlibDecompress(compressed)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

        val sigLen = bb.short.toInt() and 0xFFFF
        assertEquals(32, sigLen)
        val sigBytes = ByteArray(sigLen).also { bb.get(it) }

        val signingInfoStart = bb.position()
        val signingInfoBytes = raw.copyOfRange(signingInfoStart, raw.size)

        // Verify cryptographic signature independently
        val expectedKey = SolAgoraTokenBuilder.deriveSigningKey(cert, issueTs, salt)
        val expectedSig = SolAgoraTokenBuilder.hmacSha256(expectedKey, signingInfoBytes)
        assertArrayEquals(expectedSig, sigBytes)

        // Verify every packed field matches Agora AccessToken2 spec
        assertEquals(appId, readPrefixedString(bb))
        assertEquals(issueTs, bb.int.toLong() and 0xFFFF_FFFFL)
        assertEquals(expire, bb.int)
        assertEquals(salt, bb.int)
        assertEquals(1, bb.short.toInt() and 0xFFFF) // 1 service
        assertEquals(SolAgoraTokenBuilder.SERVICE_TYPE_RTC, bb.short.toInt() and 0xFFFF)
        assertEquals(4, bb.short.toInt() and 0xFFFF) // 4 publisher privileges
        for (expectedPriv in 1..4) {
            assertEquals(expectedPriv, bb.short.toInt() and 0xFFFF)
            assertEquals(expire, bb.int)
        }
        assertEquals(channel, readPrefixedString(bb))
        assertEquals("", readPrefixedString(bb)) // uid == 0 MUST be empty string ""
        assertEquals(0, bb.remaining())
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

    private fun readPrefixedString(bb: ByteBuffer): String {
        val len = bb.short.toInt() and 0xFFFF
        val bytes = ByteArray(len)
        bb.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun zlibDecompress(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(compressed.size * 2)
            val buf = ByteArray(1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) out.write(buf, 0, n) else break
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}

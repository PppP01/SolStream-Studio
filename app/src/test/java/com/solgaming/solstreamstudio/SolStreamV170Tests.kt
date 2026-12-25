/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class SolStreamV170Tests {

    // === BATCH 1 VIDEO: SOLCLARITY™ ULTRA 2.2 (MADHAVA FP16, OKLAB, AGX, SOLPULSE™, R2 DITHER) ===

    @Test
    fun solClarity22_fastSrgbAndExactLinearToSrgb_preserveEndpointsAndDarkShadows() {
        assertEquals(0.0f, GlShaderBank.fastSrgbToLinearCpu(0.0f), 1e-6f)
        assertEquals(1.0f, GlShaderBank.fastSrgbToLinearCpu(1.0f), 1e-5f)
        assertEquals(0.0f, GlShaderBank.exactLinearToSrgbCpu(0.0f), 1e-6f)
        assertEquals(1.0f, GlShaderBank.exactLinearToSrgbCpu(1.0f), 1e-4f)

        // Deep dark-cave values must NEVER drop negative or crush to zero
        val caveLin = 0.0005f
        val caveSrgb = GlShaderBank.exactLinearToSrgbCpu(caveLin)
        assertTrue("Exact linear->sRGB must preserve deep shadows ($caveSrgb > 0.006f)", caveSrgb > 0.006f)

        // Round-trip accuracy across [0.05..0.95]
        for (i in 1..19) {
            val s = i * 0.05f
            val rt = GlShaderBank.exactLinearToSrgbCpu(GlShaderBank.fastSrgbToLinearCpu(s))
            assertEquals("sRGB round-trip at $s", s, rt, 0.012f)
        }
    }

    @Test
    fun solClarity22_solPulseGainAndR2Dither_scaleIdenticallyFor16x9And9x16() {
        // Orientation-safe: 1920x1080 and 1080x1920 use short side S = 1080 -> identical gain
        val g1080Land = GlShaderBank.computeSolPulseGain(1920, 1080, avgQp = 14)
        val g1080Vert = GlShaderBank.computeSolPulseGain(1080, 1920, avgQp = 14)
        assertEquals(g1080Land, g1080Vert, 1e-5f)
        assertEquals(1.0f, g1080Land, 0.02f)

        // 360p scales down gently; 4K caps cleanly at 1.15f
        val g360 = GlShaderBank.computeSolPulseGain(640, 360, avgQp = 14)
        val g4k = GlShaderBank.computeSolPulseGain(3840, 2160, avgQp = 14)
        assertEquals(0.45f, g360, 0.01f)
        assertEquals(1.15f, g4k, 0.01f)

        // Closed-loop QP throttling: high QP (>= 24) smoothly dampens sharpening/clarity
        val gHighQp = GlShaderBank.computeSolPulseGain(1920, 1080, avgQp = 26)
        assertTrue("High QP 26 must dampen SolPulse gain ($gHighQp < 0.35f)", gHighQp in 0.25f..0.35f)
        assertEquals(1.0f, GlShaderBank.computeSolPulseGain(1920, 1080, avgQp = -1), 0.02f)

        // R2 Golden-Ratio dither stays strictly bounded inside ±0.5 LSB for both 8-bit SDR and 10-bit HDR10
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val dSdr = GlShaderBank.computeR2DitherOffsetCpu(x, y, isHdr10 = false)
                val dHdr = GlShaderBank.computeR2DitherOffsetCpu(x, y, isHdr10 = true)
                assertTrue(abs(dSdr) <= (0.5f / 255.0f) + 1e-6f)
                assertTrue(abs(dHdr) <= (0.5f / 1023.0f) + 1e-6f)
            }
        }
    }

    @Test
    fun solClarity22_agxHighlightRadiance_runsInSdrAndBypassesInHdr10() {
        val sdrFire = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 0.96f, 0.86f, 0.20f, isHdr10 = false)
        val hdrFire = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 0.96f, 0.86f, 0.20f, isHdr10 = true)
        assertTrue(
            "SDR AgX inset should roll bright highlights gently toward white (B=${sdrFire[2]} > HDR B=${hdrFire[2]})",
            sdrFire[2] > hdrFire[2] + 0.005f
        )

        // Pure white stays exact 1.000 in both SDR and HDR10
        val sdrWhite = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 1f, 1f, 1f, isHdr10 = false)
        val hdrWhite = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 1f, 1f, 1f, isHdr10 = true)
        assertEquals(1.0f, sdrWhite[0], 1e-4f)
        assertEquals(1.0f, hdrWhite[0], 1e-4f)
    }

    // === BATCH 1 VIDEO: SOLPHASELOCK™ 2.0 RATIONAL PTS & SOLEYE™ 16:9 / 9:16 HARDWARE ROI ===

    @Test
    fun solPhaseLock20_rationalPtsEliminates60FpsJitterAndSnapsAfterOsStalls() {
        var state = SolVideoPipeline.RationalPtsState()
        val startNs = 10_000_000L
        val (firstPts, s0) = SolVideoPipeline.computeRationalPtsNs(state, startNs, outputFps = 60)
        state = s0
        assertEquals(startNs, firstPts)

        var lastPts = firstPts
        for (i in 1..60) {
            // Simulate ±2.5 ms OS scheduler jitter on every wake-up
            val jitter = if ((i and 1) == 0) 2_500_000L else -2_500_000L
            val wallNow = startNs + ((i * 1_000_000_000L) / 60L) + jitter
            val (pts, nextState) = SolVideoPipeline.computeRationalPtsNs(state, wallNow, outputFps = 60)
            assertTrue("Rational PTS must remain strictly monotonic", pts > lastPts)
            lastPts = pts
            state = nextState
        }
        // Exactly 1.000000000s elapsed after 60 frames (0 ns truncation drift)
        assertEquals(startNs + 1_000_000_000L, lastPts)

        // 200 ms UFS/GC stall triggers clean forward snap (>65 ms threshold)
        val afterStallWall = lastPts + 200_000_000L
        val (snappedPts, _) = SolVideoPipeline.computeRationalPtsNs(state, afterStallWall, outputFps = 60)
        assertEquals(afterStallWall, snappedPts)
    }

    @Test
    fun solEyeRoi_targetsCenterStripAndLoupesIn9x16AndClearsOnOff() {
        assertTrue(
            SolVideoPipeline.buildSolEyeRoiRegions(1080, 1920, "OFF", isVerticalShorts = true).isEmpty()
        )

        val shortsRoi = SolVideoPipeline.buildSolEyeRoiRegions(
            width = 1080,
            height = 1920,
            mode = "AUTO",
            isVerticalShorts = true,
            shortsSharpScaleY = 0.35f,
            shortsTranslateY = 0.0f,
            hasActiveLoupes = true
        )
        assertTrue("9:16 Shorts ROI must include -4 gameplay strip", shortsRoi.any { it.qpOffset == -4 })
        assertTrue("9:16 Shorts ROI must include -3 Loupe band", shortsRoi.any { it.qpOffset == -3 })
        assertTrue("9:16 Shorts ROI must assign +3 to static borders", shortsRoi.any { it.qpOffset == +3 })

        for (r in shortsRoi) {
            assertTrue(r.left in 0 until r.right && r.right <= 1080)
            assertTrue(r.top in 0 until r.bottom && r.bottom <= 1920)
        }
        val legacySpec = SolVideoPipeline.formatLegacyRoiRectSpec(shortsRoi)
        assertTrue(legacySpec.contains("=-4;"))
        assertTrue(legacySpec.contains("=3;"))
    }

    // === BATCH 1 AUDIO: SOLLUXE™ 3.2 BREATH SUPPRESSOR, 16 KHZ AIR RESTORER, SOLPOCKET™, SOLLUFS™ & SOLSYNC™ ===

    @Test
    fun micDspBreathSuppressor_ducksUnvoicedHighFreqInhalesWhileKeepingVoicedSpeechClean() {
        assertTrue(MicDspProcessor.isBreathSuppressTriggered(highBandEnergy = 0.0005f, lowBandEnergy = 0.00001f, vadProb = 0.15f))
        assertFalse(MicDspProcessor.isBreathSuppressTriggered(highBandEnergy = 0.0005f, lowBandEnergy = 0.0005f, vadProb = 0.15f))
        assertFalse(MicDspProcessor.isBreathSuppressTriggered(highBandEnergy = 0.0005f, lowBandEnergy = 0.00001f, vadProb = 0.50f))

        val dsp = MicDspProcessor(48000).apply {
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "MALE",
                    voicePreset = "SOL_LUXE",
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    noiseGateEnabled = true,
                    micGainPercent = 100
                )
            )
        }
        // Feed 10 frames of pure unvoiced 4.5 kHz breath hiss
        repeat(10) { frameIdx ->
            val breath = FloatArray(480) { i ->
                val t = (frameIdx * 480 + i).toDouble() / 48000.0
                (0.035 * sin(2.0 * PI * 4500.0 * t)).toFloat()
            }
            dsp.processMonoFrameInPlace(breath, breath.size)
        }
        assertFalse("Unvoiced breath hiss must NOT falsely open speech VAD", dsp.vadSpeechActive)
        assertTrue("Breath suppressor must attenuate unvoiced inhale (>5 dB), was ${dsp.lastBreathAttenDb} dB", dsp.lastBreathAttenDb > 5.0f)

        // Follow with voiced speech: VAD opens and breath attenuation releases cleanly
        repeat(8) { frameIdx ->
            val speech = FloatArray(480) { i ->
                val t = (frameIdx * 480 + i).toDouble() / 48000.0
                (0.11 * sin(2.0 * PI * 140.0 * t) + 0.07 * sin(2.0 * PI * 420.0 * t)).toFloat()
            }
            dsp.processMonoFrameInPlace(speech, speech.size)
        }
        assertTrue("Voiced speech must open VAD cleanly", dsp.vadSpeechActive)
        assertTrue("Breath attenuation must release on voiced speech (<0.5 dB), was ${dsp.lastBreathAttenDb} dB", dsp.lastBreathAttenDb < 0.5f)
    }

    @Test
    fun micDsp16kHzAirRestorer_activatesStrictlyOn16kHzHalAndStaysOffOn48kHzOrBtSco() {
        val baseSettings = StreamSettings(
            voiceGenderProfile = "MALE",
            voicePreset = "SOL_LUXE",
            noiseSuppressMode = "OFF",
            rnnoiseLevel = 0,
            noiseGateEnabled = true,
            voiceEqEnabled = true,
            velvetWarmthEnabled = false,
            compressorEnabled = false,
            whisperLiftEnabled = false,
            slowAgcEnabled = false,
            deEsserEnabled = false,
            micGainPercent = 100
        )
        val dsp48 = MicDspProcessor(48000).apply {
            activeHalSampleRateHz = 48000
            applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
            applySettings(baseSettings)
        }
        val dsp16 = MicDspProcessor(48000).apply {
            activeHalSampleRateHz = 16000
            applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
            applySettings(baseSettings)
        }
        val dspBt16 = MicDspProcessor(48000).apply {
            activeHalSampleRateHz = 16000
            applyHardwareAcousticMode(HardwareAcousticMode.BLUETOOTH_SCO)
            applySettings(baseSettings)
        }

        var diffEnergy = 0f
        repeat(8) { frameIdx ->
            val input = FloatArray(480) { i ->
                val t = (frameIdx * 480 + i).toDouble() / 48000.0
                (0.10 * sin(2.0 * PI * 220.0 * t) + 0.05 * sin(2.0 * PI * 4800.0 * t)).toFloat()
            }
            val a = input.clone()
            val b = input.clone()
            val c = input.clone()
            dsp48.processMonoFrameInPlace(a, a.size)
            dsp16.processMonoFrameInPlace(b, b.size)
            dspBt16.processMonoFrameInPlace(c, c.size)
            if (frameIdx == 7) {
                for (i in a.indices) {
                    val d = b[i] - a[i]
                    diffEnergy += d * d
                }
            }
        }
        assertFalse(dsp48.airRestorerActive)
        assertTrue(dsp16.airRestorerActive)
        assertFalse("Bluetooth SCO must keep 16 kHz air restorer OFF to avoid hiss", dspBt16.airRestorerActive)
        assertTrue("16 kHz air restorer must synthesize clean high-band harmonic sheen", sqrt(diffEnergy / 480f) > 0.001f)
    }

    @Test
    fun solSyncMasterPllAndFifo_maintainDeadbandAndExact480SampleOutputBlocks() {
        assertEquals(0, SolDualAudioEngine.computeMasterPllDeltaSamples(0L, 0L))
        assertEquals(0, SolDualAudioEngine.computeMasterPllDeltaSamples(15_000L, 0L))
        assertEquals(0, SolDualAudioEngine.computeMasterPllDeltaSamples(-15_000L, 0L))
        assertEquals(1, SolDualAudioEngine.computeMasterPllDeltaSamples(22_000L, 0L))
        assertEquals(0, SolDualAudioEngine.computeMasterPllDeltaSamples(22_000L, 1L))
        assertEquals(-1, SolDualAudioEngine.computeMasterPllDeltaSamples(-22_000L, 2L))
        assertEquals(0, SolDualAudioEngine.computeMasterPllDeltaSamples(-22_000L, 3L))

        val fifo = SolMasterSyncFifo()
        val inL = FloatArray(480) { i -> (0.4 * sin(2.0 * PI * 440.0 * i / 48000.0)).toFloat() }
        val inR = inL.clone()
        val outL = FloatArray(480)
        val outR = FloatArray(480)

        // +1 slip: emits exact 480 frame and retains 1 sample in FIFO
        fifo.pushBlockWithSlip(inL, inR, 480, deltaSamples = 1)
        assertTrue(fifo.popFrame480(outL, outR))
        assertEquals(1, fifo.availableFrames())
        for (s in outL) assertTrue(s.isFinite() && abs(s) <= 0.45f)

        // -1 slip on fresh FIFO: retains 479 samples, waits until next frame to pop exact 480
        fifo.reset()
        fifo.pushBlockWithSlip(inL, inR, 480, deltaSamples = -1)
        assertFalse(fifo.popFrame480(outL, outR))
        assertEquals(479, fifo.availableFrames())
        fifo.pushBlockWithSlip(inL, inR, 480, deltaSamples = 0)
        assertTrue(fifo.popFrame480(outL, outR))
        assertEquals(479, fifo.availableFrames())
    }

    @Test
    fun solPocketDuckingSoftKneeTanhAndSolLufs_matchBroadcastMathTargets() {
        val (bbOff, pktOff) = SolDualAudioEngine.computeSolPocketDuckParams(0.0f)
        assertEquals(0.0f, bbOff, 1e-6f)
        assertEquals(0.0f, pktOff, 1e-6f)

        val (bb60, pkt60) = SolDualAudioEngine.computeSolPocketDuckParams(0.60f)
        assertEquals(0.30f, bb60, 1e-4f)
        assertEquals(0.4376f, pkt60, 0.005f) // Exact -5.0 dB vocal-pocket subtraction factor

        // Soft-knee tanh is exact linear <= -3 dBFS (0.7079) and strictly below -1.16 dBTP ceiling (0.875)
        assertEquals(0.50f, SolDualAudioEngine.applySoftKneeTanh(0.50f), 1e-6f)
        assertEquals(-0.50f, SolDualAudioEngine.applySoftKneeTanh(-0.50f), 1e-6f)
        val hotPos = SolDualAudioEngine.applySoftKneeTanh(2.0f)
        val hotNeg = SolDualAudioEngine.applySoftKneeTanh(-2.0f)
        assertTrue(hotPos in 0.71f..0.875f)
        assertEquals(-hotPos, hotNeg, 1e-6f)

        // ITU-R BS.1770-5 stereo LUFS calculation
        assertEquals(-90.0f, SolDualAudioEngine.computeKWeightedLufsDb(0.0), 1e-4f)
        assertEquals(-14.0f, SolDualAudioEngine.computeKWeightedLufsDb(0.04667), 0.15f)
    }

    @Test
    fun startupFastMicReclaimAndSourceCycler_fixPostLmkdDelayWith3StrikeCircuitBreaker() {
        // Confirmed OS silence at startup triggers fast 2s reclaim
        assertTrue(
            SolDualAudioEngine.shouldTriggerStartupFastMicReclaim(
                elapsedSinceStartMs = 3_000L,
                hasReceivedRealAudio = false,
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = 100,
                osReportedSilenced = true,
                startupReclaimAttempts = 0,
                elapsedSinceLastReclaimMs = 2_000L
            )
        )
        // Never restarts healthy silence (osReportedSilenced == false)
        assertFalse(
            SolDualAudioEngine.shouldTriggerStartupFastMicReclaim(
                elapsedSinceStartMs = 3_000L,
                hasReceivedRealAudio = false,
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = 200,
                osReportedSilenced = false,
                startupReclaimAttempts = 0,
                elapsedSinceLastReclaimMs = 5_000L
            )
        )
        // Anti-Raktabija 3-strike Circuit Breaker halts fast retries after 3 attempts
        assertFalse(
            SolDualAudioEngine.shouldTriggerStartupFastMicReclaim(
                elapsedSinceStartMs = 9_000L,
                hasReceivedRealAudio = false,
                consecutiveReadErrors = 20,
                consecutiveExactZeroFrames = 200,
                osReportedSilenced = true,
                startupReclaimAttempts = SolDualAudioEngine.STARTUP_FAST_RECLAIM_MAX_STRIKES,
                elapsedSinceLastReclaimMs = 3_000L
            )
        )
        // Once real mic audio arrives, startup fast-reclaim disarms permanently
        assertFalse(
            SolDualAudioEngine.shouldTriggerStartupFastMicReclaim(
                elapsedSinceStartMs = 4_000L,
                hasReceivedRealAudio = true,
                consecutiveReadErrors = 20,
                consecutiveExactZeroFrames = 200,
                osReportedSilenced = true,
                startupReclaimAttempts = 0,
                elapsedSinceLastReclaimMs = 3_000L
            )
        )

        // Source cycler rotates across 3 distinct AudioSources instead of retrying silenced VOICE_RECOGNITION
        val s0 = SolDualAudioEngine.resolveNextRecoveryAudioSource(0, 0, effectiveSpeakerAec = false)
        val s1 = SolDualAudioEngine.resolveNextRecoveryAudioSource(0, 1, effectiveSpeakerAec = false)
        val s2 = SolDualAudioEngine.resolveNextRecoveryAudioSource(0, 2, effectiveSpeakerAec = false)
        assertEquals(MediaRecorder.AudioSource.MIC, s0)
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, s1)
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, s2)
        assertNotEquals(s0, s1)
        assertNotEquals(s1, s2)
    }
}

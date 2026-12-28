/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.PowerManager
import android.view.WindowManager
import com.solgaming.solstreamstudio.benchmark.SolAppBenchmarker
import com.solgaming.solstreamstudio.diagnostics.SolSessionReportManager
import com.solgaming.solstreamstudio.security.SolSecurityShield
import com.solgaming.solstreamstudio.thermal.SolThermalGovernor
import com.solgaming.solstreamstudio.ui.DashboardDialogs
import com.solgaming.solstreamstudio.ui.DashboardSettingsHelper
import com.solgaming.solstreamstudio.video.SolVideoEncoderHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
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

        // Verify Madhava linear error (< 0.0025) & exact IEC round-trip across [0.05..0.95]
        for (i in 1..19) {
            val s = i * 0.05f
            val fastLin = GlShaderBank.fastSrgbToLinearCpu(s)
            val exactLin = if (s <= 0.04045f) s / 12.92f else ((s + 0.055) / 1.055).pow(2.4).toFloat()
            assertEquals("Fast sRGB->Linear error at $s", exactLin, fastLin, 0.0025f)
            val rt = GlShaderBank.exactLinearToSrgbCpu(fastLin)
            assertEquals("sRGB round-trip at $s", s, rt, if (i <= 2) 0.022f else 0.012f)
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
            val jitter = if ((i and 1) == 0) 2_500_000L else -2_500_000L
            val wallNow = startNs + ((i * 1_000_000_000L) / 60L) + jitter
            val (pts, nextState) = SolVideoPipeline.computeRationalPtsNs(state, wallNow, outputFps = 60)
            assertTrue("Rational PTS must remain strictly monotonic", pts > lastPts)
            lastPts = pts
            state = nextState
        }
        assertEquals(startNs + 1_000_000_000L, lastPts)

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
        repeat(10) { frameIdx ->
            val breath = FloatArray(480) { i ->
                val t = (frameIdx * 480 + i).toDouble() / 48000.0
                (0.035 * sin(2.0 * PI * 4500.0 * t)).toFloat()
            }
            dsp.processMonoFrameInPlace(breath, breath.size)
        }
        assertFalse("Unvoiced breath hiss must NOT falsely open speech VAD", dsp.vadSpeechActive)
        assertTrue("Breath suppressor must attenuate unvoiced inhale (>5 dB), was ${dsp.lastBreathAttenDb} dB", dsp.lastBreathAttenDb > 5.0f)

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

        fifo.pushBlockWithSlip(inL, inR, 480, deltaSamples = 1)
        assertTrue(fifo.popFrame480(outL, outR))
        assertEquals(1, fifo.availableFrames())
        for (s in outL) assertTrue(s.isFinite() && abs(s) <= 0.45f)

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
        assertEquals(0.4376f, pkt60, 0.005f)

        assertEquals(0.50f, SolDualAudioEngine.applySoftKneeTanh(0.50f), 1e-6f)
        assertEquals(-0.50f, SolDualAudioEngine.applySoftKneeTanh(-0.50f), 1e-6f)
        val hotPos = SolDualAudioEngine.applySoftKneeTanh(2.0f)
        val hotNeg = SolDualAudioEngine.applySoftKneeTanh(-2.0f)
        assertTrue(hotPos in 0.71f..0.875f)
        assertEquals(-hotPos, hotNeg, 1e-6f)

        assertEquals(-90.0f, SolDualAudioEngine.computeKWeightedLufsDb(0.0), 1e-4f)
        assertEquals(-14.0f, SolDualAudioEngine.computeKWeightedLufsDb(0.04667), 0.15f)
    }

    @Test
    fun startupFastMicReclaimAndSourceCycler_fixPostLmkdDelayWith3StrikeCircuitBreaker() {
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

        val s0 = SolDualAudioEngine.resolveNextRecoveryAudioSource(0, 0, effectiveSpeakerAec = false)
        val s1 = SolDualAudioEngine.resolveNextRecoveryAudioSource(0, 1, effectiveSpeakerAec = false)
        val s2 = SolDualAudioEngine.resolveNextRecoveryAudioSource(0, 2, effectiveSpeakerAec = false)
        assertEquals(MediaRecorder.AudioSource.MIC, s0)
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, s1)
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, s2)
        assertNotEquals(s0, s1)
        assertNotEquals(s1, s2)
    }

    // === BATCH 2: SOLTEMPGUARD™ 2.0, REPORT MANAGER, RGB_565, GHOST TOUCH-THROUGH & DIAGNOSTICS ===

    @Test
    fun solThermalGovernor_pidVelocityDampingBlocksCoolingThrottleAndDedupsTransitions() {
        val tracker = SolThermalGovernor.TempVelocityTracker()
        tracker.recordSample(0L, 38.0f)
        val risingVel = tracker.recordSample(30_000L, 38.6f)
        assertEquals(1.20f, risingVel, 0.05f)
        val coolingVel = tracker.recordSample(60_000L, 38.3f)
        assertEquals(-0.60f, coolingVel, 0.05f)
        // Sensor gap >50s clears stale velocity to 0.0f
        val afterGapVel = tracker.recordSample(120_000L, 38.3f)
        assertEquals(0.0f, afterGapVel, 1e-5f)

        val coolingBlocked = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(entryStreak = 2),
            nowElapsedMs = 20_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.92f,
            avgQp = 14,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 16_000_000,
            cushionedCeilingBps = 13_600_000,
            sendQueueFrames = 0,
            heatingVelocityCPerMin = -0.25f
        )
        assertFalse("Active cooling velocity must block SolTempGuard entry", coolingBlocked.active)

        val rapidEngaged = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(entryStreak = 2),
            nowElapsedMs = 20_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.86f,
            avgQp = 14,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 16_000_000,
            cushionedCeilingBps = 13_600_000,
            sendQueueFrames = 0,
            heatingVelocityCPerMin = 0.75f
        )
        assertTrue("Rapid heating must anticipate entry at 0.86 headroom", rapidEngaged.active)

        val trans = SolThermalGovernor.ThermalTransitionTracker()
        trans.reset(PowerManager.THERMAL_STATUS_NONE)
        assertFalse(trans.shouldLogTransition(PowerManager.THERMAL_STATUS_NONE))
        assertTrue(trans.shouldLogTransition(PowerManager.THERMAL_STATUS_LIGHT))
        assertFalse("Duplicate Light Warmth must be suppressed", trans.shouldLogTransition(PowerManager.THERMAL_STATUS_LIGHT))
        assertTrue("Cooling back to Normal (None) must be logged", trans.shouldLogTransition(PowerManager.THERMAL_STATUS_NONE))
        assertTrue(trans.shouldLogTransition(PowerManager.THERMAL_STATUS_LIGHT))

        assertEquals(12_000_000, SolThermalGovernor.arbitrateEffectiveBitrateBps(20_000_000, 12_000_000, 17_000_000))
        assertEquals(13_000_000, SolThermalGovernor.arbitrateEffectiveBitrateBps(20_000_000, 18_000_000, 13_000_000))
        assertEquals(400_000, SolThermalGovernor.arbitrateEffectiveBitrateBps(500_000, 200_000, 300_000))
    }

    @Test
    fun solThermalGovernor_stage2SevereNaNHeadroomAndBrokenHalPromotion_workSafely() {
        // 1. IEEE-754 NaN headroom must NEVER trap Cool Mode ON
        assertTrue(SolThermalGovernor.isHeadroomUnavailableOrAtMost(Float.NaN, 0.88f))
        assertTrue(SolThermalGovernor.isHeadroomUnavailableOrAtMost(-1.0f, 0.88f))
        assertFalse(SolThermalGovernor.isHeadroomUnavailableOrAtMost(0.95f, 0.88f))

        // 2. Broken OEM HAL stuck at NONE promotes safely when headroom confirms throttling
        assertEquals(
            PowerManager.THERMAL_STATUS_NONE,
            SolThermalGovernor.resolveEffectiveThermalStatus(PowerManager.THERMAL_STATUS_NONE, 0.85f)
        )
        assertEquals(
            PowerManager.THERMAL_STATUS_MODERATE,
            SolThermalGovernor.resolveEffectiveThermalStatus(PowerManager.THERMAL_STATUS_NONE, 0.96f)
        )
        assertEquals(
            PowerManager.THERMAL_STATUS_SEVERE,
            SolThermalGovernor.resolveEffectiveThermalStatus(PowerManager.THERMAL_STATUS_NONE, 1.06f)
        )
        assertEquals(
            PowerManager.THERMAL_STATUS_LIGHT,
            SolThermalGovernor.resolveEffectiveThermalStatus(PowerManager.THERMAL_STATUS_LIGHT, 1.06f)
        )

        val thresholds = SolThermalGovernor.DeviceHeadroomThresholds()
        // 3. Stage 2 engages CFR-Safe Cool Mode at SEVERE with exact 65% ceiling log (20M -> 13.0 Mbps)
        val engaged = SolThermalGovernor.evaluateStage2SevereTransition(
            state = SolThermalGovernor.Stage2ThermalState(),
            nowElapsedMs = 10_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            tempC = 43.8f,
            headroomRatio = 1.02f,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 20_000_000,
            minAbrFloorBps = 6_000_000,
            native30FloorBps = 12_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = true,
            companionPausedByThermal = false,
            canAutoDisableGpuSharpen = true
        )
        assertTrue(engaged.nextState.autoCoolMode60Active)
        assertEquals(true, engaged.syncPipelineCoolThrottle30)
        assertTrue(engaged.shouldDisableAutoGpuSharpen)
        assertFalse(engaged.shouldPauseCompanion)
        assertTrue(engaged.logMessage?.contains("13.0 Mbps") == true)

        // 4. CRITICAL pauses secondary companion
        val crit = SolThermalGovernor.evaluateStage2SevereTransition(
            state = engaged.nextState,
            nowElapsedMs = 20_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_CRITICAL,
            tempC = 45.0f,
            headroomRatio = 1.15f,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 20_000_000,
            minAbrFloorBps = 6_000_000,
            native30FloorBps = 12_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = true,
            companionPausedByThermal = false,
            canAutoDisableGpuSharpen = false
        )
        assertTrue(crit.shouldPauseCompanion)

        // 5. Sticky SEVERE recovery succeeds cleanly after 90s even when headroom is Float.NaN
        val cooledSticky = SolThermalGovernor.evaluateStage2SevereTransition(
            state = crit.nextState,
            nowElapsedMs = 10_000L + SolThermalGovernor.MIN_HOLD_MS,
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            tempC = 42.2f,
            headroomRatio = Float.NaN,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 20_000_000,
            minAbrFloorBps = 6_000_000,
            native30FloorBps = 12_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = true,
            companionPausedByThermal = true,
            canAutoDisableGpuSharpen = false
        )
        assertFalse(cooledSticky.nextState.autoCoolMode60Active)
        assertEquals(false, cooledSticky.syncPipelineCoolThrottle30)

        // 6. Sticky grace prevents immediate re-trigger while physical temp stays <= 43.3°C
        val duringGrace = SolThermalGovernor.evaluateStage2SevereTransition(
            state = cooledSticky.nextState,
            nowElapsedMs = 10_000L + SolThermalGovernor.MIN_HOLD_MS + 15_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            tempC = 42.9f,
            headroomRatio = Float.NaN,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 20_000_000,
            minAbrFloorBps = 6_000_000,
            native30FloorBps = 12_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = true,
            companionPausedByThermal = true,
            canAutoDisableGpuSharpen = false
        )
        assertFalse(duringGrace.nextState.autoCoolMode60Active)

        // 7. Cooling to LIGHT resumes paused companion
        val resumed = SolThermalGovernor.evaluateStage2SevereTransition(
            state = duringGrace.nextState,
            nowElapsedMs = 200_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
            tempC = 39.5f,
            headroomRatio = 0.72f,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 20_000_000,
            minAbrFloorBps = 6_000_000,
            native30FloorBps = 12_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = true,
            companionPausedByThermal = true,
            canAutoDisableGpuSharpen = false
        )
        assertTrue(resumed.shouldResumeCompanion)
    }

    @Test
    fun solSessionReportManager_atomicWriteExecutiveCardAndMemoryLimiterHints() {
        assertEquals(20, SolSessionReportManager.MAX_ARCHIVED_REPORTS)
        assertEquals(17, SolSessionReportManager.EXIT_REASON_MEMORY_LIMITER)

        val tmpDir = File(System.getProperty("java.io.tmpdir"), "sol_atomic_test_${System.nanoTime()}")
        try {
            val target = File(tmpDir, "reports_v2.json")
            val payload = "{\"status\":\"ok\",\"count\":20}"
            assertTrue(SolSessionReportManager.writeTextAtomically(target, payload))
            assertEquals(payload, target.readText(StandardCharsets.UTF_8))
            val leftoverTmp = tmpDir.listFiles()?.any { it.name.endsWith(".tmp") } ?: false
            assertFalse("Atomic write must not leave stray .tmp files", leftoverTmp)
        } finally {
            tmpDir.deleteRecursively()
        }

        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply {
            clear()
            set(2026, Calendar.DECEMBER, 25, 18, 0, 0)
        }
        val startMs = cal.timeInMillis
        val endMs = startMs + 90L * 60_000L
        val card = SolSessionReportManager.buildExecutiveCard(
            SolSessionReportManager.ExecutiveCardInput(
                appOrModeLabel = "Live Broadcast (CODM)",
                startMs = startMs,
                endMs = endMs,
                isIncompleteOrKilled = false,
                avgFps = 60,
                onePercentLowFps = 55,
                avgBitrateMbps = 14.5f,
                avgPowerWatts = 4.25f,
                powerSourceSummary = "Bypass Charging (USB-PD)",
                startTempC = 37.5f,
                peakTempC = 41.2f,
                worstThermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
                peakPssMb = 142
            ),
            timeZone = utc
        )
        assertTrue(card.contains("🟢 EXCELLENT"))
        assertTrue(card.contains("25 Dec 2026 • 06:00 PM – 07:30 PM (1h 30m)"))
        assertTrue(card.contains("FPS: 60 (1% Low: 55)"))
        assertTrue(card.contains("4.25 W"))

        val killedBadge = SolSessionReportManager.computeHealthBadge(true, PowerManager.THERMAL_STATUS_NONE, 0, 0)
        assertTrue(killedBadge.contains("OS KILLED"))

        val memLimiterHint = SolSessionReportManager.buildLowFootprintLmkdHint(
            reason = SolSessionReportManager.EXIT_REASON_MEMORY_LIMITER,
            rssKb = 82_000L,
            description = null
        )
        assertTrue(memLimiterHint.contains("Memory Limiter"))

        val tinyRssLmkdHint = SolSessionReportManager.buildLowFootprintLmkdHint(
            reason = SolSessionReportManager.EXIT_REASON_LOW_MEMORY,
            rssKb = 75_000L,
            description = "lmkd"
        )
        assertTrue(tinyRssLmkdHint.contains("<100 MB RSS"))

        val largeRssHint = SolSessionReportManager.buildLowFootprintLmkdHint(
            reason = SolSessionReportManager.EXIT_REASON_LOW_MEMORY,
            rssKb = 220_000L,
            description = "lmkd"
        )
        assertEquals("", largeRssHint)
    }

    @Test
    fun sceneAssetRgb565_pillGhostTouchFlags_andDiagnosticsV170Metrics_verifySafeguards() {
        // 1. SolSceneAssetStore RGB_565 guard: even-width opaque -> RGB_565; odd-width or transparent -> ARGB_8888
        assertEquals(Bitmap.Config.RGB_565, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.BRB_SCENE, 1920))
        assertEquals(Bitmap.Config.RGB_565, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.SHORTS_POSTER, 1080))
        assertEquals(Bitmap.Config.ARGB_8888, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.BRB_SCENE, 1081))
        assertEquals(Bitmap.Config.ARGB_8888, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.OVERLAY_PNG, 1920))
        assertEquals(Bitmap.Config.ARGB_8888, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE, 512))

        // 2. SolFloatingPillController Ghost Touch-Through & Android 12–18 <=0.75f obscuring opacity cap
        val normalFlags = SolFloatingPillController.resolvePillWindowFlags(ghostTouchThrough = false)
        val ghostFlags = SolFloatingPillController.resolvePillWindowFlags(ghostTouchThrough = true)
        assertEquals(0, normalFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertNotEquals(0, ghostFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertNotEquals(0, ghostFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        assertNotEquals(0, ghostFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        assertEquals(0.75f, SolFloatingPillController.clampCollapsedPillAlpha(0.97f), 1e-5f)
        assertEquals(0.38f, SolFloatingPillController.clampCollapsedPillAlpha(0.38f), 1e-5f)

        // 3. DiagnosticsLogger REASON_MEMORY_LIMITER (17), <100 MB RSS LMKD hint & session avg FPS / Watts
        assertEquals(17, DiagnosticsLogger.EXIT_REASON_MEMORY_LIMITER)
        val exit17 = DiagnosticsLogger.formatApplicationExitSummary(17, 0, 70_000L, 80_000L, null, 0L)
        assertTrue(exit17.contains("REASON_MEMORY_LIMITER"))
        assertEquals("Android 17 RAM Limit", DiagnosticsLogger.formatShortKillReasonBannerHint(17, 0, null))

        val tinyLmkd = DiagnosticsLogger.formatApplicationExitSummary(
            DiagnosticsLogger.EXIT_REASON_LOW_MEMORY, 0, 65_000L, 78_000L, "lmkd", 0L
        )
        assertTrue(tinyLmkd.contains("<100 MB RSS"))

        try {
            DiagnosticsLogger.resetSessionLifecycleForTests()
            DiagnosticsLogger.recordFpsSample(60)
            DiagnosticsLogger.recordFpsSample(58)
            assertEquals(59, DiagnosticsLogger.getSessionAverageFps())

            DiagnosticsLogger.recordPowerWattsSample(4.0f)
            DiagnosticsLogger.recordPowerWattsSample(5.0f)
            assertEquals(4.5f, DiagnosticsLogger.getSessionAveragePowerWatts(), 0.01f)
        } finally {
            DiagnosticsLogger.resetSessionLifecycleForTests()
        }
    }

    @Test
    fun weak4gAudioBudgetGuard_scalesOnly360p480pUnder1500KbpsAndPreservesYoutube320k() {
        assertEquals(96, SolStreamService.resolveWeak4gAudioBitrateKbps(256, videoShortSidePx = 360, videoBitrateKbps = 800))
        assertEquals(128, SolStreamService.resolveWeak4gAudioBitrateKbps(256, videoShortSidePx = 480, videoBitrateKbps = 1200))
        assertEquals(64, SolStreamService.resolveWeak4gAudioBitrateKbps(64, videoShortSidePx = 360, videoBitrateKbps = 800))
        assertEquals(320, SolStreamService.resolveWeak4gAudioBitrateKbps(320, videoShortSidePx = 480, videoBitrateKbps = 1500))
        assertEquals(320, SolStreamService.resolveWeak4gAudioBitrateKbps(320, videoShortSidePx = 1080, videoBitrateKbps = 1200))
        assertEquals(320, SolStreamService.resolveWeak4gAudioBitrateKbps(320, videoShortSidePx = 1440, videoBitrateKbps = 20000))
    }

    // === BATCH 3: SOLSHIELD™, SOLBENCH™ 1% LOW FPS, REAL-TIME WATTS, STORAGEGUARD™ & AV1+HDR10 ===

    @Test
    fun solSecurityShield_detectsHooksTracerAndProxyWithZeroFalseAlarmsOnDebugOrGameChat() {
        assertEquals(0, SolSecurityShield.parseTracerPidFromStatus("Name:\tsolstream\nTracerPid:\t0\nUid:\t10245"))
        assertEquals(9812, SolSecurityShield.parseTracerPidFromStatus("Name:\tsolstream\nTracerPid:\t9812\n"))

        val cleanMaps = "7a120000 r-xp /system/lib64/libc.so\n7b200000 r-xp /vendor/lib64/libGLESv3.so\n"
        assertTrue(SolSecurityShield.scanProcMapsForHooks(cleanMaps).isEmpty())

        val hookedMaps = "$cleanMaps\n7c300000 r-xp /data/local/tmp/frida-agent-64.so\n7d400000 r-xp /system/lib64/libzygisk.so"
        val hooks = SolSecurityShield.scanProcMapsForHooks(hookedMaps)
        assertTrue(hooks.contains("frida-agent"))
        assertTrue(hooks.contains("libzygisk"))

        // Debug builds with debugger attached stay CLEAR (zero dev false alarms)
        val debugReport = SolSecurityShield.evaluateIntegritySnapshot(
            SolSecurityShield.IntegritySnapshot(
                isDebuggableBuild = true,
                tracerPid = 4321,
                detectedHooks = emptyList(),
                apkCertMismatch = false,
                activeHttpProxy = null,
                userCaCertCount = 0,
                otherActiveMicSessions = 0
            )
        )
        assertEquals(SolSecurityShield.ThreatSeverity.CLEAR, debugReport.severity)
        assertFalse(debugReport.shouldTriggerBroadcastSlate)

        // Release build with ptrace or MITM proxy escalates to CRITICAL + triggers 2-stage broadcast slate
        val proxyReport = SolSecurityShield.evaluateIntegritySnapshot(
            SolSecurityShield.IntegritySnapshot(
                isDebuggableBuild = false,
                tracerPid = 0,
                detectedHooks = emptyList(),
                apkCertMismatch = false,
                activeHttpProxy = "192.168.1.50:8888",
                userCaCertCount = 0,
                otherActiveMicSessions = 0
            )
        )
        assertEquals(SolSecurityShield.ThreatSeverity.CRITICAL, proxyReport.severity)
        assertTrue(proxyReport.shouldTriggerBroadcastSlate)
        assertTrue(proxyReport.formatTacticalConsoleText().contains("SOLSHIELD™"))

        // User CA cert + concurrent CODM voice chat stays ADVISORY without interrupting live gameplay
        val advisoryReport = SolSecurityShield.evaluateIntegritySnapshot(
            SolSecurityShield.IntegritySnapshot(
                isDebuggableBuild = false,
                tracerPid = 0,
                detectedHooks = emptyList(),
                apkCertMismatch = false,
                activeHttpProxy = null,
                userCaCertCount = 1,
                otherActiveMicSessions = 1
            )
        )
        assertEquals(SolSecurityShield.ThreatSeverity.ADVISORY, advisoryReport.severity)
        assertFalse(advisoryReport.shouldTriggerBroadcastSlate)
    }

    @Test
    fun solAppBenchmarker_computesTrueFpsOnePercentLowAndExcludesStaticPauses() {
        val bench = SolAppBenchmarker()
        var tNs = 1_000_000_000L
        bench.frameEngine.recordFrameTimestampNs(tNs)

        // 98 smooth 60 FPS frames (~16.67 ms)
        repeat(98) {
            tNs += 16_666_667L
            bench.frameEngine.recordFrameTimestampNs(tNs)
        }
        // <2 ms SurfaceFlinger duplicate burst -> ignored
        tNs += 500_000L
        bench.frameEngine.recordFrameTimestampNs(tNs)
        // >250 ms static lobby pause -> excluded from FPS & 1% Low
        tNs += 600_000_000L
        bench.frameEngine.recordFrameTimestampNs(tNs)
        // 2 heavy 40 ms stutter frames (25 FPS)
        repeat(2) {
            tNs += 40_000_000L
            bench.frameEngine.recordFrameTimestampNs(tNs)
        }

        bench.recordPowerWatts(4.0f)
        bench.recordPowerWatts(5.0f)

        val summary = bench.buildSummary()
        assertEquals(100L, summary.frameMetrics.activeFrameCount)
        assertTrue("Avg FPS should be ~58, was ${summary.frameMetrics.sessionAvgFps}", summary.frameMetrics.sessionAvgFps in 56..60)
        assertEquals(25, summary.frameMetrics.onePercentLowFps)
        assertEquals(2.0f, summary.frameMetrics.severeJankPercent, 0.05f)
        assertEquals(4.5f, summary.avgPowerWatts, 0.01f)
        assertEquals(5.0f, summary.peakPowerWatts, 0.01f)
        assertTrue(summary.fpsPerWatt > 12.0f)
        assertTrue(summary.formatReportLine().contains("1% Low: 25 FPS"))
        assertTrue(summary.formatReportLine().contains("4.50 W"))
    }

    @Test
    fun codecProbeWattsAndStorageGuard_andKeystoreVaultAv1HdrAndWipe_workAccurately() {
        // 1. Real-time Watts auto-handles uA/mA and mV/uV, and returns -1f on USB-PD Bypass
        assertEquals(4.8f, CodecCapabilityProbe.computeRealTimePowerWatts(-1_200_000, 4000, isBypassCharging = false), 0.02f)
        assertEquals(4.8f, CodecCapabilityProbe.computeRealTimePowerWatts(-1200, 4000, isBypassCharging = false), 0.02f)
        assertEquals(4.8f, CodecCapabilityProbe.computeRealTimePowerWatts(1_200_000, 4_000_000, isBypassCharging = false), 0.02f)
        assertEquals(-1f, CodecCapabilityProbe.computeRealTimePowerWatts(50_000, 4000, isBypassCharging = true), 1e-5f)

        // 2. SolStorageGuard™ (<15% or <2 GB free UFS warning)
        val gb = 1024L * 1024L * 1024L
        val lowStorage = CodecCapabilityProbe.evaluateStorageHealth(10L * gb, 128L * gb)
        assertTrue(lowStorage.isLowStorage)
        assertEquals(8, lowStorage.freePercent)
        assertNotNull(lowStorage.warningBannerOrNull())

        val healthyStorage = CodecCapabilityProbe.evaluateStorageHealth(32L * gb, 128L * gb)
        assertFalse(healthyStorage.isLowStorage)
        assertEquals(25, healthyStorage.freePercent)
        assertNull(healthyStorage.warningBannerOrNull())

        val bannerWithLowStorage = LiveHardwareHealth(
            batteryTempC = 37.5f,
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroomRatio = 0.45f,
            socThermalLoadPercent = 45,
            availRamGb = 3.2f,
            totalRamGb = 8,
            isPluggedIn = false,
            powerSourceLabel = "Battery",
            powerWatts = 4.2f,
            storageFreePercent = 10,
            storageFreeGb = 12.8f
        ).toIdleStatusBanner()
        assertTrue(bannerWithLowStorage.contains("(4.2W)"))
        assertTrue(bannerWithLowStorage.contains("Low Storage (10% free)"))

        // 3. KeystoreVault AV1 + HDR10 -> HEVC auto-guard, control/BiDi sanitization & key byte zeroing
        val (ytFixed, ytChanged) = KeystoreVault.enforcePlatformLimits(
            StreamSettings(platformPreset = "YOUTUBE", codec = "AV1", hdr10Enabled = true)
        )
        assertTrue(ytChanged)
        assertEquals("HEVC", ytFixed.codec)
        assertTrue(ytFixed.hdr10Enabled)

        assertEquals("abcd-1234", KeystoreVault.sanitizeStreamKeyInput("  ab\u0000cd-\u202E1234\r\n\u200B "))

        val secretBuf = "secret-key-bytes".toByteArray(StandardCharsets.UTF_8)
        KeystoreVault.wipeByteArray(secretBuf)
        assertTrue(secretBuf.all { it == 0.toByte() })
    }

    // === BATCH 4 & VIDEO SPLIT: VERSION SYNC, CLIPBOARD GUARD, TIER CUSTOMIZATION & HDR10 PRE-FRAME-1 ===

    @Test
    fun batch4DashboardAndVersionSync_verifyClipboardGuardStorageTipTierLabelAndV170() {
        assertEquals("v1.7.0", DiagnosticsLogger.ENGINE_VERSION)

        // 1. Android Binder IPC clipboard safety guard (< 1 MB)
        val shortText = "Short session report"
        assertEquals(shortText, DashboardDialogs.truncateForClipboardSafely(shortText, maxChars = 2048))
        val oversized = "A".repeat(4000)
        val truncated = DashboardDialogs.truncateForClipboardSafely(oversized, maxChars = 1500)
        assertTrue(truncated.length <= 1500)
        assertTrue(truncated.contains("Truncated"))

        // 2. Storage-aware Samsung RAM Plus / UFS >85% alert
        val lowTip = DashboardDialogs.formatStorageAwareSamsungTip(storageFreePercent = 10, storageFreeGb = 12.4f)
        assertTrue(lowTip.contains("Low-Storage Alert"))
        val okTip = DashboardDialogs.formatStorageAwareSamsungTip(storageFreePercent = 30, storageFreeGb = 38.0f)
        assertFalse(okTip.contains("Low-Storage Alert"))

        // 3. Honest Active Tier "(Customized)" detection & AV1+HDR10 -> HEVC toggle routing
        val flagshipBase = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
            StreamSettings(),
            DeviceTier.FLAGSHIP,
            scan = null
        )
        assertFalse(DashboardSettingsHelper.isCustomizedFromTier(flagshipBase, DeviceTier.FLAGSHIP, scan = null))
        assertEquals("Flagship", DashboardSettingsHelper.formatActiveTierLabel(DeviceTier.FLAGSHIP, isCustomized = false))

        val customFlagship = flagshipBase.copy(fps = 30)
        assertTrue(DashboardSettingsHelper.isCustomizedFromTier(customFlagship, DeviceTier.FLAGSHIP, scan = null))
        assertEquals("Flagship (Customized)", DashboardSettingsHelper.formatActiveTierLabel(DeviceTier.FLAGSHIP, isCustomized = true))

        val hdrFromAv1 = DashboardSettingsHelper.computeHdr10Toggle(
            StreamSettings(platformPreset = "YOUTUBE", codec = "AV1", hdr10Enabled = false)
        )
        assertEquals("HEVC", hdrFromAv1.updated?.codec)
        assertEquals(true, hdrFromAv1.updated?.hdr10Enabled)
    }

    @Test
    fun solVideoEncoderHelper_resolveVerifiedHdr10Output_preservesHlgWhenOutputFormatOmitsKeysPreFrame1() {
        // Pre-frame-1 Exynos/Snapdragon encoders omit keys (-1) until INFO_OUTPUT_FORMAT_CHANGED -> trust Main10 HLG config
        assertTrue(SolVideoEncoderHelper.resolveVerifiedHdr10Output(tryHdrThisAttempt = true, reportedTransfer = -1, reportedProfile = -1))
        assertTrue(SolVideoEncoderHelper.resolveVerifiedHdr10Output(true, MediaFormat.COLOR_TRANSFER_HLG, -1))
        assertTrue(SolVideoEncoderHelper.resolveVerifiedHdr10Output(true, -1, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10))
        // Explicit SDR / 8-bit fallback must cleanly disable HDR10 EGL
        assertFalse(SolVideoEncoderHelper.resolveVerifiedHdr10Output(true, MediaFormat.COLOR_TRANSFER_SDR_VIDEO, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain))
        assertFalse(SolVideoEncoderHelper.resolveVerifiedHdr10Output(false, MediaFormat.COLOR_TRANSFER_HLG, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10))
    }

    // === POST-MARATHON LOG PATCH: 60s POST-RELEASE COOLDOWN, 5 MBPS FLOOR & LIVE 16 KHZ HAL HOT-SWITCH ===

    @Test
    fun solTempGuard20_enforces60sPostReleaseCooldownAnd5MbpsFloor() {
        assertEquals(5_000_000, SolThermalGovernor.MIN_TEMP_GUARD_BITRATE_BPS)
        assertEquals(60_000L, SolThermalGovernor.POST_RELEASE_COOLDOWN_MS)

        // 1. Mobile-data bitrates below 5.0 Mbps never trigger Stage 1 -15% cushioning
        val below5M = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(entryStreak = 2),
            nowElapsedMs = 20_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.92f,
            avgQp = 14,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 4_500_000,
            cushionedCeilingBps = 3_825_000,
            sendQueueFrames = 0
        )
        assertFalse("Bitrates below 5.0 Mbps must skip SolTempGuard cushioning", below5M.active)

        // 2. Bitrates >= 5.0 Mbps engage normally
        val engagedAt5M = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(entryStreak = 2),
            nowElapsedMs = 20_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.92f,
            avgQp = 14,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 5_000_000,
            cushionedCeilingBps = 4_250_000,
            sendQueueFrames = 0
        )
        assertTrue("Bitrates >= 5.0 Mbps must engage SolTempGuard normally", engagedAt5M.active)

        // 3. Dropping bitrate manually below 5.0 Mbps while cushioned releases immediately and starts cooldown
        val releasedByLowBitrate = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = engagedAt5M,
            nowElapsedMs = 30_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.92f,
            avgQp = 14,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 1_000_000,
            cushionedCeilingBps = 850_000,
            sendQueueFrames = 0
        )
        assertFalse(releasedByLowBitrate.active)
        assertEquals(30_000L, releasedByLowBitrate.lastReleasedElapsedMs)

        // 4. After 90s hold release, 60s post-release cooldown blocks 6-8s flat-temp ping-pong
        val releasedAfterHold = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(active = true, enteredElapsedMs = 10_000L),
            nowElapsedMs = 100_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.80f,
            avgQp = 14,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 11_900_000,
            cushionedCeilingBps = 11_900_000,
            sendQueueFrames = 0
        )
        assertFalse(releasedAfterHold.active)
        assertEquals(100_000L, releasedAfterHold.lastReleasedElapsedMs)

        // Multiple hot ticks inside 60s cooldown must stay blocked AND preserve lastReleasedElapsedMs
        var blocked = releasedAfterHold
        for (tickMs in listOf(106_000L, 108_000L, 110_000L, 158_000L)) {
            blocked = SolThermalGovernor.evaluateSolTempGuardTransition(
                state = blocked,
                nowElapsedMs = tickMs,
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                headroomRatio = 0.92f,
                avgQp = 14,
                severeCoolModeActive = false,
                isLiveScene = true,
                activeBitrateBps = 14_000_000,
                cushionedCeilingBps = 11_900_000,
                sendQueueFrames = 0
            )
            assertFalse("Re-entry must stay blocked during 60s cooldown at ${tickMs}ms", blocked.active)
            assertEquals(0, blocked.entryStreak)
            assertEquals(100_000L, blocked.lastReleasedElapsedMs)
        }

        // Once 60s cooldown elapses (t >= 160_000L), 3 consecutive hot ticks re-engage cleanly
        val s1 = SolThermalGovernor.evaluateSolTempGuardTransition(
            blocked, 160_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.92f, 14, false, true, 14_000_000, 11_900_000, 0
        )
        val s2 = SolThermalGovernor.evaluateSolTempGuardTransition(
            s1, 162_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.92f, 14, false, true, 14_000_000, 11_900_000, 0
        )
        val s3 = SolThermalGovernor.evaluateSolTempGuardTransition(
            s2, 164_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.92f, 14, false, true, 14_000_000, 11_900_000, 0
        )
        assertFalse(s1.active)
        assertFalse(s2.active)
        assertTrue("SolTempGuard must re-engage cleanly after 60s cooldown", s3.active)
        assertEquals(0L, s3.lastReleasedElapsedMs)
    }

    @Test
    fun solDualAudioEngine_liveHalRateAndStartupPtsSeeding_hotSwitch16kHzAirRestorer() {
        // 1. Live HAL sample-rate resolver clamps to capture rate and falls back safely on 0
        assertEquals(16000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 16000, captureSampleRateHz = 48000))
        assertEquals(48000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 48000, captureSampleRateHz = 48000))
        assertEquals(16000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 48000, captureSampleRateHz = 16000))
        assertEquals(48000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 0, captureSampleRateHz = 48000))

        // 2. Frame #0 PTS seeding aligns audio origin with post-video startup wall time (zero 300ms hop)
        assertEquals(0L, SolDualAudioEngine.computeInitialAudioFrameIndex(0L))
        assertEquals(0L, SolDualAudioEngine.computeInitialAudioFrameIndex(-5_000L))
        assertEquals(30L, SolDualAudioEngine.computeInitialAudioFrameIndex(300_000L))
        assertEquals(31L, SolDualAudioEngine.computeInitialAudioFrameIndex(315_000L))

        // 3. MicDspProcessor hot-switches Auto 16 kHz Air Restorer LIVE on 48k -> 16k -> 48k without re-applying settings
        val dsp = MicDspProcessor(48000).apply {
            activeHalSampleRateHz = 48000
            applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "MALE",
                    voicePreset = "SOL_LUXE",
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    voiceEqEnabled = true,
                    micGainPercent = 100
                )
            )
        }

        fun feedThreeVoicedFrames(offsetIdx: Int) {
            repeat(3) { f ->
                val frame = FloatArray(480) { i ->
                    val t = ((offsetIdx + f) * 480 + i).toDouble() / 48000.0
                    (0.10 * sin(2.0 * PI * 180.0 * t) + 0.05 * sin(2.0 * PI * 4200.0 * t)).toFloat()
                }
                dsp.processMonoFrameInPlace(frame, frame.size)
            }
        }

        feedThreeVoicedFrames(0)
        assertFalse("Air restorer must stay OFF at 48 kHz HAL", dsp.airRestorerActive)

        // Simulate mid-match CODM voice-chat HAL down-clock via AudioRecordingCallback
        dsp.activeHalSampleRateHz = 16000
        feedThreeVoicedFrames(3)
        assertTrue("Air restorer must hot-switch ON live when HAL drops to 16 kHz", dsp.airRestorerActive)

        // Simulate post-match HAL restore back to 48 kHz
        dsp.activeHalSampleRateHz = 48000
        feedThreeVoicedFrames(6)
        assertFalse("Air restorer must hot-switch OFF live when HAL returns to 48 kHz", dsp.airRestorerActive)
    }
}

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
import com.solgaming.solstreamstudio.video.SolColorLutBaker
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

    // === BATCH 1 VIDEO: SOLCLARITY™ (MADHAVA FP16, OKLAB, KHRONOS KANTI, SOLPULSE™, R2 DITHER) ===

    @Test
    fun solClarity22_fastSrgbAndExactLinearToSrgb_preserveEndpointsAndDarkShadows() {
        assertEquals(0.0f, GlShaderBank.fastSrgbToLinearCpu(0.0f), 1e-6f)
        assertEquals(1.0f, GlShaderBank.fastSrgbToLinearCpu(1.0f), 1e-5f)
        assertEquals(0.0f, GlShaderBank.exactLinearToSrgbCpu(0.0f), 1e-6f)
        assertEquals(1.0f, GlShaderBank.exactLinearToSrgbCpu(1.0f), 1e-4f)

        val caveLin = 0.0005f
        val caveSrgb = GlShaderBank.exactLinearToSrgbCpu(caveLin)
        assertTrue("Exact linear->sRGB must preserve deep shadows ($caveSrgb > 0.006f)", caveSrgb > 0.006f)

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
        val g1080Land = GlShaderBank.computeSolPulseGain(1920, 1080, avgQp = 14)
        val g1080Vert = GlShaderBank.computeSolPulseGain(1080, 1920, avgQp = 14)
        assertEquals(g1080Land, g1080Vert, 1e-5f)
        assertEquals(1.0f, g1080Land, 0.02f)

        val g360 = GlShaderBank.computeSolPulseGain(640, 360, avgQp = 14)
        val g4k = GlShaderBank.computeSolPulseGain(3840, 2160, avgQp = 14)
        assertEquals(0.45f, g360, 0.01f)
        assertEquals(1.15f, g4k, 0.01f)

        val gHighQp = GlShaderBank.computeSolPulseGain(1920, 1080, avgQp = 26)
        assertTrue("High QP 26 must dampen SolPulse gain ($gHighQp < 0.35f)", gHighQp in 0.25f..0.35f)
        assertEquals(1.0f, GlShaderBank.computeSolPulseGain(1920, 1080, avgQp = -1), 0.02f)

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
            "SDR highlight roll-off should glide bright highlights gently toward white (B=${sdrFire[2]} > HDR B=${hdrFire[2]})",
            sdrFire[2] > hdrFire[2] + 0.005f
        )

        val sdrWhite = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 1f, 1f, 1f, isHdr10 = false)
        val hdrWhite = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 1f, 1f, 1f, isHdr10 = true)
        assertEquals(1.0f, sdrWhite[0], 1e-4f)
        assertEquals(1.0f, hdrWhite[0], 1e-4f)
    }

    // === BATCH 1 VIDEO: SOLPHASELOCK™ 2.0 RATIONAL PTS & EVENT-DRIVEN SOLEYE™ -2/+2 ROI ===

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
        assertTrue("9:16 Shorts ROI must include -2 gameplay & Loupe strips", shortsRoi.count { it.qpOffset == -2 } >= 2)
        assertTrue("9:16 Shorts ROI must assign +2 to static borders", shortsRoi.any { it.qpOffset == +2 })

        for (r in shortsRoi) {
            assertTrue(r.left in 0 until r.right && r.right <= 1080)
            assertTrue(r.top in 0 until r.bottom && r.bottom <= 1920)
        }
        val legacySpec = SolVideoPipeline.formatLegacyRoiRectSpec(shortsRoi)
        assertTrue(legacySpec.contains("=-2;"))
        assertTrue(legacySpec.contains("=2;"))

        // Event-driven neutral 0-QP reset region, layout signature & strided 4 Hz QP sampling
        val neutralReset = SolVideoEncoderHelper.buildNeutralResetRoiRegion(1080, 1920)
        assertEquals(1, neutralReset.size)
        assertEquals(0, neutralReset[0].qpOffset)
        assertEquals(1080, neutralReset[0].right)
        assertEquals(1920, neutralReset[0].bottom)

        val sigLive = SolVideoEncoderHelper.buildRoiLayoutSignature(1080, 1920, "AUTO", true, 0.35f, 0.0f, true, isLiveScene = true)
        val sigBrb = SolVideoEncoderHelper.buildRoiLayoutSignature(1080, 1920, "AUTO", true, 0.35f, 0.0f, true, isLiveScene = false)
        assertNotEquals(sigLive, sigBrb)
        assertTrue(SolVideoPipeline.shouldPushEventDrivenRoi(sigLive, ""))
        assertFalse(SolVideoPipeline.shouldPushEventDrivenRoi(sigLive, sigLive))
        assertTrue(SolVideoPipeline.shouldPushEventDrivenRoi(sigBrb, sigLive))

        assertTrue(SolVideoPipeline.shouldSampleQpOnFrame(0L))
        assertFalse(SolVideoPipeline.shouldSampleQpOnFrame(1L))
        assertFalse(SolVideoPipeline.shouldSampleQpOnFrame(14L))
        assertTrue(SolVideoPipeline.shouldSampleQpOnFrame(15L))
        assertTrue(SolVideoPipeline.shouldSampleQpOnFrame(30L))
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
        assertTrue(SolThermalGovernor.isHeadroomUnavailableOrAtMost(Float.NaN, 0.88f))
        assertTrue(SolThermalGovernor.isHeadroomUnavailableOrAtMost(-1.0f, 0.88f))
        assertFalse(SolThermalGovernor.isHeadroomUnavailableOrAtMost(0.95f, 0.88f))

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
        assertEquals(Bitmap.Config.RGB_565, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.BRB_SCENE, 1920))
        assertEquals(Bitmap.Config.RGB_565, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.SHORTS_POSTER, 1080))
        assertEquals(Bitmap.Config.ARGB_8888, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.BRB_SCENE, 1081))
        assertEquals(Bitmap.Config.ARGB_8888, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.OVERLAY_PNG, 1920))
        assertEquals(Bitmap.Config.ARGB_8888, SolSceneAssetStore.resolvePreferredDecodeConfig(SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE, 512))

        val normalFlags = SolFloatingPillController.resolvePillWindowFlags(ghostTouchThrough = false)
        val ghostFlags = SolFloatingPillController.resolvePillWindowFlags(ghostTouchThrough = true)
        assertEquals(0, normalFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertNotEquals(0, ghostFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertNotEquals(0, ghostFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        assertNotEquals(0, ghostFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        assertEquals(0.75f, SolFloatingPillController.clampCollapsedPillAlpha(0.97f), 1e-5f)
        assertEquals(0.38f, SolFloatingPillController.clampCollapsedPillAlpha(0.38f), 1e-5f)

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

        repeat(98) {
            tNs += 16_666_667L
            bench.frameEngine.recordFrameTimestampNs(tNs)
        }
        tNs += 500_000L
        bench.frameEngine.recordFrameTimestampNs(tNs)
        tNs += 600_000_000L
        bench.frameEngine.recordFrameTimestampNs(tNs)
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
        assertEquals(4.8f, CodecCapabilityProbe.computeRealTimePowerWatts(-1_200_000, 4000, isBypassCharging = false), 0.02f)
        assertEquals(4.8f, CodecCapabilityProbe.computeRealTimePowerWatts(-1200, 4000, isBypassCharging = false), 0.02f)
        assertEquals(4.8f, CodecCapabilityProbe.computeRealTimePowerWatts(1_200_000, 4_000_000, isBypassCharging = false), 0.02f)
        assertEquals(-1f, CodecCapabilityProbe.computeRealTimePowerWatts(50_000, 4000, isBypassCharging = true), 1e-5f)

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
    fun batch4DashboardAndVersionSync_verifyClipboardGuardStorageTipTierLabelAndV171() {
        assertEquals("v1.7.1", DiagnosticsLogger.ENGINE_VERSION)

        val shortText = "Short session report"
        assertEquals(shortText, DashboardDialogs.truncateForClipboardSafely(shortText, maxChars = 2048))
        val oversized = "A".repeat(4000)
        val truncated = DashboardDialogs.truncateForClipboardSafely(oversized, maxChars = 1500)
        assertTrue(truncated.length <= 1500)
        assertTrue(truncated.contains("Truncated"))

        val lowTip = DashboardDialogs.formatStorageAwareSamsungTip(storageFreePercent = 10, storageFreeGb = 12.4f)
        assertTrue(lowTip.contains("Low-Storage Alert"))
        val okTip = DashboardDialogs.formatStorageAwareSamsungTip(storageFreePercent = 30, storageFreeGb = 38.0f)
        assertFalse(okTip.contains("Low-Storage Alert"))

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
        assertTrue(SolVideoEncoderHelper.resolveVerifiedHdr10Output(tryHdrThisAttempt = true, reportedTransfer = -1, reportedProfile = -1))
        assertTrue(SolVideoEncoderHelper.resolveVerifiedHdr10Output(true, MediaFormat.COLOR_TRANSFER_HLG, -1))
        assertTrue(SolVideoEncoderHelper.resolveVerifiedHdr10Output(true, -1, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10))
        assertFalse(SolVideoEncoderHelper.resolveVerifiedHdr10Output(true, MediaFormat.COLOR_TRANSFER_SDR_VIDEO, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain))
        assertFalse(SolVideoEncoderHelper.resolveVerifiedHdr10Output(false, MediaFormat.COLOR_TRANSFER_HLG, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10))
    }

    // === POST-MARATHON PATCH: 60s POST-RELEASE COOLDOWN, 5 MBPS FLOOR & LIVE 16 KHZ HAL HOT-SWITCH ===

    @Test
    fun solTempGuard20_enforces60sPostReleaseCooldownAnd5MbpsFloor() {
        assertEquals(5_000_000, SolThermalGovernor.MIN_TEMP_GUARD_BITRATE_BPS)
        assertEquals(60_000L, SolThermalGovernor.POST_RELEASE_COOLDOWN_MS)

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
        assertEquals(16000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 16000, captureSampleRateHz = 48000))
        assertEquals(48000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 48000, captureSampleRateHz = 48000))
        assertEquals(16000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 48000, captureSampleRateHz = 16000))
        assertEquals(48000, SolDualAudioEngine.resolveEffectiveHalSampleRateHz(reportedHalRateHz = 0, captureSampleRateHz = 48000))

        assertEquals(0L, SolDualAudioEngine.computeInitialAudioFrameIndex(0L))
        assertEquals(0L, SolDualAudioEngine.computeInitialAudioFrameIndex(-5_000L))
        assertEquals(30L, SolDualAudioEngine.computeInitialAudioFrameIndex(300_000L))
        assertEquals(31L, SolDualAudioEngine.computeInitialAudioFrameIndex(315_000L))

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

        dsp.activeHalSampleRateHz = 16000
        feedThreeVoicedFrames(3)
        assertTrue("Air restorer must hot-switch ON live when HAL drops to 16 kHz", dsp.airRestorerActive)

        dsp.activeHalSampleRateHz = 48000
        feedThreeVoicedFrames(6)
        assertFalse("Air restorer must hot-switch OFF live when HAL returns to 48 kHz", dsp.airRestorerActive)
    }

    // === v1.7.1: SOLCLARITY™ 3.0 (16x16x16 10-BIT 3D LUT), 43.8°C BACKSTOP, VAULT LOAD FIX & EXPORT ===

    @Test
    fun solClarity30_colorLutBaker_16x16x16Rgb10A2And256x16Strip_preserveEndpointsAndSkin() {
        assertEquals(16, SolColorLutBaker.LUT_SIZE)
        assertEquals(4096, SolColorLutBaker.LUT_VOXEL_COUNT)
        assertEquals(256, SolColorLutBaker.LUT_2D_STRIP_WIDTH)
        assertEquals(16, SolColorLutBaker.LUT_2D_STRIP_HEIGHT)

        // Exact GL_UNSIGNED_INT_2_10_10_10_REV bit packing
        assertEquals(3 shl 30, SolColorLutBaker.packRgb10A2(0.0, 0.0, 0.0))
        assertEquals((3 shl 30) or (1023 shl 20) or (1023 shl 10) or 1023, SolColorLutBaker.packRgb10A2(1.0, 1.0, 1.0))

        // Identity LUT detection
        assertTrue(SolColorLutBaker.isIdentityColorConfig("OFF", false, "NEUTRAL", false))
        assertFalse(SolColorLutBaker.isIdentityColorConfig("ANIME_KANTI", false, "NEUTRAL", false))
        assertFalse(SolColorLutBaker.isIdentityColorConfig("OFF", true, "NEUTRAL", false))
        assertFalse(SolColorLutBaker.isIdentityColorConfig("OFF", false, "GOLDEN", false))
        assertFalse(SolColorLutBaker.isIdentityColorConfig("OFF", false, "NEUTRAL", true))

        // Bake ES 3.0 10-bit 3D LUT & ES 2.0 256x16 RGBA8 strip and verify exact endpoints
        val es30Buf = SolColorLutBaker.createEs30LutIntBuffer()
        SolColorLutBaker.bakeEs30Lut10BitInto(es30Buf, "OFF", false, "NEUTRAL", false, isHdr10 = false)
        assertEquals(4096, es30Buf.remaining())
        assertEquals(3 shl 30, es30Buf.get(0))
        assertEquals((3 shl 30) or (1023 shl 20) or (1023 shl 10) or 1023, es30Buf.get(4095))

        val es20Buf = SolColorLutBaker.createEs20LutByteBuffer()
        SolColorLutBaker.bakeEs20StripRgba8Into(es20Buf, "OFF", false, "NEUTRAL", false, isHdr10 = false)
        assertEquals(16384, es20Buf.remaining())
        assertEquals(0, es20Buf.get(0).toInt() and 0xFF)
        assertEquals(0xFF, es20Buf.get(3).toInt() and 0xFF)
        assertEquals(0xFF, es20Buf.get(16380).toInt() and 0xFF)
        assertEquals(0xFF, es20Buf.get(16383).toInt() and 0xFF)

        // All 6 Cinema Grades preserve exact black (0,0,0) and exact white (1,1,1)
        for (grade in KeystoreVault.CINEMA_GRADE_ORDER) {
            val blk = SolColorLutBaker.evaluateColorFloat(0f, 0f, 0f, grade, true, "NEUTRAL", true, false)
            val wht = SolColorLutBaker.evaluateColorFloat(1f, 1f, 1f, grade, true, "NEUTRAL", true, false)
            assertEquals("Black R in $grade", 0.0f, blk[0], 1e-4f)
            assertEquals("Black G in $grade", 0.0f, blk[1], 1e-4f)
            assertEquals("Black B in $grade", 0.0f, blk[2], 1e-4f)
            assertEquals("White R in $grade", 1.0f, wht[0], 1e-4f)
            assertEquals("White G in $grade", 1.0f, wht[1], 1e-4f)
            assertEquals("White B in $grade", 1.0f, wht[2], 1e-4f)
        }

        // Warm Skin-Only Guard separation + RRR Blockbuster skin protection even with SolVivid™ 3.0 stacked
        assertTrue(SolColorLutBaker.computeSkinMaskDouble(0.76, 0.56, 0.44) > 0.75)
        assertTrue(SolColorLutBaker.computeSkinMaskDouble(0.85, 0.18, 0.15) < 0.05)
        assertTrue(SolColorLutBaker.computeSkinMaskDouble(0.90, 0.82, 0.15) < 0.05)

        val rrrSkin = SolColorLutBaker.evaluateColorFloat(0.76f, 0.56f, 0.44f, "BLOCKBUSTER", true, "NEUTRAL", false, false)
        assertTrue("RRR + Vivid skin must stay natural warm (R>G>B)", rrrSkin[0] > rrrSkin[1] && rrrSkin[1] > rrrSkin[2])

        // Anime Kanti deepens indigo-blue Chhaya shadows; Apsara Glow cleans skin midtones
        val animeShadow = SolColorLutBaker.evaluateColorFloat(0.20f, 0.20f, 0.20f, "ANIME_KANTI", false, "NEUTRAL", false, false)
        assertTrue("Anime Kanti must add cool indigo shadow depth (B > R)", animeShadow[2] > animeShadow[0] + 0.02f)

        val apsaraSkin = SolColorLutBaker.evaluateColorFloat(0.65f, 0.50f, 0.38f, "APSARA_GLOW", false, "NEUTRAL", false, false)
        assertTrue("Apsara Glow must keep warm clean skin midtones (R > G > B)", apsaraSkin[0] > apsaraSkin[1] && apsaraSkin[1] > apsaraSkin[2])
    }

    @Test
    fun solClarity30_6GradesWiring_syncsVaultPillAndDashboardLabels() {
        assertEquals(6, KeystoreVault.CINEMA_GRADE_ORDER.size)
        assertEquals(4.0f, GlShaderBank.resolveCinemaGradeUniform("ANIME_KANTI"), 1e-5f)
        assertEquals(5.0f, GlShaderBank.resolveCinemaGradeUniform("APSARA_GLOW"), 1e-5f)
        assertEquals("Grade:ANIME", SolFloatingPillController.formatCompactCinemaGradeTag("ANIME_KANTI"))
        assertEquals("Grade:GLOW", SolFloatingPillController.formatCompactCinemaGradeTag("APSARA_GLOW"))
        assertEquals("Cinema: Anime Kanti", MainActivity.formatCinemaGradeButtonLabel("ANIME_KANTI"))
        assertEquals("Cinema: Apsara Glow", MainActivity.formatCinemaGradeButtonLabel("APSARA_GLOW"))
    }

    @Test
    fun solThermalGovernor_438CPhysicalBackstopAndHighHeadroomQpHold_preventThermalCreep() {
        val thresholds = SolThermalGovernor.DeviceHeadroomThresholds()
        // 1. Battery at 43.9°C + 0.94 headroom while OEM HAL lags at MODERATE: waits 30s dwell before engaging
        val tick0 = SolThermalGovernor.evaluateStage2SevereTransition(
            state = SolThermalGovernor.Stage2ThermalState(),
            nowElapsedMs = 100_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            tempC = 43.9f,
            headroomRatio = 0.94f,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 14_000_000,
            minAbrFloorBps = 4_900_000,
            native30FloorBps = 8_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = false,
            companionPausedByThermal = false,
            canAutoDisableGpuSharpen = false
        )
        assertFalse("Must not fire before 30s dwell", tick0.nextState.autoCoolMode60Active)
        assertEquals(100_000L, tick0.nextState.physicalHotSinceElapsedMs)

        val tick20 = SolThermalGovernor.evaluateStage2SevereTransition(
            state = tick0.nextState,
            nowElapsedMs = 120_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            tempC = 44.0f,
            headroomRatio = 0.95f,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 14_000_000,
            minAbrFloorBps = 4_900_000,
            native30FloorBps = 8_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = false,
            companionPausedByThermal = false,
            canAutoDisableGpuSharpen = false
        )
        assertFalse("Must still dwell at 20s", tick20.nextState.autoCoolMode60Active)

        val tick30 = SolThermalGovernor.evaluateStage2SevereTransition(
            state = tick20.nextState,
            nowElapsedMs = 130_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            tempC = 44.0f,
            headroomRatio = 0.95f,
            thresholds = thresholds,
            activeNegotiatedFps = 60,
            maxConfiguredBitrateBps = 14_000_000,
            minAbrFloorBps = 4_900_000,
            native30FloorBps = 8_000_000,
            manualCoolModeEnabled = false,
            hasCompanionTarget = false,
            companionPausedByThermal = false,
            canAutoDisableGpuSharpen = false
        )
        assertTrue("43.8°C physical backstop must engage Cool Mode at 30s", tick30.nextState.autoCoolMode60Active)
        assertTrue(tick30.nextState.engagedByPhysicalBackstop)
        assertEquals(true, tick30.syncPipelineCoolThrottle30)

        // 2. High-headroom (>=93%) holds SolTempGuard cushion during brief QP >= 22 gunfights
        val heldUnder95 = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(active = true, enteredElapsedMs = 10_000L, highQpStreak = 2),
            nowElapsedMs = 110_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.95f,
            avgQp = 24,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 11_900_000,
            cushionedCeilingBps = 11_900_000,
            sendQueueFrames = 0
        )
        assertTrue("High headroom (>=93%) must hold SolTempGuard cushion on QP >= 22", heldUnder95.active)

        val releasedUnder90 = SolThermalGovernor.evaluateSolTempGuardTransition(
            state = SolThermalGovernor.TempGuardState(active = true, enteredElapsedMs = 10_000L, highQpStreak = 2),
            nowElapsedMs = 110_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.90f,
            avgQp = 24,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 11_900_000,
            cushionedCeilingBps = 11_900_000,
            sendQueueFrames = 0
        )
        assertFalse("Moderate headroom (<93%) must still allow sustained QP >= 22 release", releasedUnder90.active)
    }

    @Test
    fun solStreamService_400msCoolModeDebounce_andAudioEngine5MinHalLogThrottle() {
        assertTrue(SolStreamService.shouldAcceptManualCoolModeToggle(nowElapsedMs = 1_000L, lastToggleElapsedMs = 0L))
        assertFalse(SolStreamService.shouldAcceptManualCoolModeToggle(nowElapsedMs = 1_250L, lastToggleElapsedMs = 1_000L))
        assertTrue(SolStreamService.shouldAcceptManualCoolModeToggle(nowElapsedMs = 1_400L, lastToggleElapsedMs = 1_000L))

        assertTrue(SolDualAudioEngine.shouldLogMicHalShift(nowMonoMs = 10_000L, lastLogMonoMs = 0L))
        assertFalse(SolDualAudioEngine.shouldLogMicHalShift(nowMonoMs = 200_000L, lastLogMonoMs = 10_000L))
        assertTrue(SolDualAudioEngine.shouldLogMicHalShift(nowMonoMs = 310_000L, lastLogMonoMs = 10_000L))
    }

    @Test
    fun mainActivity_keyVaultStartupLoadAndSaveGuards_preventBlankOverwrite() {
        // Unlocked startup with initially-enabled blank EditTexts MUST load saved Keystore secrets
        assertTrue(
            MainActivity.shouldLoadVaultFieldsFromKeystore(
                isVaultLocked = false,
                fieldsAlreadyPopulated = false,
                primaryFieldEnabled = true
            )
        )
        // Once populated & enabled, do not clobber in-progress edits on resume
        assertFalse(
            MainActivity.shouldLoadVaultFieldsFromKeystore(
                isVaultLocked = false,
                fieldsAlreadyPopulated = true,
                primaryFieldEnabled = true
            )
        )
        // Locked vault never populates or persists plaintext fields
        assertFalse(MainActivity.shouldLoadVaultFieldsFromKeystore(true, false, false))
        assertFalse(MainActivity.shouldPersistVaultKeyFields(isVaultLocked = true, fieldsAlreadyPopulated = true))
        // Unpopulated fields never overwrite saved Keystore secrets
        assertFalse(MainActivity.shouldPersistVaultKeyFields(isVaultLocked = false, fieldsAlreadyPopulated = false))
        assertTrue(MainActivity.shouldPersistVaultKeyFields(isVaultLocked = false, fieldsAlreadyPopulated = true))
    }

    @Test
    fun diagnosticsAndDialogs_honestBypassWattsAndDownloadsTxtExportName() {
        // Bypass PD dominating session (>=50% ticks) suppresses misleading trickle-charge Watts
        assertEquals(
            -1f,
            DiagnosticsLogger.resolveEffectiveReportPowerWatts(
                avgPowerWatts = 1.45f,
                bypassTicks = 80L,
                totalTicks = 100L,
                powerWattsSampleCount = 5L,
                lastPowerLabel = "Bypass Charging (USB-PD)"
            ),
            1e-5f
        )
        // Sparse (<3) transition samples ending in Bypass also suppress misleading Watts
        assertEquals(
            -1f,
            DiagnosticsLogger.resolveEffectiveReportPowerWatts(
                avgPowerWatts = 1.96f,
                bypassTicks = 1L,
                totalTicks = 4L,
                powerWattsSampleCount = 2L,
                lastPowerLabel = "Bypass Charging (USB-PD)"
            ),
            1e-5f
        )
        // Pure battery session keeps true average Watts intact
        assertEquals(
            4.25f,
            DiagnosticsLogger.resolveEffectiveReportPowerWatts(
                avgPowerWatts = 4.25f,
                bypassTicks = 0L,
                totalTicks = 50L,
                powerWattsSampleCount = 50L,
                lastPowerLabel = "Battery"
            ),
            1e-4f
        )

        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply {
            clear()
            set(2026, Calendar.DECEMBER, 31, 14, 5, 9)
        }
        val fileName = DashboardDialogs.buildExportReportFileName(
            prefix = "SolStream All 20 Sessions!",
            nowMs = cal.timeInMillis,
            timeZone = utc
        )
        assertEquals("SolStream_All_20_Sessions_20261231_140509.txt", fileName)
    }
}

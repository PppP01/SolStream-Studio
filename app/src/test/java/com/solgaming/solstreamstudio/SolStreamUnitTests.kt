/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.PowerManager
import com.pedro.common.VideoCodec
import com.solgaming.solstreamstudio.recorder.SolHudAndQrRenderer
import com.solgaming.solstreamstudio.ui.DashboardDialogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class SolStreamUnitTests {

    @Test
    fun ingestUrlNormalizer_addsDefaultTlsPort443AndFixesYoutubeTypo() {
        val raw = "rtmps://a.rtmp.youtube.com/live2/"
        val normalized = KeystoreVault.normalizeIngestUrl(raw)
        assertEquals("rtmps://a.rtmps.youtube.com:443/live2", normalized)
    }

    @Test
    fun ingestUrlNormalizer_preservesQueryParametersCleanly() {
        val raw = "rtmps://b.rtmps.youtube.com/live2?backup=1"
        val normalized = KeystoreVault.normalizeIngestUrl(raw)
        assertEquals("rtmps://b.rtmps.youtube.com:443/live2?backup=1", normalized)
    }

    @Test
    fun joinUrlAndStreamKey_insertsKeyBeforeQueryString() {
        val base = "rtmps://b.rtmps.youtube.com:443/live2?backup=1"
        val joined = KeystoreVault.joinUrlAndStreamKey(base, "abcd-1234-efgh")
        assertEquals("rtmps://b.rtmps.youtube.com:443/live2/abcd-1234-efgh?backup=1", joined)
    }

    @Test
    fun deriveYoutubeBackupUrl_convertsPrimaryToBServerWithBackupFlag() {
        val primary = "rtmps://a.rtmps.youtube.com:443/live2/sol-key-999"
        val backup = KeystoreVault.deriveYoutubeBackupUrl(primary)
        assertEquals("rtmps://b.rtmps.youtube.com:443/live2/sol-key-999?backup=1", backup)

        val twitch = "rtmps://live.twitch.tv:443/app/live_123"
        assertNull(KeystoreVault.deriveYoutubeBackupUrl(twitch))
    }

    @Test
    fun physicalRamNormalizer_mapsKernelReportedBytesToMarketingTier() {
        val bytes8GbPhone = 7_520_000_000L
        val bytes12GbPhone = 11_300_000_000L
        val bytes16GbPhone = 15_100_000_000L
        assertEquals(8, CodecCapabilityProbe.normalizePhysicalRamGb(bytes8GbPhone))
        assertEquals(12, CodecCapabilityProbe.normalizePhysicalRamGb(bytes12GbPhone))
        assertEquals(16, CodecCapabilityProbe.normalizePhysicalRamGb(bytes16GbPhone))
    }

    @Test
    fun macroblockDimensionAlignment_rounds480pTo16PixelHardwareBoundary() {
        val report = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.exynos.hevc.encoder",
            supports1440p60 = true,
            supports1080p60 = true,
            supportsCbr = true,
            supportsVbr = true,
            widthAlignment = 16,
            heightAlignment = 16,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true,
            advertisedByMetadata = true
        )
        val (alignedW, alignedH) = report.alignDimensions(854, 480)
        assertEquals(0, alignedW % 16)
        assertEquals(0, alignedH % 16)
        assertEquals(848, alignedW)
        assertEquals(480, alignedH)
    }

    @Test
    fun realEncodedFrameCheck_rejectsCsdConfigBuffersAndAcceptsRealFrames() {
        val csdFlag = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        val keyFrameFlag = MediaCodec.BUFFER_FLAG_KEY_FRAME
        assertFalse(CodecCapabilityProbe.isRealEncodedFrameOutput(0, 64, csdFlag))
        assertFalse(CodecCapabilityProbe.isRealEncodedFrameOutput(-1, 1024, 0))
        assertFalse(CodecCapabilityProbe.isRealEncodedFrameOutput(0, 0, 0))
        assertTrue(CodecCapabilityProbe.isRealEncodedFrameOutput(0, 4096, keyFrameFlag))
        assertTrue(CodecCapabilityProbe.isRealEncodedFrameOutput(1, 1200, 0))
    }

    @Test
    fun probeTargetSelector_supportsAllTiersDownTo720p30And480pAnd360p() {
        val (w1, h1, fps1) = CodecCapabilityProbe.selectValidProbeTarget(
            ok1440p60 = false,
            ok1440p30 = true,
            ok1080p60 = true,
            ok1080p30 = true,
            ok720p60 = true
        )
        assertEquals(1920, w1)
        assertEquals(1080, h1)
        assertEquals(60, fps1)

        val (w2, h2, fps2) = CodecCapabilityProbe.selectValidProbeTarget(
            ok1440p60 = false,
            ok1440p30 = false,
            ok1080p60 = false,
            ok1080p30 = false,
            ok720p60 = false,
            ok720p30 = true,
            ok480p = true,
            ok360p = true
        )
        assertEquals(1280, w2)
        assertEquals(720, h2)
        assertEquals(30, fps2)

        val (w3, h3, fps3) = CodecCapabilityProbe.selectValidProbeTarget(
            ok1440p60 = false,
            ok1440p30 = false,
            ok1080p60 = false,
            ok1080p30 = false,
            ok720p60 = false,
            ok720p30 = false,
            ok480p = true,
            ok360p = true,
            aligned480W = 848,
            aligned480H = 480
        )
        assertEquals(848, w3)
        assertEquals(480, h3)
        assertEquals(30, fps3)
    }

    @Test
    fun encoderCandidateScoring_prioritizesRealEncodeOverSurfaceConfigureAndMetadataOnly() {
        val metadataOnly = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.exynos.hevc.encoder",
            supports1440p60 = true,
            supports1080p60 = true,
            supportsCbr = true,
            supportsVbr = true,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = false,
            verifiedRealEncode = false,
            advertisedByMetadata = true
        )
        val surfaceVerified = metadataOnly.copy(verifiedSurfaceConfigure = true)
        val realEncodeVerified = surfaceVerified.copy(verifiedRealEncode = true)

        val sMeta = CodecCapabilityProbe.scoreEncoderCandidate(metadataOnly)
        val sSurf = CodecCapabilityProbe.scoreEncoderCandidate(surfaceVerified)
        val sReal = CodecCapabilityProbe.scoreEncoderCandidate(realEncodeVerified)

        assertTrue(sSurf > sMeta)
        assertTrue(sReal > sSurf)
    }

    @Test
    fun resolutionFallbackLadder_stepsDownCleanlyFrom1440p60To360p() {
        val report = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.exynos.hevc.encoder",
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
        val ladder = SolVideoPipeline.buildResolutionFallbackLadder(report, 2560, 1440, 60)
        assertEquals(Triple(2560, 1440, 60), ladder.first())
        assertTrue(ladder.contains(Triple(1920, 1080, 60)))
        assertTrue(ladder.contains(Triple(1280, 720, 30)))
        assertEquals(Triple(640, 360, 30), ladder.last())
    }

    @Test
    fun sessionGenerationGuard_blocksStaleOrStoppedRtmpCallbacks() {
        assertTrue(SolStreamService.shouldAcceptConnectionCallback(true, 5L, 5L, false))
        assertFalse(SolStreamService.shouldAcceptConnectionCallback(false, 5L, 5L, false))
        assertFalse(SolStreamService.shouldAcceptConnectionCallback(true, 4L, 5L, false))
        assertFalse(SolStreamService.shouldAcceptConnectionCallback(true, 5L, 5L, true))
    }

    @Test
    fun abrRecoveryGate_requiresAtLeastOneValidQueueMetricBeforeStepUp() {
        assertFalse(SolStreamService.isQueueCalmForAbrRecovery(-1, -1L, 0))
        assertFalse(SolStreamService.isQueueCalmForAbrRecovery(2, 10_000L, 1))
        assertFalse(SolStreamService.isQueueCalmForAbrRecovery(12, 50_000L, 0))
        assertTrue(SolStreamService.isQueueCalmForAbrRecovery(3, 80_000L, 0))
        assertTrue(SolStreamService.isQueueCalmForAbrRecovery(2, -1L, 0))
    }

    @Test
    fun diagnosticsBitrateTracker_computesAccurateSessionAverage() {
        try {
            DiagnosticsLogger.resetSessionLifecycleForTests()
            DiagnosticsLogger.recordBitrateSample(20_000)
            DiagnosticsLogger.recordBitrateSample(16_000)
            DiagnosticsLogger.recordBitrateSample(18_000)
            assertEquals(18_000, DiagnosticsLogger.lastBitrateKbps)
            assertEquals(18_000, DiagnosticsLogger.getSessionAverageBitrateKbps())
        } finally {
            DiagnosticsLogger.resetSessionLifecycleForTests()
        }
    }

    @Test
    fun genderMatchedHpfCoordinator_resolves55Male68Neutral85FemaleAndPreservesManualHpf() {
        assertEquals(55, KeystoreVault.resolveDefaultHpfForProfile("MALE"))
        assertEquals(68, KeystoreVault.resolveDefaultHpfForProfile("NEUTRAL"))
        assertEquals(85, KeystoreVault.resolveDefaultHpfForProfile("FEMALE"))
        assertTrue(MicDspProcessor.HPF_CUTOFF_STEPS.containsAll(listOf(0, 50, 55, 60, 65, 68, 70, 75, 85, 95, 105, 120)))

        val autoBase = StreamSettings(voiceGenderProfile = "NEUTRAL", hpfCutoffHz = 68, hpfAutoMode = true)
        val maleApplied = MicDspProcessor.applyGenderProfileToSettings(autoBase, "MALE")
        assertEquals("MALE", maleApplied.voiceGenderProfile)
        assertEquals(55, maleApplied.hpfCutoffHz)

        val femaleApplied = MicDspProcessor.applyGenderProfileToSettings(maleApplied, "FEMALE")
        assertEquals("FEMALE", femaleApplied.voiceGenderProfile)
        assertEquals(85, femaleApplied.hpfCutoffHz)

        val manualMale = StreamSettings(voiceGenderProfile = "MALE", hpfCutoffHz = 85, hpfAutoMode = false)
        val afterStudioPreset = MicDspProcessor.applyPresetToSettings(manualMale, "STUDIO")
        assertEquals(85, afterStudioPreset.hpfCutoffHz)
        assertFalse(afterStudioPreset.hpfAutoMode)

        val afterCleanPreset = MicDspProcessor.applyPresetToSettings(afterStudioPreset, "CLEAN")
        assertEquals(85, afterCleanPreset.hpfCutoffHz)
        assertFalse(afterCleanPreset.hpfAutoMode)
    }

    @Test
    fun tierPresetCoordinator_preservesExplicitManualHpfWhenAutoModeIsOff() {
        val manualSettings = StreamSettings(
            platformPreset = "YOUTUBE",
            voiceGenderProfile = "MALE",
            hpfCutoffHz = 95,
            hpfAutoMode = false
        )
        val applied = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
            current = manualSettings,
            tier = DeviceTier.FLAGSHIP,
            scan = null
        )
        assertEquals(95, applied.hpfCutoffHz)
        assertFalse(applied.hpfAutoMode)
    }

    @Test
    fun smartClipboardGuard_stripsInvisibleWhitespaceAndDetectsRtmpUrls() {
        val dirtyKey = "  abcd-1234-xy98\n\t\u200B\uFEFF  "
        assertEquals("abcd-1234-xy98", KeystoreVault.sanitizeStreamKeyInput(dirtyKey))
        assertEquals("🔒 Key Saved (••••xy98)", KeystoreVault.getMaskedKeyStatusBadge(dirtyKey))
        assertEquals("⚠️ Empty", KeystoreVault.getMaskedKeyStatusBadge("   \n "))

        assertTrue(KeystoreVault.isLikelyRtmpUrl("  rtmps://a.rtmps.youtube.com:443/live2 "))
        assertTrue(KeystoreVault.isLikelyRtmpUrl("rtmp://live.twitch.tv/app"))
        assertFalse(KeystoreVault.isLikelyRtmpUrl("abcd-1234-efgh-5678"))
    }

    @Test
    fun platformAwareTierPresets_respectTwitch6MbpsAndKick8MbpsAndYoutubeHevc() {
        val hevcReport = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.exynos.hevc.encoder",
            supports1440p60 = true,
            supports1080p60 = true,
            supportsCbr = true,
            supportsVbr = true,
            maxConcurrentInstances = 2,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        val h264Report = hevcReport.copy(
            codecKey = "H264",
            mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderName = "c2.exynos.avc.encoder"
        )
        val scan = DeviceScanSummary(
            deviceModel = "samsung SM-S721B",
            socModel = "Samsung Exynos 2400e",
            androidRelease = "17",
            sdkInt = 37,
            totalRamGb = 8,
            maxDisplayHz = 120,
            activeDisplayHz = 120,
            hevcHardware = hevcReport,
            h264Hardware = h264Report,
            av1Hardware = null,
            recommendedTier = DeviceTier.FLAGSHIP,
            recommendedCodec = "HEVC",
            recommendedWidth = 2560,
            recommendedHeight = 1440
        )

        val messyUserSettings = StreamSettings(
            platformPreset = "YOUTUBE",
            voiceGenderProfile = "MALE",
            hpfAutoMode = true,
            maxBFrames = 2,
            qpMaxCap = 42,
            useVbr = true
        )
        val ytFlagship = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
            messyUserSettings,
            DeviceTier.FLAGSHIP,
            scan
        )
        assertEquals("HEVC", ytFlagship.codec)
        assertEquals(2560, ytFlagship.width)
        assertEquals(1440, ytFlagship.height)
        assertEquals(20000, ytFlagship.targetBitrateKbps)
        assertEquals(55, ytFlagship.hpfCutoffHz)
        assertEquals(0, ytFlagship.maxBFrames)
        assertEquals(0, ytFlagship.qpMaxCap)
        assertFalse(ytFlagship.useVbr)

        val twitchFlagship = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
            ytFlagship.copy(platformPreset = "TWITCH", hdr10Enabled = true),
            DeviceTier.FLAGSHIP,
            scan
        )
        assertEquals("H264", twitchFlagship.codec)
        assertEquals(1920, twitchFlagship.width)
        assertEquals(1080, twitchFlagship.height)
        assertEquals(6000, twitchFlagship.targetBitrateKbps)
        assertEquals(160, twitchFlagship.audioBitrateKbps)
        assertFalse(twitchFlagship.hdr10Enabled)

        val kickFlagship = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
            ytFlagship.copy(platformPreset = "KICK", hdr10Enabled = true),
            DeviceTier.FLAGSHIP,
            scan
        )
        assertEquals("H264", kickFlagship.codec)
        assertEquals(8000, kickFlagship.targetBitrateKbps)
        assertEquals(160, kickFlagship.audioBitrateKbps)
        assertFalse(kickFlagship.hdr10Enabled)
    }

    @Test
    fun crossPhonePresetClamping_adaptsFlagship1440pHevcPresetToBudget1080p30H264Phone() {
        val budgetH264 = HardwareEncoderReport(
            codecKey = "H264",
            mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderName = "c2.mtk.avc.encoder",
            supports1440p60 = false,
            supports1440p30 = false,
            supports1080p60 = false,
            supports1080p30 = true,
            supportsCbr = true,
            supportsVbr = true,
            maxBitrateMbps = 12,
            maxConcurrentInstances = 1,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        val budgetScan = DeviceScanSummary(
            deviceModel = "Budget Phone",
            socModel = "Helio G85",
            androidRelease = "14",
            sdkInt = 34,
            totalRamGb = 4,
            maxDisplayHz = 60,
            activeDisplayHz = 60,
            hevcHardware = null,
            h264Hardware = budgetH264,
            av1Hardware = null,
            recommendedTier = DeviceTier.LITE,
            recommendedCodec = "H264",
            recommendedWidth = 1920,
            recommendedHeight = 1080,
            recommendedFps = 30
        )

        val flagshipPreset = StreamSettings(
            codec = "HEVC",
            width = 2560,
            height = 1440,
            fps = 60,
            targetBitrateKbps = 20000,
            hdr10Enabled = true,
            dualFormatCompanionEnabled = true
        )
        val (clamped, wasChanged) = KeystoreVault.clampImportedSettingsToHardware(flagshipPreset, budgetScan)
        assertTrue(wasChanged)
        assertEquals("H264", clamped.codec)
        assertEquals(1920, clamped.width)
        assertEquals(1080, clamped.height)
        assertEquals(30, clamped.fps)
        assertEquals(12000, clamped.targetBitrateKbps)
        assertFalse(clamped.hdr10Enabled)
        assertFalse(clamped.dualFormatCompanionEnabled)
    }

    @Test
    fun dualFormatCompanionSupport_selectsOnlyEligibleConcurrentCodec() {
        val singleInstanceHevc = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.vendor.hevc.encoder",
            supports1440p60 = true,
            supports1080p60 = true,
            supportsCbr = true,
            supportsVbr = true,
            maxConcurrentInstances = 1,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true
        )
        val dualInstanceH264 = singleInstanceHevc.copy(
            codecKey = "H264",
            mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderName = "c2.vendor.avc.encoder",
            maxConcurrentInstances = 2
        )
        val summary = DeviceScanSummary(
            deviceModel = "Global Flagship",
            socModel = "Snapdragon 8 Gen 3",
            androidRelease = "16",
            sdkInt = 36,
            totalRamGb = 8,
            hevcHardware = singleInstanceHevc,
            h264Hardware = dualInstanceH264,
            av1Hardware = null,
            recommendedCodec = "HEVC",
            recommendedWidth = 2560,
            recommendedHeight = 1440
        )
        assertTrue(summary.supportsDualFormatCompanion())
        assertEquals("H264", summary.selectCompanionEncoder(primaryCodec = "HEVC")?.codecKey)
        assertEquals(listOf("H264"), summary.eligibleCompanionEncoders(primaryCodec = "HEVC").map { it.codecKey })

        val dualBoth = summary.copy(hevcHardware = singleInstanceHevc.copy(maxConcurrentInstances = 2))
        assertEquals(listOf("HEVC", "H264"), dualBoth.eligibleCompanionEncoders("HEVC").map { it.codecKey })
        assertEquals(listOf("H264"), dualBoth.eligibleCompanionEncoders("HEVC", requireH264Only = true).map { it.codecKey })

        val singleBoth = summary.copy(h264Hardware = dualInstanceH264.copy(maxConcurrentInstances = 1))
        assertFalse(singleBoth.supportsDualFormatCompanion())
        assertNull(singleBoth.selectCompanionEncoder("HEVC"))
    }

    @Test
    fun globalSocAndGpuFriendlyMapper_mapsCrypticChipAnd2026SiliconStringsCleanly() {
        assertEquals("Samsung Exynos 2600", CodecCapabilityProbe.formatFriendlySocName("Samsung s5e9965", "s5e9965"))
        assertEquals("Samsung Exynos 2400e", CodecCapabilityProbe.formatFriendlySocName("Samsung s5e9945", "s5e9945"))
        assertEquals("Snapdragon 8 Elite Gen 5", CodecCapabilityProbe.formatFriendlySocName("Qualcomm SM8850", "qcom"))
        assertEquals("Snapdragon 8 Gen 3", CodecCapabilityProbe.formatFriendlySocName("Qualcomm SM8650", null))
        assertEquals("Snapdragon 6 Gen 1", CodecCapabilityProbe.formatFriendlySocName("Qualcomm SM6450", "qcom"))
        assertEquals("MediaTek Dimensity 9500", CodecCapabilityProbe.formatFriendlySocName("MediaTek MT6993", "mt6993"))
        assertEquals("MediaTek Dimensity 8400", CodecCapabilityProbe.formatFriendlySocName("MediaTek MT6899", "mt6899"))
        assertEquals("MediaTek Dimensity 8300", CodecCapabilityProbe.formatFriendlySocName("MediaTek MT6897", "mt6897"))
        assertEquals("Google Tensor G6", CodecCapabilityProbe.formatFriendlySocName("Google GS601", "malibu"))

        val angleRaw = "ANGLE ((Samsung Xclipse 940) on Vulkan 1.3.304)"
        assertEquals("Samsung Xclipse 940 (Vulkan)", CodecCapabilityProbe.formatFriendlyGpuName(angleRaw, shortBadge = false))
        assertEquals("Xclipse 940", CodecCapabilityProbe.formatFriendlyGpuName(angleRaw, shortBadge = true))
    }

    @Test
    fun micDspMicroImpulseClamper_shavesMosquitoRacketZapsUnder06ms() {
        val dsp = MicDspProcessor(48000)
        val luxe = MicDspProcessor.applyPresetToSettings(
            StreamSettings(voiceGenderProfile = "MALE"),
            "SOL_LUXE"
        )
        dsp.applySettings(luxe)

        val quietFrame = FloatArray(480) { 0.001f * sin(2.0 * PI * 200.0 * it / 48000.0).toFloat() }
        repeat(15) {
            val copy = quietFrame.clone()
            dsp.processMonoFrameInPlace(copy, copy.size)
        }

        for (strike in 1..4) {
            val sparkFrame = FloatArray(480) { 0.001f }
            sparkFrame[40] = 0.95f
            sparkFrame[41] = -0.92f
            sparkFrame[42] = 0.88f
            sparkFrame[43] = -0.84f
            dsp.processMonoFrameInPlace(sparkFrame, sparkFrame.size)
            val clampedPeak = sparkFrame.maxOf { abs(it) }
            assertTrue("Spark strike #$strike should be heavily attenuated (<0.38f), was $clampedPeak", clampedPeak < 0.38f)
        }
    }

    @Test
    fun micDspAll12HardwareAndGenderCombinations_preserveCleanSpeechAndPostDspBoost() {
        for (hwMode in HardwareAcousticMode.entries) {
            for (gender in listOf("MALE", "NEUTRAL", "FEMALE")) {
                val dsp100 = MicDspProcessor(48000)
                dsp100.applyHardwareAcousticMode(hwMode)
                dsp100.applySettings(
                    MicDspProcessor.applyPresetToSettings(
                        StreamSettings(voiceGenderProfile = gender, micGainPercent = 100),
                        "SOL_LUXE"
                    )
                )

                val dsp180 = MicDspProcessor(48000)
                dsp180.applyHardwareAcousticMode(hwMode)
                dsp180.applySettings(
                    MicDspProcessor.applyPresetToSettings(
                        StreamSettings(voiceGenderProfile = gender, micGainPercent = 180),
                        "SOL_LUXE"
                    )
                )

                val fundHz = when (gender) {
                    "MALE" -> 115.0
                    "FEMALE" -> 210.0
                    else -> 155.0
                }
                var rms100 = 0f
                var rms180 = 0f
                repeat(8) { frameIdx ->
                    val frameA = FloatArray(480) { i ->
                        val sampleIdx = frameIdx * 480 + i
                        val t = sampleIdx.toDouble() / 48000.0
                        (0.10 * sin(2.0 * PI * fundHz * t) +
                            0.07 * sin(2.0 * PI * 260.0 * t) +
                            0.04 * sin(2.0 * PI * 2800.0 * t)).toFloat()
                    }
                    val frameB = frameA.clone()
                    dsp100.processMonoFrameInPlace(frameA, frameA.size)
                    dsp180.processMonoFrameInPlace(frameB, frameB.size)

                    for (s in frameA) {
                        assertTrue("$hwMode/$gender sample must be finite", s.isFinite())
                        assertTrue("$hwMode/$gender must obey -1.16 dBTP ceiling", abs(s) <= MicDspProcessor.TRUE_PEAK_CEILING_LINEAR + 0.002f)
                    }
                    for (s in frameB) {
                        assertTrue("$hwMode/$gender 180% sample must be finite", s.isFinite())
                        assertTrue("$hwMode/$gender 180% must obey -1.16 dBTP ceiling", abs(s) <= MicDspProcessor.TRUE_PEAK_CEILING_LINEAR + 0.002f)
                    }

                    rms100 = sqrt(frameA.fold(0f) { acc, v -> acc + v * v } / frameA.size)
                    rms180 = sqrt(frameB.fold(0f) { acc, v -> acc + v * v } / frameB.size)
                }
                assertTrue("$hwMode/$gender speech RMS must remain clear (>0.055f), was $rms100", rms100 > 0.055f)
                assertTrue(
                    "$hwMode/$gender: 180% Post-DSP Mic Boost ($rms180) must be louder than 100% ($rms100)",
                    rms180 > rms100 * 1.30f
                )
            }
        }
    }

    @Test
    fun privacyBlurRectangles_resolveValidScissorBoundsAcrossAll8ZonesIn16x9And9x16() {
        val resolutions = listOf(2560 to 1440, 1080 to 1920)
        for ((dstW, dstH) in resolutions) {
            for (zone in SolStreamService.PRIVACY_BLUR_ZONES) {
                val rect = SolVideoPipeline.resolvePrivacyBlurRect(dstW, dstH, zone)
                assertTrue("Zone $zone x (${rect.x}) must be >= 0", rect.x >= 0)
                assertTrue("Zone $zone y (${rect.y}) must be >= 0", rect.y >= 0)
                assertTrue("Zone $zone w (${rect.w}) must be >= 32", rect.w >= 32)
                assertTrue("Zone $zone h (${rect.h}) must be >= 32", rect.h >= 32)
                assertTrue("Zone $zone x+w (${rect.x + rect.w}) must fit inside $dstW", rect.x + rect.w <= dstW)
                assertTrue("Zone $zone y+h (${rect.y + rect.h}) must fit inside $dstH", rect.y + rect.h <= dstH)
            }
            val kbRect = SolVideoPipeline.resolvePrivacyBlurRect(dstW, dstH, "KEYBOARD")
            assertEquals(0, kbRect.x)
            assertEquals(0, kbRect.y)
            assertEquals(dstW, kbRect.w)
            assertTrue(kbRect.h > dstH / 2)
        }
    }

    @Test
    fun micDspLowBandWarmthAndChestContour_enrichesBaritoneWithZeroIdleRumble() {
        val dspLuxe = MicDspProcessor(48000)
        dspLuxe.applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
        dspLuxe.applySettings(
            StreamSettings(
                voiceGenderProfile = "MALE",
                voicePreset = "SOL_LUXE",
                hpfCutoffHz = 55,
                voiceEqEnabled = true,
                velvetWarmthEnabled = true,
                compressorEnabled = false,
                whisperLiftEnabled = false,
                slowAgcEnabled = false,
                micGainPercent = 100
            )
        )

        val silentFrame = FloatArray(480) { 0f }
        repeat(5) {
            dspLuxe.processMonoFrameInPlace(silentFrame, silentFrame.size)
        }
        val maxSilentOut = silentFrame.maxOf { abs(it) }
        assertTrue("Low-band analog warmth shaper must output 0.0 during silence, was $maxSilentOut", maxSilentOut < 1e-6f)

        val dspDry = MicDspProcessor(48000)
        dspDry.applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
        dspDry.applySettings(
            StreamSettings(
                voiceGenderProfile = "MALE",
                voicePreset = "CLEAN",
                hpfCutoffHz = 55,
                voiceEqEnabled = false,
                velvetWarmthEnabled = false,
                compressorEnabled = false,
                whisperLiftEnabled = false,
                slowAgcEnabled = false,
                micGainPercent = 100
            )
        )

        var rmsLuxe = 0f
        var rmsDry = 0f
        repeat(10) { frameIdx ->
            val fLuxe = FloatArray(480) { i ->
                val sampleIdx = frameIdx * 480 + i
                val t = sampleIdx.toDouble() / 48000.0
                (0.12 * sin(2.0 * PI * 98.0 * t) + 0.065 * sin(2.0 * PI * 245.0 * t)).toFloat()
            }
            val fDry = fLuxe.clone()
            dspLuxe.processMonoFrameInPlace(fLuxe, fLuxe.size)
            dspDry.processMonoFrameInPlace(fDry, fDry.size)

            rmsLuxe = sqrt(fLuxe.fold(0f) { acc, v -> acc + v * v } / fLuxe.size)
            rmsDry = sqrt(fDry.fold(0f) { acc, v -> acc + v * v } / fDry.size)
        }
        assertTrue("SolLuxe 3.0 95Hz chest + low-band warmth ($rmsLuxe) must enrich baritone (>1.25x dry $rmsDry)", rmsLuxe > rmsDry * 1.25f)
    }

    @Test
    fun rtmpRttMicrosecondToMillisecondConverter_scalesPedroMicrosAccurately() {
        assertEquals(-1L, SolStreamService.convertRttMicrosToMs(-1L))
        assertEquals(-1L, SolStreamService.convertRttMicrosToMs(0L))
        assertEquals(1L, SolStreamService.convertRttMicrosToMs(350L))
        assertEquals(25L, SolStreamService.convertRttMicrosToMs(25_000L))
        assertEquals(80L, SolStreamService.convertRttMicrosToMs(80_200L))
    }

    @Test
    fun micDspSplitBandPlosiveGuard_ducksSub115HzAirBlastWhileKeepingVocalHarmonics() {
        val dspGuard = MicDspProcessor(48000)
        dspGuard.applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
        dspGuard.applySettings(
            StreamSettings(
                voiceGenderProfile = "MALE",
                voicePreset = "CLEAN",
                hpfCutoffHz = 55,
                transientTamerEnabled = false,
                noiseSuppressMode = "OFF",
                rnnoiseLevel = 0,
                noiseGateEnabled = false,
                voiceEqEnabled = false,
                velvetWarmthEnabled = false,
                deEsserEnabled = false,
                compressorEnabled = false,
                whisperLiftEnabled = false,
                slowAgcEnabled = false,
                micGainPercent = 100
            )
        )

        var rawRms = 0f
        var guardedRms = 0f
        repeat(8) { frameIdx ->
            val windFrame = FloatArray(480) { i ->
                val sampleIdx = frameIdx * 480 + i
                val t = sampleIdx.toDouble() / 48000.0
                (0.18 * sin(2.0 * PI * 75.0 * t)).toFloat()
            }
            rawRms = sqrt(windFrame.fold(0f) { acc, v -> acc + v * v } / windFrame.size)
            dspGuard.processMonoFrameInPlace(windFrame, windFrame.size)
            guardedRms = sqrt(windFrame.fold(0f) { acc, v -> acc + v * v } / windFrame.size)
        }
        assertTrue(
            "Stage 4 Split-Band Plosive Guard must attenuate non-vocal 75Hz air blast ($guardedRms < 0.55x of $rawRms)",
            guardedRms < rawRms * 0.55f
        )
    }

    @Test
    fun micDspHybridVadTracker_detectsSpeechWhenTransientTamerAndRnnoiseAreOff() {
        val dsp = MicDspProcessor(48000)
        dsp.applySettings(
            StreamSettings(
                voiceGenderProfile = "MALE",
                voicePreset = "STUDIO",
                transientTamerEnabled = false,
                noiseSuppressMode = "OFF",
                rnnoiseLevel = 0,
                noiseGateEnabled = true,
                micGainPercent = 100
            )
        )

        repeat(6) { frameIdx ->
            val speech = FloatArray(480) { i ->
                val sampleIdx = frameIdx * 480 + i
                val t = sampleIdx.toDouble() / 48000.0
                (0.11 * sin(2.0 * PI * 115.0 * t) +
                    0.07 * sin(2.0 * PI * 250.0 * t) +
                    0.03 * sin(2.0 * PI * 2900.0 * t)).toFloat()
            }
            dsp.processMonoFrameInPlace(speech, speech.size)
        }
        assertTrue("Hybrid 16kHz-safe VAD must detect speech even when transientTamerEnabled is false", dsp.vadSpeechActive)
        assertTrue("Hybrid VAD probability should be >= 0.45f", dsp.lastVadProbability >= 0.45f)
    }

    @Test
    fun micDspAirShelfDeEsserAndBluetoothLpf_maintainCleanFrequencySeparation() {
        val dspFlat = MicDspProcessor(48000).apply {
            applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "FEMALE",
                    voicePreset = "SOL_LUXE",
                    hpfCutoffHz = 0,
                    transientTamerEnabled = false,
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    noiseGateEnabled = false,
                    voiceEqEnabled = false,
                    velvetWarmthEnabled = false,
                    deEsserEnabled = false,
                    compressorEnabled = false,
                    whisperLiftEnabled = false,
                    slowAgcEnabled = false,
                    micGainPercent = 100
                )
            )
        }
        val dspAir = MicDspProcessor(48000).apply {
            applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "FEMALE",
                    voicePreset = "SOL_LUXE",
                    hpfCutoffHz = 0,
                    transientTamerEnabled = false,
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    noiseGateEnabled = false,
                    voiceEqEnabled = true,
                    velvetWarmthEnabled = false,
                    deEsserEnabled = false,
                    compressorEnabled = false,
                    whisperLiftEnabled = false,
                    slowAgcEnabled = false,
                    micGainPercent = 100
                )
            )
        }
        val dspBt = MicDspProcessor(48000).apply {
            applyHardwareAcousticMode(HardwareAcousticMode.BLUETOOTH_SCO)
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "FEMALE",
                    voicePreset = "SOL_LUXE",
                    hpfCutoffHz = 0,
                    transientTamerEnabled = false,
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    noiseGateEnabled = false,
                    voiceEqEnabled = true,
                    velvetWarmthEnabled = false,
                    deEsserEnabled = false,
                    compressorEnabled = false,
                    whisperLiftEnabled = false,
                    slowAgcEnabled = false,
                    micGainPercent = 100
                )
            )
        }

        var rmsFlat = 0f
        var rmsAir = 0f
        var rmsBt = 0f
        repeat(8) { frameIdx ->
            val tone9500 = FloatArray(480) { i ->
                val t = (frameIdx * 480 + i).toDouble() / 48000.0
                (0.08 * sin(2.0 * PI * 9500.0 * t)).toFloat()
            }
            val fA = tone9500.clone()
            val fB = tone9500.clone()
            val fC = tone9500.clone()
            dspFlat.processMonoFrameInPlace(fA, fA.size)
            dspAir.processMonoFrameInPlace(fB, fB.size)
            dspBt.processMonoFrameInPlace(fC, fC.size)
            rmsFlat = sqrt(fA.fold(0f) { acc, v -> acc + v * v } / fA.size)
            rmsAir = sqrt(fB.fold(0f) { acc, v -> acc + v * v } / fB.size)
            rmsBt = sqrt(fC.fold(0f) { acc, v -> acc + v * v } / fC.size)
        }
        assertTrue("8.5 kHz Air Shelf ($rmsAir) must boost 9.5 kHz air over flat ($rmsFlat)", rmsAir > rmsFlat * 1.12f)
        assertTrue("Bluetooth SCO 5.2 kHz LPF ($rmsBt) must roll off 9.5 kHz hiss vs Phone Studio ($rmsAir)", rmsBt < rmsAir * 0.45f)

        val dspNoDeEss = MicDspProcessor(48000).apply {
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "MALE",
                    voicePreset = "CLEAN",
                    hpfCutoffHz = 0,
                    transientTamerEnabled = false,
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    noiseGateEnabled = false,
                    voiceEqEnabled = false,
                    velvetWarmthEnabled = false,
                    deEsserEnabled = false,
                    compressorEnabled = false,
                    whisperLiftEnabled = false,
                    slowAgcEnabled = false,
                    micGainPercent = 100
                )
            )
        }
        val dspDeEss = MicDspProcessor(48000).apply {
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "MALE",
                    voicePreset = "CLEAN",
                    hpfCutoffHz = 0,
                    transientTamerEnabled = false,
                    noiseSuppressMode = "OFF",
                    rnnoiseLevel = 0,
                    noiseGateEnabled = false,
                    voiceEqEnabled = false,
                    velvetWarmthEnabled = false,
                    deEsserEnabled = true,
                    compressorEnabled = false,
                    whisperLiftEnabled = false,
                    slowAgcEnabled = false,
                    micGainPercent = 100
                )
            )
        }
        var sibDryRms = 0f
        var sibTamedRms = 0f
        repeat(8) { frameIdx ->
            val hiss = FloatArray(480) { i ->
                val t = (frameIdx * 480 + i).toDouble() / 48000.0
                (0.18 * sin(2.0 * PI * 6200.0 * t)).toFloat()
            }
            val a = hiss.clone()
            val b = hiss.clone()
            dspNoDeEss.processMonoFrameInPlace(a, a.size)
            dspDeEss.processMonoFrameInPlace(b, b.size)
            sibDryRms = sqrt(a.fold(0f) { acc, v -> acc + v * v } / a.size)
            sibTamedRms = sqrt(b.fold(0f) { acc, v -> acc + v * v } / b.size)
        }
        assertTrue("De-Esser must tame sharp 6.2 kHz Male sibilance ($sibTamedRms < 0.80x of $sibDryRms)", sibTamedRms < sibDryRms * 0.80f)
    }

    @Test
    fun micDspSmoothExpander_avoidsHardZeroMsSpeechOnsetClicks() {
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
        repeat(35) {
            val quiet = FloatArray(480) { 0.0004f }
            dsp.processMonoFrameInPlace(quiet, quiet.size)
        }
        val onset = FloatArray(480) { i ->
            val t = i.toDouble() / 48000.0
            (0.14 * sin(2.0 * PI * 220.0 * t)).toFloat()
        }
        dsp.processMonoFrameInPlace(onset, onset.size)
        val first10Peak = (0 until 10).maxOf { abs(onset[it]) }
        val last50Peak = (430 until 480).maxOf { abs(onset[it]) }
        assertTrue("8 ms smooth expander attack should ramp gradually (start $first10Peak < end $last50Peak)", first10Peak < last50Peak)
    }

    @Test
    fun micDspRawMode_reportsBypassedDenoiserSummaryAndZeroGainReduction() {
        val dsp = MicDspProcessor(48000)
        dsp.applySettings(
            StreamSettings(
                voicePreset = "RAW",
                noiseSuppressMode = "RNNOISE",
                rnnoiseLevel = 2,
                micGainPercent = 100
            )
        )
        assertEquals("Bypassed (RAW Mode)", dsp.activeDenoiserSummary)

        val frame = FloatArray(480) { i -> (0.20 * sin(2.0 * PI * 300.0 * i / 48000.0)).toFloat() }
        dsp.processMonoFrameInPlace(frame, frame.size)
        assertEquals(0f, dsp.lastGainReductionDb, 0.001f)
    }

    @Test
    fun audioWorkerBarrier_releasesSharedResourcesOnlyOnceAfterBothWorkersExit() {
        val deferredBarrier = AudioWorkerBarrier()
        deferredBarrier.registerWorker()
        deferredBarrier.registerWorker()
        assertFalse(deferredBarrier.requestRelease())
        assertFalse(deferredBarrier.isReleased())
        assertFalse(deferredBarrier.onWorkerExited())
        assertFalse(deferredBarrier.isReleased())
        assertTrue(deferredBarrier.onWorkerExited())
        assertTrue(deferredBarrier.isReleased())
        assertFalse(deferredBarrier.onWorkerExited())

        val normalBarrier = AudioWorkerBarrier()
        normalBarrier.registerWorker()
        normalBarrier.registerWorker()
        assertFalse(normalBarrier.onWorkerExited())
        assertFalse(normalBarrier.onWorkerExited())
        assertTrue(normalBarrier.requestRelease())
        assertFalse(normalBarrier.requestRelease())
    }

    @Test
    fun linearMonoResampler48k_converts44100And16000Pcm16ToExact480FloatSamples() {
        for (srcRate in listOf(44100, 16000)) {
            val resampler = LinearMonoResampler48k(srcRate)
            val srcSamples = ShortArray(resampler.sourceSamplesPer10ms) { i ->
                val t = i.toDouble() / srcRate.toDouble()
                (0.5 * sin(2.0 * PI * 440.0 * t) * 32767.0).roundToInt().toShort()
            }
            val dest480 = FloatArray(480)
            resampler.resample10msPcm16To480Float(srcSamples, srcSamples.size, dest480)

            var sumSq = 0f
            for (s in dest480) {
                assertTrue("Resampled $srcRate Hz sample must be finite", s.isFinite())
                assertTrue("Resampled $srcRate Hz sample must stay in [-1, 1]", abs(s) <= 1.0f)
                sumSq += s * s
            }
            val rms = sqrt(sumSq / dest480.size)
            assertTrue("Resampled $srcRate Hz RMS ($rms) should match ~0.353f sine RMS", rms in 0.30f..0.40f)
        }
    }

    @Test
    fun adaptiveRtmpChunkSize_uses65535OnWifiMajorIngestsAnd4096OnCellularOrCustom() {
        assertEquals(65535, SolStreamService.resolveAdaptiveRtmpChunkSize(true, "rtmps://a.rtmps.youtube.com:443/live2/key"))
        assertEquals(65535, SolStreamService.resolveAdaptiveRtmpChunkSize(true, "rtmps://ingest.global-contribute.live-video.net:443/app/key"))
        assertEquals(4096, SolStreamService.resolveAdaptiveRtmpChunkSize(true, "rtmp://my-custom-nginx.example.com:1935/live/key"))
        assertEquals(4096, SolStreamService.resolveAdaptiveRtmpChunkSize(false, "rtmps://a.rtmps.youtube.com:443/live2/key"))
    }

    @Test
    fun unifiedOverlayLogoTag_formatsOffAndAllFivePositionsCleanly() {
        assertEquals("Logo:OFF", SolStreamService.formatCompactOverlayPositionTag(false, "FULL"))
        assertEquals("Logo:OFF", SolStreamService.formatCompactOverlayPositionTag(false, "TOP_LEFT"))
        assertEquals("Logo:FULL", SolStreamService.formatCompactOverlayPositionTag(true, "FULL"))
        assertEquals("Logo:TL", SolStreamService.formatCompactOverlayPositionTag(true, "TOP_LEFT"))
        assertEquals("Logo:TR", SolStreamService.formatCompactOverlayPositionTag(true, "TOP_RIGHT"))
        assertEquals("Logo:BL", SolStreamService.formatCompactOverlayPositionTag(true, "BOTTOM_LEFT"))
        assertEquals("Logo:BR", SolStreamService.formatCompactOverlayPositionTag(true, "BOTTOM_RIGHT"))
    }

    @Test
    fun smartZoomStepsAndPresetCoordinator_enforce108PercentDefaultAndSolLuxe30() {
        assertTrue(SolStreamService.SMART_ZOOM_STEPS.contains(108))
        assertFalse(SolStreamService.SMART_ZOOM_STEPS.contains(104))
        assertEquals(108, StreamSettings().smartZoomPercent)
        assertEquals("SOL LUXE 3.0 (Pure Condenser)", MicDspProcessor.presetDisplayName("SOL_LUXE"))
    }

    // === PHASE 1 (v1.5.0 – v1.6.8) UNIT TESTS ===

    @Test
    fun diagnosticsReportFreeze_stopsResamplingAfterSessionFinalized() {
        assertEquals("v1.6.8", DiagnosticsLogger.ENGINE_VERSION)
        try {
            DiagnosticsLogger.resetSessionLifecycleForTests()
            assertEquals(0, DiagnosticsLogger.reconnectAttempts)
            assertTrue(DiagnosticsLogger.shouldSampleHealthOnReport(isLive = false))

            DiagnosticsLogger.sessionStartMs = 1_700_000_000_000L
            DiagnosticsLogger.isSessionFinalized = false
            assertTrue(DiagnosticsLogger.shouldSampleHealthOnReport(isLive = true))
            assertTrue(DiagnosticsLogger.shouldSampleHealthOnReport(isLive = false))

            DiagnosticsLogger.isSessionFinalized = true
            assertFalse(DiagnosticsLogger.shouldSampleHealthOnReport(isLive = false))
            assertTrue(DiagnosticsLogger.shouldSampleHealthOnReport(isLive = true))
        } finally {
            DiagnosticsLogger.resetSessionLifecycleForTests()
        }
    }

    @Test
    fun thermalManualReleaseGuard_blocksOverrideWhileAndroidIsStillSevere() {
        assertTrue(
            SolStreamService.shouldBlockManual30FpsRelease(
                requestingThrottleOff = true,
                autoThermalActive = true,
                currentThermalStatus = PowerManager.THERMAL_STATUS_SEVERE
            )
        )
        assertTrue(
            SolStreamService.shouldBlockManual30FpsRelease(
                requestingThrottleOff = true,
                autoThermalActive = true,
                currentThermalStatus = PowerManager.THERMAL_STATUS_CRITICAL
            )
        )
        assertFalse(
            SolStreamService.shouldBlockManual30FpsRelease(
                requestingThrottleOff = true,
                autoThermalActive = true,
                currentThermalStatus = PowerManager.THERMAL_STATUS_MODERATE
            )
        )
        assertFalse(
            SolStreamService.shouldBlockManual30FpsRelease(
                requestingThrottleOff = false,
                autoThermalActive = true,
                currentThermalStatus = PowerManager.THERMAL_STATUS_SEVERE
            )
        )
        assertFalse(
            SolStreamService.shouldBlockManual30FpsRelease(
                requestingThrottleOff = true,
                autoThermalActive = false,
                currentThermalStatus = PowerManager.THERMAL_STATUS_SEVERE
            )
        )
    }

    @Test
    fun studioProfiles_adaptAll4StarterSlotsToFlagshipAndLiteHardware() {
        val flagshipHevc = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.exynos.hevc.encoder",
            supports1440p60 = true,
            supports1080p60 = true,
            supportsCbr = true,
            supportsVbr = true,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        val flagshipScan = DeviceScanSummary(
            deviceModel = "samsung SM-S721B",
            socModel = "Samsung Exynos 2400e",
            androidRelease = "17",
            sdkInt = 37,
            totalRamGb = 8,
            hevcHardware = flagshipHevc,
            h264Hardware = flagshipHevc.copy(codecKey = "H264", mimeType = MediaFormat.MIMETYPE_VIDEO_AVC),
            av1Hardware = null,
            recommendedTier = DeviceTier.FLAGSHIP,
            recommendedCodec = "HEVC",
            recommendedWidth = 2560,
            recommendedHeight = 1440
        )

        val currentFlagship = StreamSettings(deviceTier = "FLAGSHIP")
        val p0 = KeystoreVault.buildDefaultStudioProfile(0, currentFlagship, flagshipScan)
        val p1 = KeystoreVault.buildDefaultStudioProfile(1, currentFlagship, flagshipScan)
        val p2 = KeystoreVault.buildDefaultStudioProfile(2, currentFlagship, flagshipScan)
        val p3 = KeystoreVault.buildDefaultStudioProfile(3, currentFlagship, flagshipScan)

        assertEquals("Wi-Fi Max", p0.name)
        assertEquals(2560, p0.settings.width)
        assertEquals(60, p0.settings.fps)
        assertEquals("HEVC", p0.settings.codec)

        assertEquals("Mobile Data", p1.name)
        assertEquals(1280, p1.settings.width)
        assertEquals(30, p1.settings.fps)
        assertEquals(4500, p1.settings.targetBitrateKbps)
        assertEquals(128, p1.settings.audioBitrateKbps)
        assertTrue(p1.settings.adaptiveBitrate)

        assertEquals("Shorts 9:16", p2.name)
        assertTrue(p2.settings.isVertical)
        assertTrue(p2.settings.useShortsKeySlot)
        assertEquals("BLUR", p2.settings.shortsBackdropMode)
        assertEquals("ABOVE_CHAT", p2.settings.shortsVerticalAnchor)
        assertTrue(p2.settings.shortsCaptureCooler)
        assertEquals(9000, p2.settings.targetBitrateKbps)
        assertEquals(160, p2.settings.audioBitrateKbps)

        assertEquals("Custom", p3.name)
        assertFalse(p3.isUserCustomized)

        val liteH264 = HardwareEncoderReport(
            codecKey = "H264",
            mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderName = "c2.mtk.avc.encoder",
            supports1440p60 = false,
            supports1080p60 = false,
            supports1080p30 = true,
            supportsCbr = true,
            supportsVbr = true,
            maxBitrateMbps = 12,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        val liteScan = flagshipScan.copy(
            hevcHardware = null,
            h264Hardware = liteH264,
            recommendedTier = DeviceTier.LITE,
            recommendedCodec = "H264",
            recommendedWidth = 1920,
            recommendedHeight = 1080,
            recommendedFps = 30
        )
        val liteWifi = KeystoreVault.buildDefaultStudioProfile(0, StreamSettings(deviceTier = "LITE"), liteScan)
        val liteShorts = KeystoreVault.buildDefaultStudioProfile(2, StreamSettings(deviceTier = "LITE"), liteScan)
        assertEquals("H264", liteWifi.settings.codec)
        assertEquals(1920, liteWifi.settings.width)
        assertEquals(30, liteWifi.settings.fps)
        assertEquals(1280, liteShorts.settings.width)
        assertEquals(30, liteShorts.settings.fps)
        assertEquals(5000, liteShorts.settings.targetBitrateKbps)
        assertEquals(128, liteShorts.settings.audioBitrateKbps)
    }

    @Test
    fun overlayCornerSanitizer_acceptsFourValidCornersAndRejectsInvalidInput() {
        assertEquals("TOP_LEFT", KeystoreVault.sanitizeOverlayCorner("top_left", "BOTTOM_RIGHT"))
        assertEquals("TOP_RIGHT", KeystoreVault.sanitizeOverlayCorner(" TOP_RIGHT ", "TOP_LEFT"))
        assertEquals("BOTTOM_LEFT", KeystoreVault.sanitizeOverlayCorner("BOTTOM_LEFT", "TOP_LEFT"))
        assertEquals("BOTTOM_RIGHT", KeystoreVault.sanitizeOverlayCorner("bottom_right", "TOP_LEFT"))
        assertEquals("TOP_LEFT", KeystoreVault.sanitizeOverlayCorner("CENTER", "TOP_LEFT"))
        assertEquals("BOTTOM_RIGHT", KeystoreVault.sanitizeOverlayCorner("", "BOTTOM_RIGHT"))
        assertEquals("BOTTOM_LEFT", KeystoreVault.sanitizeOverlayCorner(null, "BOTTOM_LEFT"))
    }

    @Test
    fun qrEncoder_generatesValidIsoMatricesForYoutubeDiscordAndMax213Bytes() {
        assertNull(SolHudAndQrRenderer.encodeQrMatrix(""))
        assertNull(SolHudAndQrRenderer.encodeQrMatrix("   "))
        assertNull(SolHudAndQrRenderer.encodeQrMatrix("A".repeat(214)))
        assertNull(SolHudAndQrRenderer.encodeQrMatrix("ॐ".repeat(72)))

        val ytQr = SolHudAndQrRenderer.encodeQrMatrix("https://youtube.com/@Sol_CODM")
        assertNotNull(ytQr)
        assertEquals(3, ytQr!!.version)
        assertEquals(29, ytQr.size)
        assertTrue(ytQr.modules[0][0])
        assertTrue(ytQr.modules[3][3])
        assertFalse(ytQr.modules[1][1])
        assertFalse(ytQr.modules[0][7])
        assertTrue(ytQr.modules[ytQr.size - 8][8])

        val discordQr = SolHudAndQrRenderer.encodeQrMatrix(
            "https://discord.gg/solgaming-codm-community?ref=solstream_studio_live_v165"
        )
        assertNotNull(discordQr)
        assertEquals(5, discordQr!!.version)
        assertEquals(37, discordQr.size)
        assertTrue(discordQr.modules[discordQr.size - 8][8])

        val maxQr = SolHudAndQrRenderer.encodeQrMatrix("A".repeat(213))
        assertNotNull(maxQr)
        assertEquals(10, maxQr!!.version)
        assertEquals(57, maxQr.size)
        assertTrue(maxQr.modules[maxQr.size - 8][8])
    }

    @Test
    fun cornerQuadMvpMatrix_staysStrictlyInsideViewportAcross16x9And9x16() {
        val mvp = FloatArray(16)
        val targets = listOf(2560 to 1440, 1080 to 1920)
        for ((dstW, dstH) in targets) {
            for (corner in SolStreamService.CORNER_POSITION_ORDER) {
                SolHudAndQrRenderer.computeCornerQuadMvp(
                    mvp = mvp,
                    bmpW = SolHudAndQrRenderer.HUD_WIDTH_PX,
                    bmpH = SolHudAndQrRenderer.HUD_HEIGHT_PX,
                    dstW = dstW,
                    dstH = dstH,
                    corner = corner,
                    maxHeightFrac = 0.062f,
                    maxWidthFrac = 0.30f,
                    extraOffsetY = 0.032f
                )
                val sx = mvp[0]
                val sy = mvp[5]
                val tx = mvp[12]
                val ty = mvp[13]
                assertEquals(1.0f, mvp[10], 1e-6f)
                assertEquals(1.0f, mvp[15], 1e-6f)
                assertTrue("scaleX must be positive", sx > 0f)
                assertTrue("scaleY must be positive", sy > 0f)
                assertTrue("left edge must stay >= -1.0", tx - sx >= -1.0f)
                assertTrue("right edge must stay <= 1.0", tx + sx <= 1.0f)
                assertTrue("bottom edge must stay >= -1.0", ty - sy >= -1.0f)
                assertTrue("top edge must stay <= 1.0", ty + sy <= 1.0f)

                when (corner) {
                    "TOP_LEFT" -> {
                        assertTrue(tx < 0f)
                        assertTrue(ty > 0f)
                    }
                    "TOP_RIGHT" -> {
                        assertTrue(tx > 0f)
                        assertTrue(ty > 0f)
                    }
                    "BOTTOM_LEFT" -> {
                        assertTrue(tx < 0f)
                        assertTrue(ty < 0f)
                    }
                    "BOTTOM_RIGHT" -> {
                        assertTrue(tx > 0f)
                        assertTrue(ty < 0f)
                    }
                }
            }
        }
    }

    @Test
    fun solHudFormatter_rendersNormalCfrCoolMode30FpsCoolAndMissingTempCleanly() {
        assertEquals(
            "60 FPS  •  39.4°C  •  20.0M",
            SolHudAndQrRenderer.formatHudTelemetryLine(60, 39.4f, 20.0f, isCoolMode = false)
        )
        assertEquals(
            "60 FPS COOL  •  43.8°C  •  10.4M",
            SolHudAndQrRenderer.formatHudTelemetryLine(60, 43.8f, 10.4f, isCoolMode = true)
        )
        assertEquals(
            "30 FPS COOL  •  43.8°C  •  12.0M",
            SolHudAndQrRenderer.formatHudTelemetryLine(30, 43.8f, 12.0f, isCoolMode = true)
        )
        assertEquals(
            "60 FPS  •  --.-°C  •  15.5M",
            SolHudAndQrRenderer.formatHudTelemetryLine(60, 0f, 15.5f, isCoolMode = false)
        )
    }

    @Test
    fun screenshotDimensionClamp_capsAt1080pEvenDimensionsWithoutUpscaling() {
        assertEquals(1920 to 1080, SolVideoPipeline.computeScreenshotDimensions(3840, 2160))
        assertEquals(1920 to 1080, SolVideoPipeline.computeScreenshotDimensions(2560, 1440))
        assertEquals(1920 to 1080, SolVideoPipeline.computeScreenshotDimensions(1920, 1080))
        assertEquals(1080 to 1920, SolVideoPipeline.computeScreenshotDimensions(1440, 2560))
        assertEquals(1080 to 1920, SolVideoPipeline.computeScreenshotDimensions(1080, 1920))
        assertEquals(1280 to 720, SolVideoPipeline.computeScreenshotDimensions(1280, 720))

        val (oddW, oddH) = SolVideoPipeline.computeScreenshotDimensions(2559, 1439)
        assertEquals(0, oddW % 2)
        assertEquals(0, oddH % 2)
        assertTrue(oddW * oddH * 4 <= 1920 * 1080 * 4)
    }

    @Test
    fun screenshotVerticalRowFlip_invertsRgbaRowsInPlaceAccurately() {
        val pixels = byteArrayOf(
            1, 2, 3, 4, 5, 6, 7, 8,
            11, 12, 13, 14, 15, 16, 17, 18,
            21, 22, 23, 24, 25, 26, 27, 28
        )
        SolHudAndQrRenderer.flipRgbaRowsVerticallyInPlace(pixels, width = 2, height = 3)
        assertEquals(21.toByte(), pixels[0])
        assertEquals(28.toByte(), pixels[7])
        assertEquals(11.toByte(), pixels[8])
        assertEquals(18.toByte(), pixels[15])
        assertEquals(1.toByte(), pixels[16])
        assertEquals(8.toByte(), pixels[23])
    }

    @Test
    fun activeOverlaysSummaryAndCornerTags_formatCleanReportStrings() {
        assertEquals("TL", SolStreamService.formatCompactCornerShortTag("TOP_LEFT"))
        assertEquals("TR", SolStreamService.formatCompactCornerShortTag("TOP_RIGHT"))
        assertEquals("BL", SolStreamService.formatCompactCornerShortTag("BOTTOM_LEFT"))
        assertEquals("BR", SolStreamService.formatCompactCornerShortTag("BOTTOM_RIGHT"))

        assertEquals("None", SolStreamService.buildActiveOverlaysSummary(StreamSettings()))

        val allPro = StreamSettings(
            hudTelemetryEnabled = true,
            hudTelemetryCorner = "TOP_LEFT",
            qrOverlayEnabled = true,
            qrOverlayText = "https://youtube.com/@Sol_CODM",
            qrOverlayCorner = "BOTTOM_RIGHT",
            pngTuberEnabled = true,
            pngTuberCorner = "BOTTOM_LEFT"
        )
        val summary = SolStreamService.buildActiveOverlaysSummary(allPro)
        assertTrue(summary.contains("SolHUD (TL)"))
        assertTrue(summary.contains("QR (BR)"))
        assertTrue(summary.contains("PNGTuber (BL)"))

        val blankQr = StreamSettings(qrOverlayEnabled = true, qrOverlayText = "   ")
        assertEquals("None", SolStreamService.buildActiveOverlaysSummary(blankQr))
    }

    @Test
    fun pngTuberAssetSlots_enforce512PxMaxFor2MbTotalVramBudget() {
        assertEquals(512, SolSceneAssetStore.AssetSlot.PNGTUBER_IDLE.maxDimensionPx)
        assertEquals(512, SolSceneAssetStore.AssetSlot.PNGTUBER_TALK.maxDimensionPx)
        val totalVramBytes = 2L * 512L * 512L * 4L
        assertEquals(2_097_152L, totalVramBytes)
    }

    @Test
    fun flagshipTierFallback_stepsTo30FpsWhenHardwareLacks60FpsSupport() {
        val hevc30Only = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.vendor.hevc30.encoder",
            supports1440p60 = false,
            supports1440p30 = false,
            supports1080p60 = false,
            supports1080p30 = true,
            supportsCbr = true,
            supportsVbr = true,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        val scan30Only = DeviceScanSummary(
            deviceModel = "30fps Test Device",
            socModel = "Test SoC",
            androidRelease = "15",
            sdkInt = 35,
            totalRamGb = 8,
            hevcHardware = hevc30Only,
            h264Hardware = null,
            av1Hardware = null,
            recommendedTier = DeviceTier.FLAGSHIP,
            recommendedCodec = "HEVC",
            recommendedWidth = 1920,
            recommendedHeight = 1080,
            recommendedFps = 30
        )
        val applied = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(
            current = StreamSettings(platformPreset = "YOUTUBE"),
            tier = DeviceTier.FLAGSHIP,
            scan = scan30Only
        )
        assertEquals(1920, applied.width)
        assertEquals(1080, applied.height)
        assertEquals(30, applied.fps)
    }

    // === v1.5.1 / v1.5.2 PLAY STORE HARDENING UNIT TESTS ===

    @Test
    fun powerSourceClassifier_detectsBypassChargingAndAvoidsFalsePositives() {
        assertEquals(
            "Battery",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = 0,
                status = BatteryManager.BATTERY_STATUS_DISCHARGING,
                battPct = 75
            )
        )
        assertEquals(
            "Bypass Charging (USB-PD)",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_AC,
                status = BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                battPct = 68,
                currentAvgMicroAmps = 0,
                currentNowMicroAmps = 10_000
            )
        )
        assertEquals(
            "Bypass Charging (USB-PD)",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_AC,
                status = BatteryManager.BATTERY_STATUS_CHARGING,
                battPct = 72,
                currentAvgMicroAmps = -120_000,
                currentNowMicroAmps = -140_000
            )
        )
        assertEquals(
            "Bypass Charging (USB-PD)",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_AC,
                status = BatteryManager.BATTERY_STATUS_CHARGING,
                battPct = 60,
                currentAvgMicroAmps = 0,
                currentNowMicroAmps = 95_000
            )
        )
        assertEquals(
            "AC Fast Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_AC,
                status = BatteryManager.BATTERY_STATUS_CHARGING,
                battPct = 60,
                currentAvgMicroAmps = 2_400_000,
                currentNowMicroAmps = 2_350_000
            )
        )
        assertEquals(
            "AC Fast Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_AC,
                status = BatteryManager.BATTERY_STATUS_CHARGING,
                battPct = 98,
                currentAvgMicroAmps = 140_000,
                currentNowMicroAmps = 140_000
            )
        )
        assertEquals(
            "AC Fast Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_AC,
                status = BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                battPct = 100,
                currentAvgMicroAmps = 0,
                currentNowMicroAmps = 0
            )
        )
        assertEquals(
            "USB Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_USB,
                status = BatteryManager.BATTERY_STATUS_CHARGING,
                battPct = 55,
                currentAvgMicroAmps = 180_000,
                currentNowMicroAmps = 180_000
            )
        )
        assertEquals(
            "USB Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_USB,
                status = BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                battPct = 60,
                currentAvgMicroAmps = 0,
                currentNowMicroAmps = 0
            )
        )
        assertEquals(
            "USB Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_USB,
                status = BatteryManager.BATTERY_STATUS_DISCHARGING,
                battPct = 60,
                currentAvgMicroAmps = -150_000,
                currentNowMicroAmps = -150_000
            )
        )
        assertEquals(
            "Wireless Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_WIRELESS,
                status = BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                battPct = 65,
                currentAvgMicroAmps = 0,
                currentNowMicroAmps = 0
            )
        )
        assertEquals(
            "Wireless Power",
            CodecCapabilityProbe.resolvePowerSourceLabel(
                plugged = BatteryManager.BATTERY_PLUGGED_WIRELESS,
                status = BatteryManager.BATTERY_STATUS_DISCHARGING,
                battPct = 65,
                currentAvgMicroAmps = -200_000,
                currentNowMicroAmps = -200_000
            )
        )
    }

    @Test
    fun captureResizeGuard_blocksHiddenResizesAcrossBoth16x9And9x16() {
        assertFalse(
            SolVideoPipeline.shouldAcceptCaptureResize(
                isVerticalPrimary = true,
                reqW = 1080,
                reqH = 2340,
                isVisible = false,
                currentCapW = 2340,
                currentCapH = 1080
            )
        )
        assertFalse(
            SolVideoPipeline.shouldAcceptCaptureResize(
                isVerticalPrimary = false,
                reqW = 2340,
                reqH = 1080,
                isVisible = false,
                currentCapW = 1920,
                currentCapH = 1080
            )
        )
        assertTrue(
            SolVideoPipeline.shouldAcceptCaptureResize(
                isVerticalPrimary = true,
                reqW = 2340,
                reqH = 1080,
                isVisible = true,
                currentCapW = 1080,
                currentCapH = 2340
            )
        )
        assertFalse(
            SolVideoPipeline.shouldAcceptCaptureResize(
                isVerticalPrimary = false,
                reqW = 1080,
                reqH = 2340,
                isVisible = true,
                currentCapW = 2340,
                currentCapH = 1080
            )
        )
        assertFalse(
            SolVideoPipeline.shouldAcceptCaptureResize(
                isVerticalPrimary = true,
                reqW = 2340,
                reqH = 1080,
                isVisible = true,
                currentCapW = 2340,
                currentCapH = 1080
            )
        )
        assertFalse(
            SolVideoPipeline.shouldAcceptCaptureResize(
                isVerticalPrimary = true,
                reqW = 64,
                reqH = 64,
                isVisible = true,
                currentCapW = 1080,
                currentCapH = 2340
            )
        )
    }

    @Test
    fun benchmarkSectionHeader_omitsCompetitorLabelWhenNoCompetitorSaved() {
        assertEquals(
            "--- PREVIOUS SOLSTREAM SESSION BENCHMARK ---",
            DiagnosticsLogger.resolveBenchmarkSectionHeader(hasCompetitorBenchmark = false)
        )
        assertEquals(
            "--- COMPETITOR vs. SOLSTREAM BENCHMARK COMPARISON ---",
            DiagnosticsLogger.resolveBenchmarkSectionHeader(hasCompetitorBenchmark = true)
        )
    }

    @Test
    fun shortsBackdropButtonLabel_matchesSelectedModeAccurately() {
        val darkLabel = MainActivity.formatShortsBackdropButtonLabel("DARK")
        assertTrue(darkLabel.contains("DARK"))
        assertTrue(darkLabel.contains("0% Extra GPU"))
        assertFalse(darkLabel.contains("Blur", ignoreCase = true))

        val posterLabel = MainActivity.formatShortsBackdropButtonLabel("POSTER")
        assertTrue(posterLabel.contains("POSTER"))
        assertTrue(posterLabel.contains("Static Image"))
        assertFalse(posterLabel.contains("Blur", ignoreCase = true))

        val blurLabel = MainActivity.formatShortsBackdropButtonLabel("BLUR")
        assertTrue(blurLabel.contains("BLUR"))
        assertTrue(blurLabel.contains("40% Cooler Scissor Blur"))
    }

    @Test
    fun platformDestinationEnforcer_clampsTwitchKickSimulcastAndLocksBFramesZero() {
        val badTwitch = StreamSettings(
            platformPreset = "TWITCH",
            codec = "HEVC",
            width = 2560,
            height = 1440,
            targetBitrateKbps = 20000,
            audioBitrateKbps = 320,
            useVbr = true,
            hdr10Enabled = true,
            keyframeIntervalSec = 1,
            maxBFrames = 2
        )
        val (fixedTwitch, changedTwitch) = KeystoreVault.enforcePlatformLimits(badTwitch)
        assertTrue(changedTwitch)
        assertEquals("H264", fixedTwitch.codec)
        assertEquals(1920, fixedTwitch.width)
        assertEquals(1080, fixedTwitch.height)
        assertEquals(6000, fixedTwitch.targetBitrateKbps)
        assertEquals(160, fixedTwitch.audioBitrateKbps)
        assertFalse(fixedTwitch.useVbr)
        assertFalse(fixedTwitch.hdr10Enabled)
        assertEquals(2, fixedTwitch.keyframeIntervalSec)
        assertEquals(0, fixedTwitch.maxBFrames)

        val badKick = badTwitch.copy(platformPreset = "KICK", width = 3840, height = 2160, targetBitrateKbps = 30000)
        val (fixedKick, changedKick) = KeystoreVault.enforcePlatformLimits(badKick)
        assertTrue(changedKick)
        assertEquals("H264", fixedKick.codec)
        assertEquals(1920, fixedKick.width)
        assertEquals(1080, fixedKick.height)
        assertEquals(8000, fixedKick.targetBitrateKbps)
        assertEquals(160, fixedKick.audioBitrateKbps)
        assertFalse(fixedKick.useVbr)
        assertEquals(0, fixedKick.maxBFrames)

        val badSingleSim = StreamSettings(
            platformPreset = "YOUTUBE",
            simulcastTwitchEnabled = true,
            simulcastSplitEncode = false,
            codec = "HEVC",
            width = 2560,
            height = 1440,
            targetBitrateKbps = 18000,
            audioBitrateKbps = 256
        )
        val (fixedSingleSim, _) = KeystoreVault.enforcePlatformLimits(badSingleSim)
        assertEquals("H264", fixedSingleSim.codec)
        assertEquals(1920, fixedSingleSim.width)
        assertEquals(6000, fixedSingleSim.targetBitrateKbps)
        assertEquals(160, fixedSingleSim.audioBitrateKbps)

        val splitSim = badSingleSim.copy(simulcastSplitEncode = true, maxBFrames = 2)
        val (fixedSplitSim, _) = KeystoreVault.enforcePlatformLimits(splitSim)
        assertEquals("HEVC", fixedSplitSim.codec)
        assertEquals(2560, fixedSplitSim.width)
        assertEquals(18000, fixedSplitSim.targetBitrateKbps)
        assertEquals(0, fixedSplitSim.maxBFrames)
    }

    @Test
    fun crossPhoneClamping_handles720pOnlyAnd720p30OnlyBudgetEncoders() {
        val enc720p30Only = HardwareEncoderReport(
            codecKey = "H264",
            mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderName = "c2.budget.avc.encoder",
            supports1440p60 = false,
            supports1440p30 = false,
            supports1080p60 = false,
            supports1080p30 = false,
            supports720p60 = false,
            supports720p30 = true,
            supportsCbr = true,
            supportsVbr = true,
            maxBitrateMbps = 8,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        assertEquals("720p30", enc720p30Only.topResolutionTag())
        assertEquals("1080p30", enc720p30Only.copy(supports1080p30 = true).topResolutionTag())

        val scan720 = DeviceScanSummary(
            deviceModel = "Entry Phone",
            socModel = "Entry SoC",
            androidRelease = "13",
            sdkInt = 33,
            totalRamGb = 4,
            hevcHardware = null,
            h264Hardware = enc720p30Only,
            av1Hardware = null,
            recommendedTier = DeviceTier.LITE,
            recommendedCodec = "H264",
            recommendedWidth = 1280,
            recommendedHeight = 720,
            recommendedFps = 30
        )

        val imported1080p30 = StreamSettings(codec = "H264", width = 1920, height = 1080, fps = 30, targetBitrateKbps = 6000)
        val (clamped1, changed1) = KeystoreVault.clampImportedSettingsToHardware(imported1080p30, scan720)
        assertTrue(changed1)
        assertEquals(1280, clamped1.width)
        assertEquals(720, clamped1.height)
        assertEquals(30, clamped1.fps)

        val imported720p60 = StreamSettings(codec = "H264", width = 1280, height = 720, fps = 60, targetBitrateKbps = 5000)
        val (clamped2, changed2) = KeystoreVault.clampImportedSettingsToHardware(imported720p60, scan720)
        assertTrue(changed2)
        assertEquals(1280, clamped2.width)
        assertEquals(720, clamped2.height)
        assertEquals(30, clamped2.fps)
    }

    @Test
    fun videoDrainTransientRetryGuard_retriesBoundedTimesThenEscalates() {
        assertTrue(SolVideoPipeline.shouldRetryTransientCodecException(true, true, 0))
        assertTrue(SolVideoPipeline.shouldRetryTransientCodecException(true, true, SolVideoPipeline.MAX_TRANSIENT_CODEC_RETRIES - 1))
        assertFalse(SolVideoPipeline.shouldRetryTransientCodecException(true, true, SolVideoPipeline.MAX_TRANSIENT_CODEC_RETRIES))
        assertFalse(SolVideoPipeline.shouldRetryTransientCodecException(false, true, 0))
        assertFalse(SolVideoPipeline.shouldRetryTransientCodecException(true, false, 0))
    }

    @Test
    fun fourKFallbackLadder_stepsThrough4k30And1440p60Before1440p30() {
        val ultraEnc = HardwareEncoderReport(
            codecKey = "HEVC",
            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
            encoderName = "c2.ultra.hevc.encoder",
            supports4k60 = true,
            supports4k30 = true,
            supports1440p60 = true,
            supports1440p30 = true,
            supports1080p60 = true,
            supports1080p30 = true,
            supportsCbr = true,
            supportsVbr = true,
            complexityMin = 0,
            complexityMax = 0,
            verifiedSurfaceConfigure = true,
            verifiedRealEncode = true
        )
        val ladder = SolVideoPipeline.buildResolutionFallbackLadder(ultraEnc, 3840, 2160, 60)
        assertEquals(Triple(3840, 2160, 60), ladder[0])
        assertEquals(Triple(3840, 2160, 30), ladder[1])
        assertEquals(Triple(2560, 1440, 60), ladder[2])
        assertEquals(Triple(2560, 1440, 30), ladder[3])
    }

    @Test
    fun verifiedSocThermalZoneFilter_acceptsCpuGpuZonesAndRejectsBatterySkin() {
        assertTrue(DiagnosticsLogger.isVerifiedSocThermalZoneType("cpu0-thermal"))
        assertTrue(DiagnosticsLogger.isVerifiedSocThermalZoneType("soc_therm"))
        assertTrue(DiagnosticsLogger.isVerifiedSocThermalZoneType("G3D"))
        assertTrue(DiagnosticsLogger.isVerifiedSocThermalZoneType("BIG"))
        assertFalse(DiagnosticsLogger.isVerifiedSocThermalZoneType("battery"))
        assertFalse(DiagnosticsLogger.isVerifiedSocThermalZoneType("usb_port"))
        assertFalse(DiagnosticsLogger.isVerifiedSocThermalZoneType("skin-therm"))
        assertFalse(DiagnosticsLogger.isVerifiedSocThermalZoneType("quiet-therm"))
        assertFalse(DiagnosticsLogger.isVerifiedSocThermalZoneType(""))
    }

    @Test
    fun idleHardwareHealthBanner_usesThermalPressureLabelAndHandlesMissingTemp() {
        val missingTemp = LiveHardwareHealth(
            batteryTempC = 0f,
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroomRatio = 0.42f,
            socThermalLoadPercent = 42,
            availRamGb = 3.5f,
            totalRamGb = 8,
            isPluggedIn = true,
            powerSourceLabel = "Bypass Charging (USB-PD)"
        )
        val banner = missingTemp.toIdleStatusBanner()
        assertTrue(banner.contains("Idle Temp: N/A"))
        assertTrue(banner.contains("Thermal Pressure: 42%"))
        assertFalse(banner.contains("SoC Load"))
        assertTrue(banner.contains("⚡ Bypass Charging (USB-PD)"))
        assertFalse(banner.contains("⚡ ⚡"))
    }

    // === v1.5.2 AUDIO HARDENING, RESAMPLER CONTINUITY & PLAY STORE URL TESTS ===

    @Test
    fun micDspSustainedSpeechAndMute_freezeNoiseFloorAgainstDrift() {
        val dsp = MicDspProcessor(48000).apply {
            applyHardwareAcousticMode(HardwareAcousticMode.PHONE_STUDIO)
            applySettings(
                StreamSettings(
                    voiceGenderProfile = "MALE",
                    voicePreset = "SOL_LUXE",
                    noiseSuppressMode = "LIGHT",
                    rnnoiseLevel = 2,
                    noiseGateEnabled = true,
                    micGainPercent = 100
                )
            )
        }

        val periodSamples = 2400
        val vocalCycle = FloatArray(periodSamples) { idx ->
            val t = idx.toDouble() / 48000.0
            (0.10 * sin(2.0 * PI * 140.0 * t) +
                0.06 * sin(2.0 * PI * 420.0 * t) +
                0.03 * sin(2.0 * PI * 1400.0 * t)).toFloat()
        }

        val frame = FloatArray(480)
        var finalSpeechRms = 0f
        for (f in 0 until 18_000) {
            val offset = (f % 5) * 480
            System.arraycopy(vocalCycle, offset, frame, 0, 480)
            dsp.processMonoFrameInPlace(frame, 480)
            if (f == 17_999) {
                finalSpeechRms = sqrt(frame.fold(0f) { acc, v -> acc + v * v } / frame.size)
            }
        }

        assertTrue("Sustained 3-minute speech must stay detected by VAD", dsp.vadSpeechActive)
        assertTrue(
            "Noise floor must stay frozen during 3-minute sustained speech (was ${dsp.lastNoiseFloorDb} dB)",
            dsp.lastNoiseFloorDb < -52.0f
        )
        assertTrue("Output RMS after 3 minutes of speech must remain clear (>0.05f), was $finalSpeechRms", finalSpeechRms > 0.05f)

        val floorBeforeMute = dsp.lastNoiseFloorDb
        dsp.streamMicMuted = true
        repeat(50) {
            frame.fill(0f)
            dsp.processMonoFrameInPlace(frame, 480)
        }
        assertEquals(
            "Noise floor must stay frozen during mute instead of dropping to -80 dB",
            floorBeforeMute,
            dsp.lastNoiseFloorDb,
            0.25f
        )
    }

    @Test
    fun linearMonoResampler48k_preservesPhaseContinuityAndCallerBufferAcrossBlocks() {
        for (srcRate in listOf(44100, 16000)) {
            val resampler = LinearMonoResampler48k(srcRate)
            assertEquals(1, resampler.causalDelayInputSamples)
            val n = resampler.sourceSamplesPer10ms
            val step = n.toDouble() / SolDualAudioEngine.MONO_SAMPLES_PER_10MS.toDouble()
            val dest = FloatArray(SolDualAudioEngine.MONO_SAMPLES_PER_10MS)
            var prevBlockTail = 0f

            for (block in 0 until 5) {
                val src = ShortArray(n) { k ->
                    val t = (block * n + k).toDouble() / srcRate.toDouble()
                    (0.5 * sin(2.0 * PI * 440.0 * t) * 32767.0).roundToInt().toShort()
                }
                resampler.resample10msPcm16To480Float(src, n, dest)

                if (block >= 1) {
                    val boundaryJump = abs(dest[0] - prevBlockTail)
                    assertTrue(
                        "Resampler $srcRate Hz block $block boundary jump ($boundaryJump) must stay smooth (<0.035f)",
                        boundaryJump < 0.035f
                    )
                    var maxErr = 0f
                    for (outIdx in dest.indices) {
                        val expectedTimeSec = (block * n + outIdx * step - resampler.causalDelayInputSamples) / srcRate.toDouble()
                        val expected = (0.5 * sin(2.0 * PI * 440.0 * expectedTimeSec)).toFloat()
                        val err = abs(dest[outIdx] - expected)
                        if (err > maxErr) maxErr = err
                    }
                    assertTrue(
                        "Resampler $srcRate Hz block $block phase/amplitude max error ($maxErr) must be < 0.006f",
                        maxErr < 0.006f
                    )
                }
                prevBlockTail = dest[dest.lastIndex]
            }

            val shortBuf = ShortArray(n) { 12345 }
            resampler.resample10msPcm16To480Float(shortBuf, n / 2, dest)
            assertEquals(12345.toShort(), shortBuf[n - 1])
        }
    }

    @Test
    fun micRecoveryGuard_blocksHealthySilenceAndEnforces15sCooldown() {
        assertFalse(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = 1000,
                osReportedSilenced = false,
                elapsedSinceLastRecoveryMs = SolDualAudioEngine.MIC_RECOVERY_COOLDOWN_MS + 5_000L
            )
        )
        assertFalse(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = SolDualAudioEngine.MIC_RECOVERY_READ_ERROR_FRAMES + 10,
                consecutiveExactZeroFrames = SolDualAudioEngine.MIC_RECOVERY_SILENCED_FRAMES + 10,
                osReportedSilenced = true,
                elapsedSinceLastRecoveryMs = 5_000L
            )
        )
        assertTrue(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = SolDualAudioEngine.MIC_RECOVERY_READ_ERROR_FRAMES,
                consecutiveExactZeroFrames = 0,
                osReportedSilenced = false,
                elapsedSinceLastRecoveryMs = SolDualAudioEngine.MIC_RECOVERY_COOLDOWN_MS
            )
        )
        assertFalse(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = SolDualAudioEngine.MIC_RECOVERY_SILENCED_FRAMES - 1,
                osReportedSilenced = true,
                elapsedSinceLastRecoveryMs = SolDualAudioEngine.MIC_RECOVERY_COOLDOWN_MS
            )
        )
        assertTrue(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = SolDualAudioEngine.MIC_RECOVERY_SILENCED_FRAMES,
                osReportedSilenced = true,
                elapsedSinceLastRecoveryMs = SolDualAudioEngine.MIC_RECOVERY_COOLDOWN_MS
            )
        )
        assertFalse(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = SolDualAudioEngine.MIC_RECOVERY_UNKNOWN_ZERO_FRAMES - 1,
                osReportedSilenced = null,
                elapsedSinceLastRecoveryMs = SolDualAudioEngine.MIC_RECOVERY_COOLDOWN_MS
            )
        )
        assertTrue(
            SolDualAudioEngine.shouldTriggerMicRecovery(
                consecutiveReadErrors = 0,
                consecutiveExactZeroFrames = SolDualAudioEngine.MIC_RECOVERY_UNKNOWN_ZERO_FRAMES,
                osReportedSilenced = null,
                elapsedSinceLastRecoveryMs = SolDualAudioEngine.MIC_RECOVERY_COOLDOWN_MS
            )
        )
    }

    @Test
    fun aacDrainTransientRetryAndPlayStoreUrlBuilder_behaveCleanly() {
        assertTrue(SolDualAudioEngine.shouldRetryTransientAacException(true, true, 0))
        assertTrue(SolDualAudioEngine.shouldRetryTransientAacException(true, true, SolDualAudioEngine.MAX_TRANSIENT_AAC_RETRIES - 1))
        assertFalse(SolDualAudioEngine.shouldRetryTransientAacException(true, true, SolDualAudioEngine.MAX_TRANSIENT_AAC_RETRIES))
        assertFalse(SolDualAudioEngine.shouldRetryTransientAacException(false, true, 0))
        assertFalse(SolDualAudioEngine.shouldRetryTransientAacException(true, false, 0))

        val (marketUrl, webUrl) = DashboardDialogs.buildPlayStoreListingUrls("com.solgaming.solstreamstudio")
        assertEquals("market://details?id=com.solgaming.solstreamstudio", marketUrl)
        assertEquals("https://play.google.com/store/apps/details?id=com.solgaming.solstreamstudio", webUrl)
    }

    // === v1.6.0 – v1.6.6 SOLSHORTS™ STUDIO 3-TIER CAPTURE COOLER & POST-CALL BT SCO SETTLE TESTS ===

    @Test
    fun shortsCaptureCooler_adapts3Tiers1600Cool1760BalancedAnd1920Sharp() {
        // Tier 1: FIT or mild zoom (<=125%) without Loupes -> 1600x738 (-53% SurfaceFlinger bandwidth)
        val (wFit, hFit) = SolVideoPipeline.scaleCaptureForShortsCooler(
            rawW = 2340,
            rawH = 1080,
            framingMode = "FIT",
            smartZoomPercent = 100,
            coolerEnabled = true,
            hasActiveLoupes = false
        )
        assertEquals(1600, wFit)
        assertEquals(738, hFit)
        assertEquals(0, wFit % 2)
        assertEquals(0, hFit % 2)

        assertEquals(
            1600 to 738,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "SMART", 115, coolerEnabled = true, hasActiveLoupes = false)
        )

        // Tier 2 (v1.6.5 Balanced): SMART 135%..160% OR active Tactical Loupes -> 1760x812 (-43.5% BW, -16% cooler vs 1920)
        assertEquals(
            1760 to 812,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "SMART", 135, coolerEnabled = true, hasActiveLoupes = false)
        )
        assertEquals(
            1760 to 812,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "SMART", 150, coolerEnabled = true, hasActiveLoupes = false)
        )
        assertEquals(
            1760 to 812,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "FIT", 100, coolerEnabled = true, hasActiveLoupes = true)
        )

        // Tier 3 (Sharp): FILL or extreme zoom SMART >= 175% -> 1920x886 (-33% BW, zero upscaling past 1760)
        assertEquals(
            1920 to 886,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "SMART", 175, coolerEnabled = true, hasActiveLoupes = false)
        )
        assertEquals(
            1920 to 886,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "FILL", 100, coolerEnabled = true, hasActiveLoupes = false)
        )

        // Cooler OFF preserves full raw panel capture untouched
        assertEquals(
            2340 to 1080,
            SolVideoPipeline.scaleCaptureForShortsCooler(2340, 1080, "SMART", 150, coolerEnabled = false)
        )
        // Smaller displays never upscale
        assertEquals(
            1280 to 720,
            SolVideoPipeline.scaleCaptureForShortsCooler(1280, 720, "FIT", 100, coolerEnabled = true)
        )
    }

    @Test
    fun shortsVerticalAnchorAndTacticalLoupes_computeNonOverlappingAspectSafeBounds() {
        assertEquals(
            0.20f,
            SolVideoPipeline.computeShortsVerticalOffsetNdc(true, true, "SMART", 0.39f, "ABOVE_CHAT"),
            1e-4f
        )
        assertEquals(
            0.0f,
            SolVideoPipeline.computeShortsVerticalOffsetNdc(true, true, "SMART", 0.39f, "CENTER"),
            1e-4f
        )
        assertEquals(
            0.0f,
            SolVideoPipeline.computeShortsVerticalOffsetNdc(true, true, "FILL", 1.0f, "ABOVE_CHAT"),
            1e-4f
        )
        assertEquals(
            0.0f,
            SolVideoPipeline.computeShortsVerticalOffsetNdc(false, true, "SMART", 0.39f, "ABOVE_CHAT"),
            1e-4f
        )
        assertEquals(
            0.06f,
            SolVideoPipeline.computeShortsVerticalOffsetNdc(true, true, "SMART", 0.78f, "ABOVE_CHAT"),
            1e-4f
        )

        assertNull(SolVideoPipeline.resolveShortsLoupeSourceCrop("OFF", isMinimap = true))
        assertNull(SolVideoPipeline.resolveShortsLoupeSourceCrop("OFF", isMinimap = false))

        val scoreCrop = SolVideoPipeline.resolveShortsLoupeSourceCrop("TOP_LEFT_FEED", isMinimap = false)
        val minimapCrop = SolVideoPipeline.resolveShortsLoupeSourceCrop("TOP_RIGHT", isMinimap = true)
        assertNotNull(scoreCrop)
        assertNotNull(minimapCrop)

        val srcW = 2340f
        val srcH = 1080f
        val dstAspect = 1080f / 1920f
        val scoreAspect = ((scoreCrop!!.x1 - scoreCrop.x0) * srcW) / ((scoreCrop.yBot - scoreCrop.yTop) * srcH)
        val mapAspect = ((minimapCrop!!.x1 - minimapCrop.x0) * srcW) / ((minimapCrop.yBot - minimapCrop.yTop) * srcH)

        val scoreDest = SolVideoPipeline.computeShortsLoupeDestNdc(
            slotLeftNdc = -0.94f,
            slotRightNdc = -0.02f,
            slotBottomNdc = 0.52f,
            slotTopNdc = 0.86f,
            cropAspect = scoreAspect,
            dstAspect = dstAspect,
            alignRight = false
        )
        val mapDest = SolVideoPipeline.computeShortsLoupeDestNdc(
            slotLeftNdc = 0.02f,
            slotRightNdc = 0.94f,
            slotBottomNdc = 0.52f,
            slotTopNdc = 0.86f,
            cropAspect = mapAspect,
            dstAspect = dstAspect,
            alignRight = true
        )
        assertNotNull(scoreDest)
        assertNotNull(mapDest)
        assertTrue("Score+Feed and Minimap loupes must never overlap", scoreDest!!.right < mapDest!!.left)
        assertTrue(scoreDest.left >= -0.98f && scoreDest.top <= 0.98f)
        assertTrue(mapDest.right <= 0.98f && mapDest.top <= 0.98f)

        val actualScorePixelAspect = ((scoreDest.right - scoreDest.left) / (scoreDest.top - scoreDest.bottom)) * dstAspect
        val actualMapPixelAspect = ((mapDest.right - mapDest.left) / (mapDest.top - mapDest.bottom)) * dstAspect
        assertEquals(scoreAspect, actualScorePixelAspect, 0.005f)
        assertEquals(mapAspect, actualMapPixelAspect, 0.005f)
    }

    @Test
    fun shortsMinimapLoupePrivacyGuard_suppressesLoupeWhenBlurShieldCoversSameCorner() {
        assertTrue(SolVideoPipeline.isMinimapLoupeSuppressedByShield("TOP_RIGHT", true, "TOP_RIGHT"))
        assertTrue(SolVideoPipeline.isMinimapLoupeSuppressedByShield("TOP_RIGHT", true, "TOP_RIGHT_LARGE"))
        assertTrue(SolVideoPipeline.isMinimapLoupeSuppressedByShield("TOP_LEFT", true, "TOP_LEFT"))
        assertFalse(SolVideoPipeline.isMinimapLoupeSuppressedByShield("TOP_RIGHT", true, "TOP_LEFT"))
        assertFalse(SolVideoPipeline.isMinimapLoupeSuppressedByShield("TOP_RIGHT", false, "TOP_RIGHT"))
        assertFalse(SolVideoPipeline.isMinimapLoupeSuppressedByShield("OFF", true, "TOP_RIGHT"))
    }

    @Test
    fun shortsSettingsSanitizersAndPlatformNormalizer_preserveUnlockedYoutubeShorts() {
        assertEquals("CENTER", KeystoreVault.sanitizeShortsVerticalAnchor("invalid"))
        assertEquals("ABOVE_CHAT", KeystoreVault.sanitizeShortsVerticalAnchor(" above_chat "))
        assertEquals("OFF", KeystoreVault.sanitizeShortsMinimapLoupe("BOTTOM_LEFT"))
        assertEquals("TOP_RIGHT", KeystoreVault.sanitizeShortsMinimapLoupe("top_right"))
        assertEquals("TOP_LEFT_FEED", KeystoreVault.sanitizeShortsScoreLoupe(" top_left_feed "))
        assertEquals("OFF", KeystoreVault.sanitizeShortsScoreLoupe("unknown"))

        val dirtyTwitch = StreamSettings(platformPreset = "  twitch ", codec = "HEVC", targetBitrateKbps = 20000)
        val (fixedTwitch, _) = KeystoreVault.enforcePlatformLimits(dirtyTwitch)
        assertEquals("TWITCH", fixedTwitch.platformPreset)
        assertEquals("H264", fixedTwitch.codec)
        assertEquals(6000, fixedTwitch.targetBitrateKbps)

        val unlockedYtShorts = StreamSettings(
            platformPreset = "YOUTUBE",
            isVertical = true,
            codec = "HEVC",
            width = 2560,
            height = 1440,
            fps = 60,
            targetBitrateKbps = 25000,
            shortsVerticalAnchor = "ABOVE_CHAT",
            shortsMinimapLoupe = "TOP_RIGHT",
            shortsScoreLoupe = "TOP_LEFT_FEED",
            shortsHeaderLayout = true,
            shortsCaptureCooler = false
        )
        val (enforcedYt, changedYt) = KeystoreVault.enforcePlatformLimits(unlockedYtShorts)
        assertFalse(changedYt)
        assertEquals(2560, enforcedYt.width)
        assertEquals(25000, enforcedYt.targetBitrateKbps)
        assertFalse(enforcedYt.shortsCaptureCooler)
    }

    @Test
    fun postCallBtScoSettleDelayAndDecidegreeThermalParser_behaveAccurately() {
        assertEquals(1_500L, SolDualAudioEngine.POST_CALL_SETTLE_DELAY_MS)
        assertFalse(SolDualAudioEngine.shouldDeferPostCallMicRestore(10_000L, 0L))
        assertTrue(SolDualAudioEngine.shouldDeferPostCallMicRestore(10_000L, 11_500L))
        assertTrue(SolDualAudioEngine.shouldDeferPostCallMicRestore(11_499L, 11_500L))
        assertFalse(SolDualAudioEngine.shouldDeferPostCallMicRestore(11_500L, 11_500L))
        assertFalse(SolDualAudioEngine.shouldDeferPostCallMicRestore(13_000L, 11_500L))

        assertEquals(42.5f, DiagnosticsLogger.parseThermalZoneTempC(42_500L), 0.01f)
        assertEquals(42.5f, DiagnosticsLogger.parseThermalZoneTempC(425L), 0.01f)
        assertEquals(42.0f, DiagnosticsLogger.parseThermalZoneTempC(42L), 0.01f)
        assertEquals(-1f, DiagnosticsLogger.parseThermalZoneTempC(5_000L), 0.01f)
        assertEquals(-1f, DiagnosticsLogger.parseThermalZoneTempC(150_000L), 0.01f)
    }

    @Test
    fun shortsOverlaySummaryAndButtonLabels_reflectActiveLoupesAndShieldSuppression() {
        assertEquals("Pos:ABOVE", SolStreamService.formatCompactShortsAnchorTag("ABOVE_CHAT"))
        assertEquals("Pos:CENTER", SolStreamService.formatCompactShortsAnchorTag("CENTER"))
        assertEquals("MapL:TR", SolStreamService.formatCompactShortsMinimapLoupeTag("TOP_RIGHT", false))
        assertEquals("MapL:SHIELD", SolStreamService.formatCompactShortsMinimapLoupeTag("TOP_RIGHT", true))
        assertEquals("MapL:OFF", SolStreamService.formatCompactShortsMinimapLoupeTag("OFF", false))
        assertEquals("FeedL:TL+K", SolStreamService.formatCompactShortsScoreLoupeTag("TOP_LEFT_FEED"))
        assertEquals("FeedL:OFF", SolStreamService.formatCompactShortsScoreLoupeTag("OFF"))

        assertTrue(MainActivity.formatShortsScoreLoupeButtonLabel("TOP_LEFT_FEED").contains("Killfeed"))
        assertEquals("Score+Feed Loupe: OFF", MainActivity.formatShortsScoreLoupeButtonLabel("OFF"))
        assertTrue(MainActivity.formatShortsMinimapLoupeButtonLabel("TOP_RIGHT", suppressedByShield = true).contains("Paused by Blur"))
        assertEquals("Minimap Loupe: OFF", MainActivity.formatShortsMinimapLoupeButtonLabel("OFF", suppressedByShield = true))

        val shortsWithLoupes = StreamSettings(
            isVertical = true,
            shortsMinimapLoupe = "TOP_RIGHT",
            shortsScoreLoupe = "TOP_LEFT_FEED",
            shortsHeaderLayout = true
        )
        val summary = SolStreamService.buildActiveOverlaysSummary(shortsWithLoupes)
        assertTrue(summary.contains("MapLoupe (TR)"))
        assertTrue(summary.contains("ScoreLoupe (TL+Feed)"))
        assertTrue(summary.contains("ShortsHeader"))

        val shieldedSummary = SolStreamService.buildActiveOverlaysSummary(
            shortsWithLoupes.copy(minimapShieldEnabled = true, minimapShieldCorner = "TOP_RIGHT")
        )
        assertFalse(shieldedSummary.contains("MapLoupe"))
        assertTrue(shieldedSummary.contains("ScoreLoupe (TL+Feed)"))
        assertTrue(shieldedSummary.contains("MapBlur (TOP_RIGHT)"))
    }

    // === v1.6.1 SHORTS SAFE-STACK, TIGHT CROPS, EMA SMOOTHER & CAPTURE COOLER GATE UNIT TESTS ===

    @Test
    fun shortsTopLayout_guaranteesZeroOverlapAcrossModesAB1B2CAndAboveChat() {
        val topSafe = SolHudAndQrRenderer.SHORTS_TOP_SAFE_NDC
        assertEquals(0.700f, topSafe, 1e-4f)

        val modeA = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.350f,
            hasScoreLoupe = true,
            hasMinimapLoupe = true,
            loupesPaused = false,
            shortsHeaderLayout = false,
            hudEnabled = false,
            qrEnabled = false,
            pngTuberEnabled = false
        )
        assertTrue(modeA.hasLoupeBand)
        assertNull(modeA.hudRect)
        assertNull(modeA.pngTuberRect)
        assertNull(modeA.qrRect)
        assertTrue("Mode A Loupes must stay below YT 15% header", modeA.loupeTopNdc <= topSafe + 1e-4f)
        assertTrue("Mode A Loupes must stay above gameplay", modeA.loupeBottomNdc > 0.350f)
        assertEquals(-0.96f, modeA.scoreSlotLeftNdc, 1e-4f)
        assertEquals(0.14f, modeA.scoreSlotRightNdc, 1e-4f)
        assertEquals(0.20f, modeA.minimapSlotLeftNdc, 1e-4f)
        assertEquals(0.96f, modeA.minimapSlotRightNdc, 1e-4f)
        assertTrue("Score (55%) and Minimap (38%) slots must keep horizontal gap", modeA.scoreSlotRightNdc < modeA.minimapSlotLeftNdc)

        val modeB1 = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.350f,
            hasScoreLoupe = true,
            hasMinimapLoupe = true,
            loupesPaused = false,
            shortsHeaderLayout = true,
            hudEnabled = true,
            qrEnabled = false,
            pngTuberEnabled = true,
            pngTuberBounceNdc = 0.014f
        )
        assertTrue(modeB1.hasLoupeBand)
        assertNotNull(modeB1.hudRect)
        assertNotNull(modeB1.pngTuberRect)
        assertNull(modeB1.qrRect)
        assertFalse("SolHUD and PNGTuber must never overlap in Mode B1", modeB1.hudRect!!.overlaps(modeB1.pngTuberRect!!))
        assertTrue(modeB1.hudRect!!.top <= topSafe + 1e-4f)
        assertTrue(modeB1.pngTuberRect!!.top <= topSafe + 1e-4f)
        assertTrue("Row 1 SolHUD must sit strictly above Row 2 Loupes", modeB1.hudRect!!.bottom > modeB1.loupeTopNdc)
        assertTrue("Row 1 PNGTuber must sit strictly above Row 2 Loupes", modeB1.pngTuberRect!!.bottom > modeB1.loupeTopNdc)

        val modeB2 = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.350f,
            hasScoreLoupe = true,
            hasMinimapLoupe = true,
            loupesPaused = false,
            shortsHeaderLayout = true,
            hudEnabled = true,
            qrEnabled = true,
            pngTuberEnabled = true,
            pngTuberBounceNdc = 0.014f
        )
        assertTrue(modeB2.hasLoupeBand)
        val hudB2 = modeB2.hudRect!!
        val avB2 = modeB2.pngTuberRect!!
        val qrB2 = modeB2.qrRect!!
        assertFalse(hudB2.overlaps(avB2))
        assertFalse(hudB2.overlaps(qrB2))
        assertFalse(avB2.overlaps(qrB2))
        assertTrue(hudB2.top <= topSafe + 1e-4f && avB2.top <= topSafe + 1e-4f && qrB2.top <= topSafe + 1e-4f)
        assertTrue(hudB2.bottom > modeB2.loupeTopNdc && avB2.bottom > modeB2.loupeTopNdc && qrB2.bottom > modeB2.loupeTopNdc)

        val modeC = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.350f,
            hasScoreLoupe = true,
            hasMinimapLoupe = true,
            loupesPaused = true,
            shortsHeaderLayout = true,
            hudEnabled = true,
            qrEnabled = true,
            pngTuberEnabled = true
        )
        assertFalse(modeC.hasLoupeBand)
        assertFalse(modeC.hudRect!!.overlaps(modeC.pngTuberRect!!))
        assertFalse(modeC.pngTuberRect!!.overlaps(modeC.qrRect!!))
        assertTrue(modeC.qrRect!!.top <= topSafe + 1e-4f)

        val aboveChat = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.460f,
            hasScoreLoupe = true,
            hasMinimapLoupe = true,
            loupesPaused = false,
            shortsHeaderLayout = true,
            hudEnabled = true,
            qrEnabled = true,
            pngTuberEnabled = true,
            pngTuberBounceNdc = 0.014f
        )
        assertTrue(aboveChat.hasLoupeBand)
        assertFalse(aboveChat.hudRect!!.overlaps(aboveChat.pngTuberRect!!))
        assertFalse(aboveChat.pngTuberRect!!.overlaps(aboveChat.qrRect!!))
        assertTrue(aboveChat.qrRect!!.top <= topSafe + 1e-4f)
        assertTrue(aboveChat.qrRect!!.bottom > aboveChat.loupeTopNdc)
        assertTrue(aboveChat.loupeBottomNdc > 0.460f)

        val mvp = FloatArray(16)
        SolHudAndQrRenderer.computeRectQuadMvp(mvp, qrB2)
        assertEquals(qrB2.left, mvp[12] - mvp[0], 1e-4f)
        assertEquals(qrB2.right, mvp[12] + mvp[0], 1e-4f)
        assertEquals(qrB2.bottom, mvp[13] - mvp[5], 1e-4f)
        assertEquals(qrB2.top, mvp[13] + mvp[5], 1e-4f)
    }

    @Test
    fun shortsLoupeCrops_v161TightBoundsClearStrayHudIconsAndUnclipRightEdge() {
        val mapTr = SolVideoPipeline.resolveShortsLoupeSourceCrop("TOP_RIGHT", isMinimap = true)!!
        assertEquals(0.835f, mapTr.x0, 1e-4f)
        assertEquals(0.015f, mapTr.yTop, 1e-4f)
        assertEquals(1.00f, mapTr.x1, 1e-4f)
        assertEquals(0.265f, mapTr.yBot, 1e-4f)

        val mapTl = SolVideoPipeline.resolveShortsLoupeSourceCrop("TOP_LEFT", isMinimap = true)!!
        assertEquals(0.00f, mapTl.x0, 1e-4f)
        assertEquals(0.015f, mapTl.yTop, 1e-4f)
        assertEquals(0.165f, mapTl.x1, 1e-4f)
        assertEquals(0.265f, mapTl.yBot, 1e-4f)

        val scoreFeed = SolVideoPipeline.resolveShortsLoupeSourceCrop("TOP_LEFT_FEED", isMinimap = false)!!
        assertEquals(0.00f, scoreFeed.x0, 1e-4f)
        assertEquals(0.00f, scoreFeed.yTop, 1e-4f)
        assertEquals(0.28f, scoreFeed.x1, 1e-4f)
        assertEquals(0.27f, scoreFeed.yBot, 1e-4f)
    }

    @Test
    fun shortsCaptureCooler_bypassesCapAbove1080pVertical() {
        assertEquals(
            1600 to 738,
            SolVideoPipeline.scaleCaptureForShortsCooler(
                rawW = 2340,
                rawH = 1080,
                framingMode = "FIT",
                smartZoomPercent = 100,
                coolerEnabled = true,
                outShortSidePx = 1080
            )
        )
        assertEquals(
            1760 to 812,
            SolVideoPipeline.scaleCaptureForShortsCooler(
                rawW = 2340,
                rawH = 1080,
                framingMode = "SMART",
                smartZoomPercent = 150,
                coolerEnabled = true,
                outShortSidePx = 1080
            )
        )
        assertEquals(
            1920 to 886,
            SolVideoPipeline.scaleCaptureForShortsCooler(
                rawW = 2340,
                rawH = 1080,
                framingMode = "FILL",
                smartZoomPercent = 100,
                coolerEnabled = true,
                outShortSidePx = 1080
            )
        )
        assertEquals(
            2340 to 1080,
            SolVideoPipeline.scaleCaptureForShortsCooler(
                rawW = 2340,
                rawH = 1080,
                framingMode = "SMART",
                smartZoomPercent = 150,
                coolerEnabled = true,
                outShortSidePx = 1440
            )
        )
        assertEquals(
            3200 to 1440,
            SolVideoPipeline.scaleCaptureForShortsCooler(
                rawW = 3200,
                rawH = 1440,
                framingMode = "FIT",
                smartZoomPercent = 100,
                coolerEnabled = true,
                outShortSidePx = 2160
            )
        )
    }

    @Test
    fun solHudBitrateSmoother_preventsAbruptZeroPointOneMbpsStaticFrameFlashes() {
        assertEquals(14.0f, SolHudAndQrRenderer.smoothHudBitrateMbps(0f, 14.0f), 1e-4f)

        val afterDip = SolHudAndQrRenderer.smoothHudBitrateMbps(14.0f, 0.1f)
        assertEquals(9.135f, afterDip, 0.01f)
        assertTrue(afterDip > 8.5f)

        val afterRecovery = SolHudAndQrRenderer.smoothHudBitrateMbps(afterDip, 14.0f)
        assertTrue(afterRecovery > 10.5f)

        assertEquals(12.5f, SolHudAndQrRenderer.smoothHudBitrateMbps(12.5f, Float.NaN), 1e-4f)
        assertEquals(12.5f, SolHudAndQrRenderer.smoothHudBitrateMbps(12.5f, -3.0f), 1e-4f)
    }

    @Test
    fun shortsLoupesPauseToggle_hidesLoupesWithoutMutatingSavedCropModes() {
        val savedSettings = StreamSettings(
            isVertical = true,
            shortsScoreLoupe = "TOP_LEFT_FEED",
            shortsMinimapLoupe = "TOP_RIGHT"
        )
        val activeLayout = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.350f,
            hasScoreLoupe = savedSettings.shortsScoreLoupe != "OFF",
            hasMinimapLoupe = savedSettings.shortsMinimapLoupe != "OFF",
            loupesPaused = false,
            shortsHeaderLayout = false,
            hudEnabled = false,
            qrEnabled = false,
            pngTuberEnabled = false
        )
        val pausedLayout = SolHudAndQrRenderer.computeShortsTopLayout(
            dstW = 1080,
            dstH = 1920,
            gameTopNdc = 0.350f,
            hasScoreLoupe = savedSettings.shortsScoreLoupe != "OFF",
            hasMinimapLoupe = savedSettings.shortsMinimapLoupe != "OFF",
            loupesPaused = true,
            shortsHeaderLayout = false,
            hudEnabled = false,
            qrEnabled = false,
            pngTuberEnabled = false
        )
        assertTrue(activeLayout.hasLoupeBand)
        assertFalse(pausedLayout.hasLoupeBand)
        assertEquals("TOP_LEFT_FEED", savedSettings.shortsScoreLoupe)
        assertEquals("TOP_RIGHT", savedSettings.shortsMinimapLoupe)

        val a = SolHudAndQrRenderer.NdcRect(-0.5f, 0.0f, 0.0f, 0.5f)
        val bTouching = SolHudAndQrRenderer.NdcRect(0.0f, 0.0f, 0.5f, 0.5f)
        val cOverlapping = SolHudAndQrRenderer.NdcRect(-0.1f, 0.1f, 0.4f, 0.4f)
        assertFalse(a.overlaps(bTouching))
        assertTrue(a.overlaps(cOverlapping))
    }

    @Test
    fun playStoreListingUrls_trimAndFallbackCleanlyOnBlankPackage() {
        val (trimmedMarket, trimmedWeb) = DashboardDialogs.buildPlayStoreListingUrls("  com.solgaming.solstreamstudio  ")
        assertEquals("market://details?id=com.solgaming.solstreamstudio", trimmedMarket)
        assertEquals("https://play.google.com/store/apps/details?id=com.solgaming.solstreamstudio", trimmedWeb)

        val (fallbackMarket, fallbackWeb) = DashboardDialogs.buildPlayStoreListingUrls("   ")
        assertEquals("market://details?id=com.solgaming.solstreamstudio", fallbackMarket)
        assertEquals("https://play.google.com/store/apps/details?id=com.solgaming.solstreamstudio", fallbackWeb)
    }

    // === v1.6.2 YOUTUBE MOBILE GOP GUARD, 12-HOUR AM/PM CLOCK & VERTICAL INIT TESTS ===

    @Test
    fun pacingSyncFrameGuard_forcesIdrOnSceneTransitionsAndRespectsInterval() {
        assertTrue(
            SolVideoPipeline.shouldRequestPacingSyncFrame(
                sceneChanged = false,
                fpsChanged = true,
                effectiveFps = 30,
                targetFps = 60,
                elapsedSinceLastSyncMs = 0L,
                keyframeIntervalSec = 2
            )
        )
        assertTrue(
            SolVideoPipeline.shouldRequestPacingSyncFrame(
                sceneChanged = true,
                fpsChanged = false,
                effectiveFps = 60,
                targetFps = 60,
                elapsedSinceLastSyncMs = 100L,
                keyframeIntervalSec = 2
            )
        )
        assertFalse(
            SolVideoPipeline.shouldRequestPacingSyncFrame(
                sceneChanged = false,
                fpsChanged = false,
                effectiveFps = 30,
                targetFps = 60,
                elapsedSinceLastSyncMs = 1999L,
                keyframeIntervalSec = 2
            )
        )
        assertTrue(
            SolVideoPipeline.shouldRequestPacingSyncFrame(
                sceneChanged = false,
                fpsChanged = false,
                effectiveFps = 30,
                targetFps = 60,
                elapsedSinceLastSyncMs = 2000L,
                keyframeIntervalSec = 2
            )
        )
        assertFalse(
            SolVideoPipeline.shouldRequestPacingSyncFrame(
                sceneChanged = false,
                fpsChanged = false,
                effectiveFps = 60,
                targetFps = 60,
                elapsedSinceLastSyncMs = 5000L,
                keyframeIntervalSec = 2
            )
        )
    }

    @Test
    fun wallClock12HourFormatter_rendersMidnightNoonAndEveningWithAmPm() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("12:00:00 AM", DiagnosticsLogger.formatWallClock12Hour(0L, utc))
        assertEquals(
            "09:05:03 AM",
            DiagnosticsLogger.formatWallClock12Hour((9L * 3600L + 5L * 60L + 3L) * 1000L, utc)
        )
        assertEquals(
            "12:00:00 PM",
            DiagnosticsLogger.formatWallClock12Hour(12L * 3600_000L, utc)
        )
        assertEquals(
            "05:16:05 PM",
            DiagnosticsLogger.formatWallClock12Hour((17L * 3600L + 16L * 60L + 5L) * 1000L, utc)
        )
    }

    @Test
    fun initializingDimensionsFormatter_matchesPortraitAndLandscapeTargets() {
        assertEquals("1080x1920", SolStreamService.formatInitializingDimensions(1920, 1080, isVertical = true))
        assertEquals("1080x1920", SolStreamService.formatInitializingDimensions(1080, 1920, isVertical = true))
        assertEquals("1920x1080", SolStreamService.formatInitializingDimensions(1920, 1080, isVertical = false))
        assertEquals("2560x1440", SolStreamService.formatInitializingDimensions(1440, 2560, isVertical = false))
    }

    // === v1.6.3 – v1.6.6 KILL DIAGNOSTICS, SOLCLARITY™ ULTRA 2.1, CFR COOLING & ANTI-FLAP TESTS ===

    @Test
    fun applicationExitInfoFormatter_mapsKernelReasonsMemoryAndShortBannerHints() {
        val utc = TimeZone.getTimeZone("UTC")
        val lmkSummary = DiagnosticsLogger.formatApplicationExitSummary(
            reason = DiagnosticsLogger.EXIT_REASON_LOW_MEMORY,
            status = 0,
            pssKb = 174_080L,
            rssKb = 256_000L,
            description = "lmkd kill due to memory pressure",
            timestampMs = (14L * 3600L) * 1000L,
            timeZone = utc
        )
        assertTrue(lmkSummary.contains("LMKD"))
        assertTrue(lmkSummary.contains("02:00:00 PM"))
        assertTrue(lmkSummary.contains("PSS 170 MB"))
        assertTrue(lmkSummary.contains("RSS 250 MB"))

        val sigkillSummary = DiagnosticsLogger.formatApplicationExitSummary(
            reason = DiagnosticsLogger.EXIT_REASON_SIGNALED,
            status = 9,
            pssKb = 0L,
            rssKb = 0L,
            description = null,
            timestampMs = 0L
        )
        assertTrue(sigkillSummary.contains("SIGKILL (9)"))

        assertEquals(
            "Low RAM (LMKD)",
            DiagnosticsLogger.formatShortKillReasonBannerHint(DiagnosticsLogger.EXIT_REASON_LOW_MEMORY, 0, null)
        )
        assertEquals(
            "OS SIGKILL / RAM",
            DiagnosticsLogger.formatShortKillReasonBannerHint(DiagnosticsLogger.EXIT_REASON_SIGNALED, 9, null)
        )
        assertEquals(
            "GPU / Native Crash",
            DiagnosticsLogger.formatShortKillReasonBannerHint(DiagnosticsLogger.EXIT_REASON_CRASH_NATIVE, 11, null)
        )
        assertEquals(
            "Thermal / CPU Limit",
            DiagnosticsLogger.formatShortKillReasonBannerHint(DiagnosticsLogger.EXIT_REASON_EXCESSIVE_RESOURCE_USAGE, 0, null)
        )
    }

    @Test
    fun reconnectFreshCheckpointGuard_acceptsWithin3MinAndRejectsStale() {
        val now = 1_750_000_000_000L
        assertTrue(DiagnosticsLogger.isCheckpointFreshForReconnect(now - 65_000L, now))
        assertTrue(DiagnosticsLogger.isCheckpointFreshForReconnect(now - DiagnosticsLogger.RECONNECT_FRESH_WINDOW_MS, now))
        assertTrue(DiagnosticsLogger.isCheckpointFreshForReconnect(now + 10_000L, now))
        assertFalse(DiagnosticsLogger.isCheckpointFreshForReconnect(now - DiagnosticsLogger.RECONNECT_FRESH_WINDOW_MS - 1L, now))
        assertFalse(DiagnosticsLogger.isCheckpointFreshForReconnect(0L, now))
        assertFalse(DiagnosticsLogger.isCheckpointFreshForReconnect(now + 25_000L, now))
    }

    @Test
    fun cinemaGradeAndKelvinSanitizers_andBlockbusterClashTip_behaveAccurately() {
        assertEquals("SOL_CINEMA", KeystoreVault.sanitizeCinemaGradeMode("sol_cinema"))
        assertEquals("SOL_CINEMA", KeystoreVault.sanitizeCinemaGradeMode("agx"))
        assertEquals("SOL_CINEMA", KeystoreVault.sanitizeCinemaGradeMode("filmic"))
        assertEquals("BLOCKBUSTER", KeystoreVault.sanitizeCinemaGradeMode(" blockbuster "))
        assertEquals("ESPORTS", KeystoreVault.sanitizeCinemaGradeMode("ESPORTS"))
        assertEquals("OFF", KeystoreVault.sanitizeCinemaGradeMode("unknown"))

        assertEquals("ICY", KeystoreVault.sanitizeColorTempFilter("icy"))
        assertEquals("COOL", KeystoreVault.sanitizeColorTempFilter("COOL"))
        assertEquals("NEUTRAL", KeystoreVault.sanitizeColorTempFilter("invalid"))
        assertEquals("GOLDEN", KeystoreVault.sanitizeColorTempFilter("golden"))
        assertEquals("WARM", KeystoreVault.sanitizeColorTempFilter("warm"))

        // Legacy cinematicFilmic=true with default cinemaGradeMode="OFF" migrates cleanly to SOL_CINEMA
        val (migrated, _) = KeystoreVault.enforcePlatformLimits(
            StreamSettings(cinematicFilmic = true, cinemaGradeMode = "OFF")
        )
        assertEquals("SOL_CINEMA", migrated.cinemaGradeMode)
        assertTrue(migrated.cinematicFilmic)

        // Blockbuster clash tips warn gently on COOL/ICY or Vivid ON, stay null on NEUTRAL/GOLDEN + Vivid OFF
        assertNotNull(KeystoreVault.resolveFilterClashTip("BLOCKBUSTER", "COOL", false))
        assertNotNull(KeystoreVault.resolveFilterClashTip("BLOCKBUSTER", "ICY", false))
        assertNotNull(KeystoreVault.resolveFilterClashTip("BLOCKBUSTER", "NEUTRAL", true))
        assertNull(KeystoreVault.resolveFilterClashTip("BLOCKBUSTER", "NEUTRAL", false))
        assertNull(KeystoreVault.resolveFilterClashTip("BLOCKBUSTER", "GOLDEN", false))
        assertNull(KeystoreVault.resolveFilterClashTip("SOL_CINEMA", "COOL", true))
    }

    @Test
    fun tierDefaultsV165_assignSmartUpscalerCinemaGradeAndAmoledVividPerTier() {
        val base = StreamSettings(platformPreset = "YOUTUBE")
        val lite = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(base, DeviceTier.LITE, null)
        val balanced = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(base, DeviceTier.BALANCED, null)
        val high = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(base, DeviceTier.HIGH, null)
        val flagship = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(base, DeviceTier.FLAGSHIP, null)
        val ultra = KeystoreVault.applyPlatformAndVoiceAwareTierPreset(base, DeviceTier.ULTRA, null)

        assertEquals("BILINEAR", lite.upscalerMode)
        assertEquals("OFF", lite.cinemaGradeMode)
        assertFalse(lite.amoledVivid)

        assertEquals("BICUBIC", balanced.upscalerMode)
        assertEquals("ESPORTS", balanced.cinemaGradeMode)
        assertFalse(balanced.amoledVivid)

        assertEquals("BICUBIC", high.upscalerMode)
        assertEquals("ESPORTS", high.cinemaGradeMode)
        assertTrue(high.amoledVivid)

        assertEquals("BICUBIC", flagship.upscalerMode)
        assertEquals("SOL_CINEMA", flagship.cinemaGradeMode)
        assertTrue(flagship.amoledVivid)

        assertEquals("LANCZOS", ultra.upscalerMode)
        assertEquals("SOL_CINEMA", ultra.cinemaGradeMode)
        assertTrue(ultra.amoledVivid)
    }

    @Test
    fun solClaritySpatialModeAndScaleRatio_selectsDistinctCrispRgssAndUpscalers() {
        // 2340x1080 -> 1920x1080 FIT is downscaling (<0.95) -> distinct Crisp-RGSS Bicubic vs Lanczos
        val downRatio = SolVideoPipeline.computeFramingPixelScaleRatio(2340, 1080, 1920, 1080, "FIT", 100)
        assertTrue("2340x1080 -> 1920x1080 ratio ($downRatio) must be < 0.95", downRatio < 0.95f)
        assertEquals(
            GlShaderBank.SPATIAL_CRISP_RGSS_BICUBIC,
            GlShaderBank.resolveSpatialMode("BICUBIC", downRatio, false, false, false),
            1e-4f
        )
        assertEquals(
            GlShaderBank.SPATIAL_CRISP_RGSS_LANCZOS,
            GlShaderBank.resolveSpatialMode("LANCZOS", downRatio, false, false, false),
            1e-4f
        )

        // 1760x812 Balanced Shorts Cooler -> 1080x1920 SMART 150% -> ~0.920 (<0.95) -> auto Crisp-RGSS
        val shortsRatio = SolVideoPipeline.computeFramingPixelScaleRatio(1760, 812, 1080, 1920, "SMART", 150)
        assertTrue("1760x812 -> 1080x1920 SMART 150% ratio ($shortsRatio) must be < 0.95", shortsRatio < 0.95f)
        assertEquals(
            GlShaderBank.SPATIAL_CRISP_RGSS_BICUBIC,
            GlShaderBank.resolveSpatialMode("BICUBIC", shortsRatio, false, false, false),
            1e-4f
        )

        // 2340x1080 -> 2560x1440 FIT is upscaling (>=0.95) -> Bicubic or Lanczos
        val upRatio = SolVideoPipeline.computeFramingPixelScaleRatio(2340, 1080, 2560, 1440, "FIT", 100)
        assertTrue("2340x1080 -> 2560x1440 ratio ($upRatio) must be >= 0.95", upRatio >= 0.95f)
        assertEquals(
            GlShaderBank.SPATIAL_BICUBIC_UPSCALE,
            GlShaderBank.resolveSpatialMode("BICUBIC", upRatio, false, false, false),
            1e-4f
        )
        assertEquals(
            GlShaderBank.SPATIAL_LANCZOS_UPSCALE,
            GlShaderBank.resolveSpatialMode("LANCZOS", upRatio, false, false, false),
            1e-4f
        )

        // BILINEAR, blur, forceBilinear, or CFR-Safe Cool Mode consistently use 1-tap Bilinear
        assertEquals(GlShaderBank.SPATIAL_BILINEAR, GlShaderBank.resolveSpatialMode("BILINEAR", upRatio, false, false, false), 1e-4f)
        assertEquals(GlShaderBank.SPATIAL_BILINEAR, GlShaderBank.resolveSpatialMode("LANCZOS", upRatio, true, false, false), 1e-4f)
        assertEquals(GlShaderBank.SPATIAL_BILINEAR, GlShaderBank.resolveSpatialMode("LANCZOS", upRatio, false, true, false), 1e-4f)
        assertEquals(GlShaderBank.SPATIAL_BILINEAR, GlShaderBank.resolveSpatialMode("LANCZOS", upRatio, false, false, true), 1e-4f)
    }

    @Test
    fun crispRgssCpu_restoresSharpEdgesAndHudTextWhileSuppressingHeavyDownscaleShimmer() {
        // 1. Flat wall produces zero noise gain
        assertEquals(
            0.50f,
            GlShaderBank.computeCrispRgssLumaCpu(0.50f, 0.50f, 0.50f, 0.50f, 0.50f, 0.844f, isLanczos = false),
            1e-5f
        )

        // 2. Sharp building/weapon edge stays razor crisp without white halo overshoot
        val edgeOut = GlShaderBank.computeCrispRgssLumaCpu(0.65f, 0.70f, 0.70f, 0.20f, 0.20f, 0.844f, isLanczos = false)
        assertTrue("Crisp-RGSS edge ($edgeOut) must exceed 0.68 and never overshoot 0.70", edgeOut > 0.68f && edgeOut <= 0.7001f)

        // 3. Thin 1px white HUD text retains crisp readability (>0.90 vs blurry 0.488 RGSS average)
        val hudTextOut = GlShaderBank.computeCrispRgssLumaCpu(0.95f, 0.90f, 0.85f, 0.10f, 0.10f, 0.844f, isLanczos = false)
        assertTrue("Crisp-RGSS thin HUD text ($hudTextOut) must stay crisp > 0.90", hudTextOut > 0.90f)

        // 4. Isolated 1px grass shimmer spike at 720p downscale (r=0.55) is heavily suppressed
        val shimmerOut = GlShaderBank.computeCrispRgssLumaCpu(0.90f, 0.20f, 0.20f, 0.20f, 0.20f, 0.55f, isLanczos = false)
        assertTrue("Crisp-RGSS heavy downscale shimmer ($shimmerOut) must be suppressed < 0.40", shimmerOut < 0.40f)

        // 5. LANCZOS delivers crisper micro-texture than BICUBIC, and stacking Luma-CAS smoothly tempers Crisp-RGSS
        val texBicubic = GlShaderBank.computeCrispRgssLumaCpu(0.56f, 0.60f, 0.52f, 0.48f, 0.40f, 0.844f, isLanczos = false, sharpenStrength = 0f)
        val texLanczos = GlShaderBank.computeCrispRgssLumaCpu(0.56f, 0.60f, 0.52f, 0.48f, 0.40f, 0.844f, isLanczos = true, sharpenStrength = 0f)
        val texBicubicWithCas = GlShaderBank.computeCrispRgssLumaCpu(0.56f, 0.60f, 0.52f, 0.48f, 0.40f, 0.844f, isLanczos = false, sharpenStrength = 0.72f)
        assertTrue("Crisp-RGSS LANCZOS ($texLanczos) must be crisper than BICUBIC ($texBicubic)", texLanczos > texBicubic)
        assertTrue("Crisp-RGSS must back off smoothly when Luma-CAS is ON ($texBicubicWithCas < $texBicubic)", texBicubicWithCas < texBicubic)
    }

    @Test
    fun lumaCasCpu_preservesBlackWhiteBoundsAndBoostsEdgeContrast() {
        assertEquals(0.0f, GlShaderBank.computeLumaCasOutputCpu(0f, 0f, 0f, 0f, 0f, 0.72f), 1e-5f)
        assertEquals(1.0f, GlShaderBank.computeLumaCasOutputCpu(1f, 1f, 1f, 1f, 1f, 0.72f), 1e-5f)

        val brightEdge = GlShaderBank.computeLumaCasOutputCpu(0.65f, 0.35f, 0.35f, 0.35f, 0.35f, 0.72f)
        assertTrue("Luma-CAS must sharpen bright edge above center (was $brightEdge)", brightEdge > 0.65f && brightEdge <= 1.0f)

        val darkEdge = GlShaderBank.computeLumaCasOutputCpu(0.30f, 0.65f, 0.65f, 0.65f, 0.65f, 0.72f)
        assertTrue("Luma-CAS must deepen dark edge cleanly (was $darkEdge)", darkEdge < 0.30f && darkEdge >= 0.0f)
    }

    @Test
    fun solClarityCinemaGrades_neverDarkenPlayableShadowsAndKeepEndpointsExact() {
        val grades = listOf("SOL_CINEMA", "BLOCKBUSTER", "ESPORTS")
        for (grade in grades) {
            val black = GlShaderBank.applyCinemaGradeCpu(grade, 0f, 0f, 0f)
            assertEquals("$grade black R", 0f, black[0], 1e-5f)
            assertEquals("$grade black G", 0f, black[1], 1e-5f)
            assertEquals("$grade black B", 0f, black[2], 1e-5f)

            val white = GlShaderBank.applyCinemaGradeCpu(grade, 1f, 1f, 1f)
            assertEquals("$grade white R", 1f, white[0], 1e-4f)
            assertEquals("$grade white G", 1f, white[1], 1e-4f)
            assertEquals("$grade white B", 1f, white[2], 1e-4f)

            // Playable indoor shadow & midtone protection (0.10..0.70 never darker than native)
            for (v in listOf(0.10f, 0.20f, 0.35f, 0.50f, 0.70f)) {
                val out = GlShaderBank.applyCinemaGradeCpu(grade, v, v, v)
                val outLuma = 0.2126f * out[0] + 0.7152f * out[1] + 0.0722f * out[2]
                assertTrue(
                    "$grade must never darken playable grey $v (outLuma=$outLuma)",
                    outLuma >= v - 0.001f
                )
            }
        }

        // Deep OLED black toe anchor (0.05) stays glossy deep
        assertTrue(GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", 0.05f, 0.05f, 0.05f)[0] < 0.042f)
        assertTrue(GlShaderBank.applyCinemaGradeCpu("BLOCKBUSTER", 0.05f, 0.05f, 0.05f)[0] < 0.042f)

        // RRR Blockbuster: cool sapphire-teal shadows (B > R) + warm golden highlights (R > B)
        val rrrShadow = GlShaderBank.applyCinemaGradeCpu("BLOCKBUSTER", 0.20f, 0.20f, 0.20f)
        assertTrue("RRR Blockbuster shadows must lean sapphire-teal (B=${rrrShadow[2]} > R=${rrrShadow[0]})", rrrShadow[2] > rrrShadow[0])

        val rrrHighlight = GlShaderBank.applyCinemaGradeCpu("BLOCKBUSTER", 0.70f, 0.70f, 0.70f)
        assertTrue("RRR Blockbuster highlights must lean warm gold (R=${rrrHighlight[0]} > B=${rrrHighlight[2]})", rrrHighlight[0] > rrrHighlight[2])

        // Esports Clarity: zero hue tint on neutral grey + strong dark-corner readability lift (CODM / Granny)
        val espMid = GlShaderBank.applyCinemaGradeCpu("ESPORTS", 0.50f, 0.50f, 0.50f)
        assertEquals(espMid[0], espMid[1], 1e-4f)
        assertEquals(espMid[1], espMid[2], 1e-4f)
        val espDark = GlShaderBank.applyCinemaGradeCpu("ESPORTS", 0.20f, 0.20f, 0.20f)
        val espDarkL = 0.2126f * espDark[0] + 0.7152f * espDark[1] + 0.0722f * espDark[2]
        assertTrue("Esports Clarity must lift dark corners above 0.22 (was $espDarkL)", espDarkL > 0.22f)
    }

    @Test
    fun amoledVivid2Cpu_preservesBlackWhiteAndBoostsColorVolumeAndClarity() {
        val black = GlShaderBank.applyAmoledVivid2Cpu(0f, 0f, 0f, hasCinemaGrade = false)
        assertEquals(0f, black[0], 1e-5f)
        assertEquals(0f, black[1], 1e-5f)
        assertEquals(0f, black[2], 1e-5f)

        val white = GlShaderBank.applyAmoledVivid2Cpu(1f, 1f, 1f, hasCinemaGrade = false)
        assertEquals(1f, white[0], 1e-4f)
        assertEquals(1f, white[1], 1e-4f)
        assertEquals(1f, white[2], 1e-4f)

        // Standalone OLED black toe anchor + crisp midtone pop with zero color cast
        val deepToe = GlShaderBank.applyAmoledVivid2Cpu(0.05f, 0.05f, 0.05f, hasCinemaGrade = false)
        assertTrue("Standalone AMOLED Vivid must anchor deep OLED black < 0.042 (was ${deepToe[0]})", deepToe[0] < 0.042f)

        val mid = GlShaderBank.applyAmoledVivid2Cpu(0.5f, 0.5f, 0.5f, hasCinemaGrade = false)
        assertTrue("AMOLED Vivid 2.0 midtone must be brighter than 0.51 (was ${mid[0]})", mid[0] > 0.51f)
        assertEquals(mid[0], mid[1], 1e-5f)
        assertEquals(mid[1], mid[2], 1e-5f)

        // Colored sample expands chroma volume cleanly inside [0, 1]
        val colIn = floatArrayOf(0.25f, 0.55f, 0.85f)
        val colOut = GlShaderBank.applyAmoledVivid2Cpu(colIn[0], colIn[1], colIn[2], hasCinemaGrade = false)
        val inChroma = max(colIn[0], max(colIn[1], colIn[2])) - min(colIn[0], min(colIn[1], colIn[2]))
        val outChroma = max(colOut[0], max(colOut[1], colOut[2])) - min(colOut[0], min(colOut[1], colOut[2]))
        assertTrue("AMOLED Vivid 2.0 must expand chroma ($outChroma > $inChroma)", outChroma > inChroma)
        for (c in colOut) assertTrue(c.isFinite() && c in 0f..1f)
    }

    @Test
    fun gradeAwareAmoledAndSkinOnlyGuard_preventsStackedBlowoutAndProtectsRedAndGold() {
        // 1. Stacked Sol Cinema + Grade-Aware AMOLED skips duplicate tone S-curve (zero bright-map blowout)
        for (v in listOf(0.05f, 0.20f, 0.50f, 0.70f, 0.85f)) {
            val cine = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", v, v, v)
            val stacked = GlShaderBank.applyAmoledVivid2Cpu(cine[0], cine[1], cine[2], hasCinemaGrade = true)
            assertEquals("Stacked neutral $v must not double-apply tone S-curve", cine[0], stacked[0], 1e-4f)
        }

        // 2. True Warm Skin-Only Guard detects human skin while leaving pure Red & bright Gold/Yellow unprotected
        assertTrue("Human skin must trigger skinGuard > 0.85", GlShaderBank.computeSkinMaskCpu(0.76f, 0.56f, 0.44f) > 0.85f)
        assertTrue("CODM red enemy light must NOT trigger skinGuard", GlShaderBank.computeSkinMaskCpu(0.85f, 0.18f, 0.15f) < 0.05f)
        assertTrue("Bright gold/yellow loot must NOT trigger skinGuard", GlShaderBank.computeSkinMaskCpu(0.90f, 0.82f, 0.15f) < 0.05f)

        // 3. Stacked Flagship Default preserves non-clipping Gold, vivid Sky, natural Skin & bright dark-corner enemy
        fun runStacked(r: Float, g: Float, b: Float): FloatArray {
            val c = GlShaderBank.applyCinemaGradeCpu("SOL_CINEMA", r, g, b)
            return GlShaderBank.applyAmoledVivid2Cpu(c[0], c[1], c[2], hasCinemaGrade = true)
        }
        val goldOut = runStacked(0.90f, 0.82f, 0.15f)
        assertTrue("Stacked gold must not blow out R (${goldOut[0]})", goldOut[0] < 0.98f)
        assertTrue("Stacked gold must stay rich golden without highlight washout (R=${goldOut[0]} > G=${goldOut[1]} > 0.74)", goldOut[0] > goldOut[1] && goldOut[1] > 0.74f)
        assertTrue("Stacked gold must stay saturated pure gold without grey washout (B=${goldOut[2]})", goldOut[2] in 0.0f..0.15f)

        val skyOut = runStacked(0.20f, 0.55f, 0.85f)
        assertTrue("Stacked electric sky must pop vividly without crushing R/G (R=${skyOut[0]}, G=${skyOut[1]}, B=${skyOut[2]})", skyOut[2] > 0.95f && skyOut[1] > 0.55f && skyOut[0] > 0.05f)

        val skinOut = runStacked(0.76f, 0.56f, 0.44f)
        assertTrue("Stacked human skin must avoid sunburn clipping (R=${skinOut[0]})", skinOut[0] < 0.90f)

        val enemyOut = runStacked(0.14f, 0.16f, 0.15f)
        val enemyOutL = 0.2126f * enemyOut[0] + 0.7152f * enemyOut[1] + 0.0722f * enemyOut[2]
        assertTrue("Dark indoor enemy must get strong v1.6.2-DNA lift above 0.180 (was $enemyOutL)", enemyOutL > 0.180f)
    }

    @Test
    fun solClarityV166_hdrAcesCurveLocal3dClarityAndUnchokedAmoled_verifyExactTargets() {
        // 1. HDR-ACES tone curve: strictly monotonic [0..1], exact 0.000/1.000 endpoints, v1.6.2-DNA lift + headroom
        assertEquals(0.000f, GlShaderBank.applyHdrAcesCurveCpu(0.00f), 1e-5f)
        assertEquals(1.000f, GlShaderBank.applyHdrAcesCurveCpu(1.00f), 1e-4f)
        assertEquals(0.039f, GlShaderBank.applyHdrAcesCurveCpu(0.05f), 0.003f)
        assertEquals(0.185f, GlShaderBank.applyHdrAcesCurveCpu(0.15f), 0.003f)
        assertEquals(0.254f, GlShaderBank.applyHdrAcesCurveCpu(0.20f), 0.003f)
        assertEquals(0.375f, GlShaderBank.applyHdrAcesCurveCpu(0.30f), 0.003f)
        assertEquals(0.563f, GlShaderBank.applyHdrAcesCurveCpu(0.50f), 0.003f)
        assertEquals(0.709f, GlShaderBank.applyHdrAcesCurveCpu(0.70f), 0.003f)
        assertEquals(0.811f, GlShaderBank.applyHdrAcesCurveCpu(0.85f), 0.003f)

        var prev = -1.0f
        for (i in 0..100) {
            val y = GlShaderBank.applyHdrAcesCurveCpu(i / 100.0f)
            assertTrue("HDR-ACES curve must stay monotonic at step $i ($y >= $prev)", y >= prev - 1e-6f)
            prev = y
        }

        // 2. 2.2px Local 3D Clarity: 0.000 on flat walls, dark shadows & 1px white HUD; gentle ±0.045 pop on 3D edges
        assertEquals(0.0f, GlShaderBank.computeLocalClarityDeltaCpu(centerL = 0.50f, avgL = 0.495f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarityDeltaCpu(centerL = 0.04f, avgL = 0.14f), 1e-6f)
        assertEquals(0.0f, GlShaderBank.computeLocalClarityDeltaCpu(centerL = 0.95f, avgL = 0.25f), 1e-6f)

        val bright3dEdge = GlShaderBank.computeLocalClarityDeltaCpu(centerL = 0.40f, avgL = 0.26f)
        assertTrue("2.2px Clarity bright 3D edge ($bright3dEdge) must lift gently in [0.025..0.035]", bright3dEdge in 0.025f..0.035f)

        val dark3dEdge = GlShaderBank.computeLocalClarityDeltaCpu(centerL = 0.30f, avgL = 0.44f)
        assertTrue("2.2px Clarity dark 3D edge ($dark3dEdge) must deepen gently in [-0.035..-0.025]", dark3dEdge in -0.035f..-0.025f)

        // 3. RRR Blockbuster stacked AMOLED scales gently below Sol Cinema stacked AMOLED to prevent neon clipping
        val cineStacked = GlShaderBank.applyAmoledVivid2Cpu(0.70f, 0.40f, 0.25f, hasCinemaGrade = true, isBlockbuster = false)
        val rrrStacked = GlShaderBank.applyAmoledVivid2Cpu(0.70f, 0.40f, 0.25f, hasCinemaGrade = true, isBlockbuster = true)
        val cineChroma = max(cineStacked[0], max(cineStacked[1], cineStacked[2])) - min(cineStacked[0], min(cineStacked[1], cineStacked[2]))
        val rrrChroma = max(rrrStacked[0], max(rrrStacked[1], rrrStacked[2])) - min(rrrStacked[0], min(rrrStacked[1], rrrStacked[2]))
        assertTrue("RRR stacked AMOLED chroma ($rrrChroma) must stay gentler than Sol Cinema stacked ($cineChroma)", rrrChroma < cineChroma && rrrChroma > 0.45f)
    }

    @Test
    fun hdr10Bt2020HlgTransform_andPremultipliedRgbaOverlay_matchItuStandards() {
        val black = GlShaderBank.applySdrToHdr10HlgCpu(0f, 0f, 0f)
        assertEquals(0f, black[0], 1e-5f)
        assertEquals(0f, black[1], 1e-5f)
        assertEquals(0f, black[2], 1e-5f)

        val white = GlShaderBank.applySdrToHdr10HlgCpu(1f, 1f, 1f)
        assertEquals(1.0f, white[0], 1e-4f)
        assertEquals(1.0f, white[1], 1e-4f)
        assertEquals(1.0f, white[2], 1e-4f)

        // Exact ARIB STD-B67 / BT.2100 HLG OETF continuity at E = 1/12 -> 0.500000 and E = 1.0 -> 1.000000
        assertEquals(0.5000f, GlShaderBank.hlgOetfChannelCpu(1.0 / 12.0), 1e-4f)
        assertEquals(0.5000f, GlShaderBank.hlgOetfChannelCpu((1.0 / 12.0) + 1e-6), 1e-3f)
        assertEquals(1.0000f, GlShaderBank.hlgOetfChannelCpu(1.0), 1e-4f)

        // D65 neutral grey stays neutral across BT.709 -> BT.2020 matrix (every row sums to exact 1.0000)
        val greyHlg = GlShaderBank.applySdrToHdr10HlgCpu(0.5f, 0.5f, 0.5f)
        assertEquals(greyHlg[0], greyHlg[1], 1e-4f)
        assertEquals(greyHlg[1], greyHlg[2], 1e-4f)
        assertTrue(greyHlg[0] in 0.50f..0.75f)

        // ITU-R BT.2408 203-nit (75% HLG) premultiplied-alpha RGBA overlay conversion (zero dark text fringes!)
        val gfxWhite = GlShaderBank.applyPremulRgbaToHdr10HlgCpu(1f, 1f, 1f, 1f)
        assertEquals(0.7500f, gfxWhite[0], 1e-3f)
        assertEquals(0.7500f, gfxWhite[1], 1e-3f)
        assertEquals(0.7500f, gfxWhite[2], 1e-3f)
        assertEquals(1.0f, gfxWhite[3], 1e-5f)

        val halfAlphaWhite = GlShaderBank.applyPremulRgbaToHdr10HlgCpu(0.5f, 0.5f, 0.5f, 0.5f)
        assertEquals(0.3750f, halfAlphaWhite[0], 1e-3f)
        assertEquals(0.3750f, halfAlphaWhite[1], 1e-3f)
        assertEquals(0.3750f, halfAlphaWhite[2], 1e-3f)
        assertEquals(0.5f, halfAlphaWhite[3], 1e-5f)

        val transparent = GlShaderBank.applyPremulRgbaToHdr10HlgCpu(0f, 0f, 0f, 0f)
        assertEquals(0f, transparent[0], 1e-5f)
        assertEquals(0f, transparent[3], 1e-5f)

        val loupeCyanHlg = GlShaderBank.applySdrGraphicsToHdr10HlgCpu(0.0f, 0.72f, 0.90f)
        for (c in loupeCyanHlg) {
            assertTrue("HDR10 cyan Loupe border channel ($c) must be capped <= 0.75 HLG", c in 0.20f..0.75f)
        }
    }

    @Test
    fun cfrSafeThermalCooling_locksOutputFpsAcrossLiveCoolModeAndBrbScenes() {
        assertEquals(60, SolVideoPipeline.resolveCfrOutputFps(60))
        assertEquals(30, SolVideoPipeline.resolveCfrOutputFps(30))

        assertEquals(60, SolVideoPipeline.resolveCfrCaptureFps(60, "LIVE", coolModeActive = false))
        assertEquals(30, SolVideoPipeline.resolveCfrCaptureFps(60, "LIVE", coolModeActive = true))
        assertEquals(30, SolVideoPipeline.resolveCfrCaptureFps(60, "BRB", coolModeActive = false))
        assertEquals(30, SolVideoPipeline.resolveCfrCaptureFps(60, "STARTING_SOON", coolModeActive = false))
        assertEquals(30, SolVideoPipeline.resolveCfrCaptureFps(30, "LIVE", coolModeActive = true))
    }

    @Test
    fun solTempGuardAndThermalCeiling_enforce6sDwell45sHoldSustainedQp22AndAbrGuard() {
        val idle = SolStreamService.Companion.SolTempGuardState()
        val cushionBps = 13_600_000

        // 1. Android 10-12 (avgQp == -1) safely no-ops
        val noQp = SolStreamService.evaluateSolTempGuardTransition(
            state = idle,
            nowElapsedMs = 10_000L,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            headroomRatio = 0.92f,
            avgQp = -1,
            severeCoolModeActive = false,
            isLiveScene = true,
            activeBitrateBps = 16_000_000,
            cushionedCeilingBps = cushionBps,
            sendQueueFrames = 0
        )
        assertFalse(noQp.active)

        // 2. Entry blocked when ABR already lowered bitrate, send queue is backed up, or scene is BRB
        assertFalse(
            SolStreamService.evaluateSolTempGuardTransition(
                state = idle.copy(entryStreak = 2),
                nowElapsedMs = 10_000L,
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                headroomRatio = 0.92f,
                avgQp = 14,
                severeCoolModeActive = false,
                isLiveScene = true,
                activeBitrateBps = 10_800_000,
                cushionedCeilingBps = cushionBps,
                sendQueueFrames = 0
            ).active
        )
        assertFalse(
            SolStreamService.evaluateSolTempGuardTransition(
                state = idle.copy(entryStreak = 2),
                nowElapsedMs = 10_000L,
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                headroomRatio = 0.92f,
                avgQp = 14,
                severeCoolModeActive = false,
                isLiveScene = true,
                activeBitrateBps = 16_000_000,
                cushionedCeilingBps = cushionBps,
                sendQueueFrames = 25
            ).active
        )
        assertFalse(
            SolStreamService.evaluateSolTempGuardTransition(
                state = idle.copy(entryStreak = 2),
                nowElapsedMs = 10_000L,
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                headroomRatio = 0.92f,
                avgQp = 14,
                severeCoolModeActive = false,
                isLiveScene = false,
                activeBitrateBps = 16_000_000,
                cushionedCeilingBps = cushionBps,
                sendQueueFrames = 0
            ).active
        )

        // 3. Entry dwell: requires 3 consecutive 2s ticks (6s) at MODERATE + headroom >= 0.88 + QP <= 15
        val t1 = SolStreamService.evaluateSolTempGuardTransition(
            idle, 10_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.88f, 14, false, true, 16_000_000, cushionBps, 0
        )
        assertFalse(t1.active)
        assertEquals(1, t1.entryStreak)

        val t2 = SolStreamService.evaluateSolTempGuardTransition(
            t1, 12_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.89f, 15, false, true, 16_000_000, cushionBps, 0
        )
        assertFalse(t2.active)
        assertEquals(2, t2.entryStreak)

        val engaged = SolStreamService.evaluateSolTempGuardTransition(
            t2, 14_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.90f, 14, false, true, 16_000_000, cushionBps, 0
        )
        assertTrue(engaged.active)
        assertEquals(14_000L, engaged.enteredElapsedMs)

        // 4. 45s minimum hold blocks flapping on brief QP 18-24 spikes or headroom dip while still MODERATE
        val holdTick1 = SolStreamService.evaluateSolTempGuardTransition(
            engaged, 30_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.80f, 24, false, true, cushionBps, cushionBps, 0
        )
        val holdTick2 = SolStreamService.evaluateSolTempGuardTransition(
            holdTick1, 32_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.80f, 24, false, true, cushionBps, cushionBps, 0
        )
        val holdTick3 = SolStreamService.evaluateSolTempGuardTransition(
            holdTick2, 34_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.80f, 24, false, true, cushionBps, cushionBps, 0
        )
        assertTrue("45s hold must prevent premature flapping while thermal is still MODERATE", holdTick3.active)

        // 5. Immediate cool exit bypasses 45s hold when Android drops below MODERATE or Stage 2 Cool Mode engages
        assertFalse(
            SolStreamService.evaluateSolTempGuardTransition(
                engaged, 20_000L, PowerManager.THERMAL_STATUS_LIGHT, 0.80f, 14, false, true, cushionBps, cushionBps, 0
            ).active
        )
        assertFalse(
            SolStreamService.evaluateSolTempGuardTransition(
                engaged, 20_000L, PowerManager.THERMAL_STATUS_SEVERE, 0.96f, 14, true, true, cushionBps, cushionBps, 0
            ).active
        )

        // 6. After 45s hold: brief 1s IDR keyframe spike (QP 22 then QP 16) stays engaged; 3x sustained QP >= 22 exits
        val afterHold = 14_000L + SolStreamService.SOL_TEMP_GUARD_MIN_HOLD_MS
        val idrSpike1 = SolStreamService.evaluateSolTempGuardTransition(
            engaged, afterHold, PowerManager.THERMAL_STATUS_MODERATE, 0.88f, 22, false, true, cushionBps, cushionBps, 0
        )
        assertTrue(idrSpike1.active)
        assertEquals(1, idrSpike1.highQpStreak)

        val idrRecovered = SolStreamService.evaluateSolTempGuardTransition(
            idrSpike1, afterHold + 2_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.88f, 16, false, true, cushionBps, cushionBps, 0
        )
        assertTrue(idrRecovered.active)
        assertEquals(0, idrRecovered.highQpStreak)

        val q1 = SolStreamService.evaluateSolTempGuardTransition(
            idrRecovered, afterHold + 4_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.88f, 22, false, true, cushionBps, cushionBps, 0
        )
        val q2 = SolStreamService.evaluateSolTempGuardTransition(
            q1, afterHold + 6_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.88f, 23, false, true, cushionBps, cushionBps, 0
        )
        assertTrue(q2.active)
        val q3 = SolStreamService.evaluateSolTempGuardTransition(
            q2, afterHold + 8_000L, PowerManager.THERMAL_STATUS_MODERATE, 0.88f, 22, false, true, cushionBps, cushionBps, 0
        )
        assertFalse("3 consecutive QP >= 22 ticks after 45s must release cushion", q3.active)

        // Headroom cooling < 0.82 after 45s also releases cleanly
        assertFalse(
            SolStreamService.evaluateSolTempGuardTransition(
                engaged, afterHold, PowerManager.THERMAL_STATUS_MODERATE, 0.81f, 14, false, true, cushionBps, cushionBps, 0
            ).active
        )

        // 7. Thermal ceiling release must NOT spike over an active ABR throttle (fixes Session #4 09:25:17 spike)
        assertFalse(
            SolStreamService.shouldRestoreBitrateOnThermalCeilingRelease(
                adaptiveBitrateEnabled = true,
                activeBitrateBps = 4_900_000,
                prevCeilingBps = 11_900_000,
                droppedDelta = 0L,
                qFrames = 0
            )
        )
        assertTrue(
            SolStreamService.shouldRestoreBitrateOnThermalCeilingRelease(
                adaptiveBitrateEnabled = true,
                activeBitrateBps = 11_900_000,
                prevCeilingBps = 11_900_000,
                droppedDelta = 0L,
                qFrames = 0
            )
        )
        assertTrue(
            SolStreamService.shouldRestoreBitrateOnThermalCeilingRelease(
                adaptiveBitrateEnabled = false,
                activeBitrateBps = 4_900_000,
                prevCeilingBps = 11_900_000,
                droppedDelta = 5L,
                qFrames = 20
            )
        )

        // 8. Unified thermal ceiling scales cleanly without ABR fight
        assertEquals(
            20_000_000,
            SolStreamService.computeThermalBitrateCeilingBps(20_000_000, 6_000_000, 12_000_000, 60, coolModeActive = false, tempGuardActive = false)
        )
        assertEquals(
            17_000_000,
            SolStreamService.computeThermalBitrateCeilingBps(20_000_000, 6_000_000, 12_000_000, 60, coolModeActive = false, tempGuardActive = true)
        )
        assertEquals(
            13_000_000,
            SolStreamService.computeThermalBitrateCeilingBps(20_000_000, 6_000_000, 12_000_000, 60, coolModeActive = true, tempGuardActive = false)
        )
        assertEquals(
            15_000_000,
            SolStreamService.computeThermalBitrateCeilingBps(20_000_000, 6_000_000, 12_000_000, 30, coolModeActive = true, tempGuardActive = false)
        )
    }

    @Test
    fun netHandoffDnsGuard_preventsOfflineDnsFromTriggeringYoutubeBackup() {
        assertTrue(
            SolStreamService.isOfflineDnsResolveFailure(
                "Error configure stream, Unable to resolve host \"a.rtmps.youtube.com\": No address associated with hostname"
            )
        )
        assertFalse(SolStreamService.isOfflineDnsResolveFailure("Error send packet, Broken pipe"))

        // Immediate Wi-Fi <-> 5G handover never flips to Backup
        assertFalse(
            SolStreamService.shouldSwitchToYoutubeBackup(
                immediateHandover = true,
                reason = "Route handoff to 5G",
                nonDnsReconnectCount = 4,
                hasBackupUrl = true,
                alreadyUsingBackup = false
            )
        )
        // Offline DNS failures never trigger Backup failover
        assertFalse(
            SolStreamService.shouldSwitchToYoutubeBackup(
                immediateHandover = false,
                reason = "Unable to resolve host \"a.rtmps.youtube.com\"",
                nonDnsReconnectCount = 3,
                hasBackupUrl = true,
                alreadyUsingBackup = false
            )
        )
        // Real server failures (>= 2) do failover to YouTube Backup Server
        assertTrue(
            SolStreamService.shouldSwitchToYoutubeBackup(
                immediateHandover = false,
                reason = "Connection reset by peer",
                nonDnsReconnectCount = 2,
                hasBackupUrl = true,
                alreadyUsingBackup = false
            )
        )
    }

    @Test
    fun firstKeyframeConnectGate_detectsFlagAndAnnexBNalsAndFailsOpenAt2500Ms() {
        assertTrue(SolStreamService.shouldReleaseFirstKeyframeGate(isKeyFrame = true, elapsedWaitingMs = 0L))
        assertFalse(SolStreamService.shouldReleaseFirstKeyframeGate(isKeyFrame = false, elapsedWaitingMs = 1_000L))
        assertFalse(
            SolStreamService.shouldReleaseFirstKeyframeGate(
                isKeyFrame = false,
                elapsedWaitingMs = SolStreamService.FIRST_KEYFRAME_GATE_TIMEOUT_MS - 1L
            )
        )
        assertTrue(
            SolStreamService.shouldReleaseFirstKeyframeGate(
                isKeyFrame = false,
                elapsedWaitingMs = SolStreamService.FIRST_KEYFRAME_GATE_TIMEOUT_MS
            )
        )

        // Direct MediaCodec.BufferInfo field assignment (Android local JVM stub treats info.set() as a no-op)
        fun makeInfo(size: Int, flags: Int): MediaCodec.BufferInfo = MediaCodec.BufferInfo().apply {
            this.offset = 0
            this.size = size
            this.flags = flags
        }

        // Fast path: BUFFER_FLAG_KEY_FRAME set
        val dummyBytes = byteArrayOf(0, 0, 0, 1, 0x41, 0x00)
        assertTrue(
            SolStreamService.isKeyFrameByFlagOrNal(
                ByteBuffer.wrap(dummyBytes),
                makeInfo(dummyBytes.size, MediaCodec.BUFFER_FLAG_KEY_FRAME),
                VideoCodec.H264
            )
        )

        // Buggy OEM fallback (flags == 0): detects H.264 IDR (NAL type 5) without mutating buffer position
        val h264Idr = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0, 0, 0, 1, 0x65, 0x88.toByte())
        val h264Buf = ByteBuffer.wrap(h264Idr)
        assertTrue(SolStreamService.isKeyFrameByFlagOrNal(h264Buf, makeInfo(h264Idr.size, 0), VideoCodec.H264))
        assertEquals(0, h264Buf.position())

        val h264PFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte())
        assertFalse(SolStreamService.isKeyFrameByFlagOrNal(ByteBuffer.wrap(h264PFrame), makeInfo(h264PFrame.size, 0), VideoCodec.H264))

        // Buggy OEM fallback (flags == 0): detects HEVC IDR_W_RADL (NAL type 19 -> 0x26) and rejects TRAIL_R (type 1 -> 0x02)
        val hevcIdr = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte())
        assertTrue(SolStreamService.isKeyFrameByFlagOrNal(ByteBuffer.wrap(hevcIdr), makeInfo(hevcIdr.size, 0), VideoCodec.H265))

        val hevcPFrame = byteArrayOf(0, 0, 0, 1, 0x02, 0x01, 0x55)
        assertFalse(SolStreamService.isKeyFrameByFlagOrNal(ByteBuffer.wrap(hevcPFrame), makeInfo(hevcPFrame.size, 0), VideoCodec.H265))
    }

    @Test
    fun kelvin5StepWeights_preserveExactBt709LuminanceBalance() {
        for (step in KeystoreVault.COLOR_TEMP_ORDER) {
            val rgb = GlShaderBank.resolveKelvinTintRgb(step)
            val luma = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
            assertEquals("Kelvin $step must maintain 1.000 BT.709 luma", 1.0f, luma, 0.002f)
        }
        val icy = GlShaderBank.resolveKelvinTintRgb("ICY")
        val warm = GlShaderBank.resolveKelvinTintRgb("WARM")
        assertTrue("ICY must lift blue over red", icy[2] > icy[0])
        assertTrue("WARM must lift red over blue", warm[0] > warm[2])
    }

    @Test
    fun solPhaseLockPacer_locksIntegerDisplaysAndStepsNeutralOn90HzOrJitter() {
        val period120Hz = 8_333_333L
        val interval60Fps = 16_666_667L
        val interval30Fps = 33_333_333L

        val nudgeEarly = SolVideoPipeline.computePhaseLockNudgeNs(
            wakeNs = 100_500_000L,
            lastArrivalNs = 100_000_000L,
            smoothedGamePeriodNs = period120Hz,
            arrivalJitterNs = 200_000L,
            frameIntervalNs = interval60Fps
        )
        assertEquals(SolVideoPipeline.PHASE_LOCK_MAX_NUDGE_NS, nudgeEarly)

        val nudgeLate = SolVideoPipeline.computePhaseLockNudgeNs(
            wakeNs = 107_800_000L,
            lastArrivalNs = 100_000_000L,
            smoothedGamePeriodNs = period120Hz,
            arrivalJitterNs = 200_000L,
            frameIntervalNs = interval60Fps
        )
        assertEquals(-SolVideoPipeline.PHASE_LOCK_MAX_NUDGE_NS, nudgeLate)

        assertEquals(
            0L,
            SolVideoPipeline.computePhaseLockNudgeNs(
                wakeNs = 103_800_000L,
                lastArrivalNs = 100_000_000L,
                smoothedGamePeriodNs = period120Hz,
                arrivalJitterNs = 200_000L,
                frameIntervalNs = interval60Fps
            )
        )

        assertEquals(
            0L,
            SolVideoPipeline.computePhaseLockNudgeNs(
                wakeNs = 100_500_000L,
                lastArrivalNs = 100_000_000L,
                smoothedGamePeriodNs = 11_111_111L,
                arrivalJitterNs = 200_000L,
                frameIntervalNs = interval60Fps
            )
        )

        assertTrue(
            SolVideoPipeline.computePhaseLockNudgeNs(
                wakeNs = 100_500_000L,
                lastArrivalNs = 100_000_000L,
                smoothedGamePeriodNs = 11_111_111L,
                arrivalJitterNs = 200_000L,
                frameIntervalNs = interval30Fps
            ) > 0L
        )

        assertEquals(
            0L,
            SolVideoPipeline.computePhaseLockNudgeNs(
                wakeNs = 100_500_000L,
                lastArrivalNs = 100_000_000L,
                smoothedGamePeriodNs = period120Hz,
                arrivalJitterNs = 3_000_000L,
                frameIntervalNs = interval60Fps
            )
        )
    }

    @Test
    fun hudDirtySignatureAndV165UiLabels_formatCinemaAndKelvinCleanly() {
        val sigA = SolVideoPipeline.buildHudDirtySignature(60, 41.24f, 12.31f, isCoolMode = false)
        val sigB = SolVideoPipeline.buildHudDirtySignature(60, 41.21f, 12.34f, isCoolMode = false)
        val sigC = SolVideoPipeline.buildHudDirtySignature(60, 41.30f, 12.31f, isCoolMode = false)
        val sigCool = SolVideoPipeline.buildHudDirtySignature(60, 41.24f, 12.31f, isCoolMode = true)
        assertEquals(sigA, sigB)
        assertNotEquals(sigA, sigC)
        assertNotEquals(sigA, sigCool)

        assertEquals("Cinema: Sol Cinema", MainActivity.formatCinemaGradeButtonLabel("SOL_CINEMA"))
        assertEquals("Cinema: Sol Cinema", MainActivity.formatCinemaGradeButtonLabel("AGX"))
        assertEquals("Cinema: RRR Blockbuster", MainActivity.formatCinemaGradeButtonLabel("BLOCKBUSTER"))
        assertEquals("Cinema: Esports Clarity", MainActivity.formatCinemaGradeButtonLabel("ESPORTS"))
        assertEquals("Cinema Grade: OFF", MainActivity.formatCinemaGradeButtonLabel("OFF"))

        assertEquals("Temp: ICY (7500K)", MainActivity.formatColorTempButtonLabel("ICY"))
        assertEquals("Temp: GOLDEN (5600K)", MainActivity.formatColorTempButtonLabel("GOLDEN"))
        assertEquals("Grade:CINE", SolFloatingPillController.formatCompactCinemaGradeTag("SOL_CINEMA"))
        assertEquals("Grade:CINE", SolFloatingPillController.formatCompactCinemaGradeTag("AGX"))
        assertEquals("Grade:RRR", SolFloatingPillController.formatCompactCinemaGradeTag("BLOCKBUSTER"))
        assertEquals("Grade:ESPT", SolFloatingPillController.formatCompactCinemaGradeTag("ESPORTS"))
        assertEquals("Temp:GOLD", SolFloatingPillController.formatCompactColorTempTag("GOLDEN"))
    }
}

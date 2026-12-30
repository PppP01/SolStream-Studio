/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.video

import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import com.solgaming.solstreamstudio.DeviceScanSummary
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.HardwareEncoderReport
import com.solgaming.solstreamstudio.SolVideoPipeline
import com.solgaming.solstreamstudio.StreamSettings
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware MediaCodec Configuration, Event-Driven SolEye™ ROI (-2/+2 QP), Annex-B CSD Parsing
 * & SolPhaseLock™ 2.0 Math:
 * Offloads all hardware encoder negotiation, ROI rect generation, Rational PTS pacing,
 * and SPS/PPS/VPS extraction cleanly out of SolVideoPipeline.kt.
 */
internal object SolVideoEncoderHelper {

    const val MAX_TRANSIENT_CODEC_RETRIES = 5
    const val RATIONAL_PTS_STALL_SNAP_NS = 65_000_000L
    const val PHASE_LOCK_DEADBAND_NS = 1_200_000L
    const val PHASE_LOCK_MAX_NUDGE_NS = 250_000L
    const val PHASE_LOCK_MAX_JITTER_NS = 2_500_000L

    data class ConfiguredEncoder(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val actualIsVbr: Boolean,
        val actualIsHdr10: Boolean
    )

    fun resolveCandidateHardwareEncoders(
        scan: DeviceScanSummary,
        requestedCodec: String,
        strictCodecOnly: Boolean = false
    ): List<HardwareEncoderReport> {
        val rawCandidates = buildList {
            scan.findReport(requestedCodec)?.let { add(it) }
            if (!strictCodecOnly) {
                if (requestedCodec != "H264") {
                    scan.hevcHardware?.let { add(it) }
                }
                scan.h264Hardware?.let { add(it) }
                scan.hevcHardware?.let { add(it) }
            }
        }.distinctBy { it.encoderName }

        val realVerified = rawCandidates.filter { it.verifiedRealEncode }
        val surfaceVerified = rawCandidates.filter { !it.verifiedRealEncode && it.verifiedSurfaceConfigure }
        val metadataAdvertised = rawCandidates.filter {
            !it.verifiedRealEncode && !it.verifiedSurfaceConfigure && it.advertisedByMetadata
        }
        return realVerified + surfaceVerified + metadataAdvertised
    }

    fun resolveVerifiedHdr10Output(
        tryHdrThisAttempt: Boolean,
        reportedTransfer: Int,
        reportedProfile: Int
    ): Boolean {
        if (!tryHdrThisAttempt) return false
        val hasHdrTransfer = reportedTransfer == MediaFormat.COLOR_TRANSFER_HLG ||
            reportedTransfer == MediaFormat.COLOR_TRANSFER_ST2084
        val has10BitProfile = reportedProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
            reportedProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
            reportedProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        if (hasHdrTransfer || has10BitProfile) return true
        if (reportedTransfer < 0 && reportedProfile < 0) return true
        return false
    }

    fun selectSupportedProfileLevel(
        codec: MediaCodec,
        mimeType: String,
        codecKey: String,
        width: Int,
        height: Int,
        wantHdr10: Boolean
    ): Pair<Int, Int>? {
        return try {
            val caps = codec.codecInfo.getCapabilitiesForType(mimeType)
            val levels = caps.profileLevels ?: return null
            val maxDim = max(width, height)

            when (codecKey) {
                "H264" -> {
                    val targetProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                    val minLevel = when {
                        maxDim >= 3840 -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
                        maxDim >= 2560 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
                        maxDim >= 1920 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                        else -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                    }
                    val match = levels
                        .filter { it.profile == targetProfile && it.level >= minLevel }
                        .minByOrNull { it.level }
                        ?: levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }
                    match?.let { it.profile to it.level }
                }
                "HEVC" -> {
                    val targetProfile = if (wantHdr10) {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    } else {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                    }
                    val minLevel = when {
                        maxDim >= 3840 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                        maxDim >= 2560 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
                        maxDim >= 1920 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                        else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31
                    }
                    val match = levels
                        .filter { it.profile == targetProfile && it.level >= minLevel }
                        .minByOrNull { it.level }
                        ?: levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }
                    match?.let { it.profile to it.level }
                }
                "AV1" -> {
                    val targetProfile = MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8
                    val match = levels.filter { it.profile == targetProfile }.maxByOrNull { it.level }
                    match?.let { it.profile to it.level }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun configureHardwareSurfaceEncoder(
        report: HardwareEncoderReport,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        wantVbr: Boolean,
        requireStrictCbr: Boolean,
        wantHdr10: Boolean,
        settings: StreamSettings
    ): ConfiguredEncoder? {
        if (requireStrictCbr && !report.supportsCbr) {
            return null
        }

        for (attempt in 1..3) {
            var codec: MediaCodec? = null
            var inputSurface: Surface? = null
            try {
                val created = MediaCodec.createByCodecName(report.encoderName)
                codec = created
                val tryHdrThisAttempt = wantHdr10 && report.codecKey == "HEVC" && attempt == 1
                val requestedMode = when {
                    requireStrictCbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    wantVbr && report.supportsVbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    report.supportsCbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    else -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                }

                val keyframeSec = settings.keyframeIntervalSec.coerceIn(1, 4)

                val format = MediaFormat.createVideoFormat(report.mimeType, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, requestedMode)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)

                    if (attempt <= 2) {
                        if (tryHdrThisAttempt) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                        } else {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        }

                        setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                        setInteger(MediaFormat.KEY_PRIORITY, 1)

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && settings.lowLatencyCodecHint) {
                            setInteger(MediaFormat.KEY_LATENCY, 1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
                            val qpMin = 14
                            setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, qpMin)
                            setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, qpMin)
                            setInteger(MediaFormat.KEY_VIDEO_QP_B_MIN, qpMin)
                            if (settings.qpMaxCap in 24..51 && attempt == 1) {
                                val qpCap = settings.qpMaxCap
                                setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, qpCap)
                                setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, qpCap)
                                setInteger(MediaFormat.KEY_VIDEO_QP_B_MAX, qpCap)
                            }
                            val encLower = report.encoderName.lowercase(Locale.US)
                            if (encLower.contains("exynos") || encLower.contains("sec")) {
                                setInteger("vendor.sec-ext-enc-qp-range.I-minQP", qpMin)
                                setInteger("vendor.sec-ext-enc-qp-range.P-minQP", qpMin)
                            }
                        } else {
                            setInteger("allow-frame-drop", 0)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            setInteger(
                                MediaFormat.KEY_VIDEO_ENCODING_STATISTICS_LEVEL,
                                MediaFormat.VIDEO_ENCODING_STATISTICS_LEVEL_1
                            )
                        }
                        if (report.supportsRoi && settings.roiMode.uppercase(Locale.US) != "OFF" && attempt == 1) {
                            try { setFeatureEnabled("region-of-interest", true) } catch (_: Exception) {}
                        }
                        if (attempt == 1 && report.codecKey == "AV1" && max(width, height) >= 3840) {
                            try { setInteger("tile-columns", 2) } catch (_: Exception) {}
                        }
                        if (report.complexityMax > report.complexityMin) {
                            setInteger(MediaFormat.KEY_COMPLEXITY, (report.complexityMin + report.complexityMax + 1) / 2)
                        }
                    }

                    if (attempt == 1) {
                        selectSupportedProfileLevel(
                            codec = created,
                            mimeType = report.mimeType,
                            codecKey = report.codecKey,
                            width = width,
                            height = height,
                            wantHdr10 = tryHdrThisAttempt
                        )?.let { (prof, lvl) ->
                            setInteger(MediaFormat.KEY_PROFILE, prof)
                            setInteger(MediaFormat.KEY_LEVEL, lvl)
                        }
                    }
                }

                created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surf = created.createInputSurface()
                inputSurface = surf
                created.start()

                val outFmt = try { created.outputFormat } catch (_: Exception) { null }
                val actualMode = try {
                    if (outFmt != null && outFmt.containsKey(MediaFormat.KEY_BITRATE_MODE)) {
                        outFmt.getInteger(MediaFormat.KEY_BITRATE_MODE)
                    } else {
                        requestedMode
                    }
                } catch (_: Exception) {
                    requestedMode
                }
                val isActualVbr = actualMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                if (requireStrictCbr && isActualVbr) {
                    try { surf.release() } catch (_: Exception) {}
                    try { created.stop() } catch (_: Exception) {}
                    try { created.release() } catch (_: Exception) {}
                    DiagnosticsLogger.log(
                        "VIDEO_ERR",
                        "Hardware encoder ${report.encoderName} fell back to VBR on a strict CBR destination; rejecting attempt #$attempt."
                    )
                    continue
                }

                val reportedTransfer = try {
                    if (outFmt != null && outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    } else -1
                } catch (_: Exception) { -1 }
                val reportedProfile = try {
                    if (outFmt != null && outFmt.containsKey(MediaFormat.KEY_PROFILE)) {
                        outFmt.getInteger(MediaFormat.KEY_PROFILE)
                    } else -1
                } catch (_: Exception) { -1 }

                val verifiedHdrOutput = resolveVerifiedHdr10Output(
                    tryHdrThisAttempt = tryHdrThisAttempt,
                    reportedTransfer = reportedTransfer,
                    reportedProfile = reportedProfile
                )

                if (attempt > 1) {
                    DiagnosticsLogger.log(
                        "VIDEO_CFG",
                        "Hardware encoder ${report.encoderName} configured cleanly on attempt #$attempt.",
                        "${width}x${height}@${fps} mode=${if (isActualVbr) "VBR" else "CBR"}"
                    )
                }
                return ConfiguredEncoder(
                    codec = created,
                    inputSurface = surf,
                    actualIsVbr = isActualVbr,
                    actualIsHdr10 = verifiedHdrOutput
                )
            } catch (e: Exception) {
                try { inputSurface?.release() } catch (_: Exception) {}
                try { codec?.release() } catch (_: Exception) {}
                if (attempt == 3) {
                    DiagnosticsLogger.log(
                        "VIDEO_ERR",
                        "Hardware encoder ${report.encoderName} rejected ${width}x${height}@${fps} configuration.",
                        "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }
        }
        return null
    }

    /**
     * Event-Driven SolEye™ Psychovisual Hardware ROI Driver:
     * Uses API 35+ MediaFormat.QpOffsetRect / PARAMETER_KEY_QP_OFFSET_RECTS with API 30-34 fallback.
     * Supports neutral 0-QP reset rects when ROI is disabled or entering BRB.
     */
    fun pushSolEyeRoiRegions(
        codec: MediaCodec,
        primarySupportsRoi: Boolean,
        primaryEncoderName: String,
        regions: List<SolVideoPipeline.RoiRegion>
    ) {
        if (!primarySupportsRoi || Build.VERSION.SDK_INT < Build.VERSION_CODES.R || regions.isEmpty()) return
        try {
            val formattedSpec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                val apiRects = regions.map { r ->
                    MediaFormat.QpOffsetRect(Rect(r.left, r.top, r.right, r.bottom), r.qpOffset)
                }
                MediaFormat.QpOffsetRect.flattenToString(apiRects)
            } else {
                formatLegacyRoiRectSpec(regions)
            }
            val encLower = primaryEncoderName.lowercase(Locale.US)
            val b = Bundle().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    putString(MediaCodec.PARAMETER_KEY_QP_OFFSET_RECTS, formattedSpec)
                } else {
                    putString("qp-offset-rects", formattedSpec)
                }
                if (encLower.contains("qti") || encLower.contains("qcom")) {
                    putString("vendor.qti-ext-enc-roiinfo.rect-payload", formattedSpec)
                }
            }
            codec.setParameters(b)
        } catch (_: Exception) {
        }
    }

    fun buildNeutralResetRoiRegion(width: Int, height: Int): List<SolVideoPipeline.RoiRegion> {
        val safeW = max(64, width)
        val safeH = max(64, height)
        return listOf(SolVideoPipeline.RoiRegion(0, 0, safeW, safeH, 0))
    }

    fun buildRoiLayoutSignature(
        width: Int,
        height: Int,
        mode: String,
        isVerticalShorts: Boolean,
        shortsSharpScaleY: Float,
        shortsTranslateY: Float,
        hasActiveLoupes: Boolean,
        isLiveScene: Boolean
    ): String {
        val effMode = if (isLiveScene) mode.trim().uppercase(Locale.US) else "OFF"
        val sy = (shortsSharpScaleY * 100f).roundToInt()
        val ty = (shortsTranslateY * 100f).roundToInt()
        return "$width:$height:$effMode:$isVerticalShorts:$sy:$ty:$hasActiveLoupes"
    }

    // === ANNEX-B CSD & FORMAT TELEMETRY HELPERS ===

    fun buildFormatSignature(format: MediaFormat): String {
        return try {
            val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else -1
            val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else -1
            val std = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            val rng = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
            val trf = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val prof = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else -1
            "$w:$h:$prof:$std:$rng:$trf"
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun combineCsdBuffers(format: MediaFormat): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            val keys = arrayOf("csd-0", "csd-1", "csd-2")
            for (k in keys) {
                val bb = format.getByteBuffer(k)?.duplicate() ?: continue
                if (bb.remaining() <= 0) continue
                val arr = ByteArray(bb.remaining()).also { bb.get(it) }
                val hasStartCode = (arr.size >= 4 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 0 && arr[3].toInt() == 1) ||
                    (arr.size >= 3 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 1)
                if (!hasStartCode) {
                    out.write(byteArrayOf(0, 0, 0, 1))
                }
                out.write(arr)
            }
            val merged = out.toByteArray()
            if (merged.isNotEmpty()) merged else null
        } catch (_: Exception) {
            null
        }
    }

    fun logActualEncoderOutputFormat(format: MediaFormat, codecKey: String) {
        try {
            val std = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            val rng = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
            val trf = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val prof = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else -1
            DiagnosticsLogger.log(
                "VIDEO_FMT",
                "$codecKey hardware encoder locked output format.",
                "profile=$prof colorStd=$std colorRange=$rng transfer=$trf"
            )
        } catch (_: Exception) {
        }
    }

    fun extractAndSendCodecHeaders(
        format: MediaFormat,
        codecKey: String,
        combinedCsd: ByteArray,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit
    ) {
        val csd0 = format.getByteBuffer("csd-0")?.duplicate() ?: return
        when (codecKey) {
            "H264" -> {
                val csd1 = format.getByteBuffer("csd-1")?.duplicate()
                if (csd1 != null) {
                    onVideoConfig(stripStartCode(csd0), stripStartCode(csd1), null)
                } else {
                    parseAnnexBNalsAndSend(ByteBuffer.wrap(combinedCsd), isHevc = false, onVideoConfig)
                }
            }
            "HEVC" -> parseAnnexBNalsAndSend(ByteBuffer.wrap(combinedCsd), isHevc = true, onVideoConfig)
            "AV1" -> onVideoConfig(copyBuffer(csd0), null, null)
        }
    }

    fun extractHeadersFromConfigBuffer(
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo,
        codecKey: String,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit
    ) {
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        when (codecKey) {
            "H264" -> parseAnnexBNalsAndSend(dup, isHevc = false, onVideoConfig)
            "HEVC" -> parseAnnexBNalsAndSend(dup, isHevc = true, onVideoConfig)
            "AV1" -> onVideoConfig(copyBuffer(dup), null, null)
        }
    }

    private fun stripStartCode(src: ByteBuffer): ByteBuffer {
        val arr = ByteArray(src.remaining())
        src.get(arr)
        val offset = when {
            arr.size >= 4 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 0 && arr[3].toInt() == 1 -> 4
            arr.size >= 3 && arr[0].toInt() == 0 && arr[1].toInt() == 0 && arr[2].toInt() == 1 -> 3
            else -> 0
        }
        return ByteBuffer.wrap(arr.copyOfRange(offset, arr.size))
    }

    private fun parseAnnexBNalsAndSend(
        source: ByteBuffer,
        isHevc: Boolean,
        onVideoConfig: (sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) -> Unit
    ) {
        val bytes = ByteArray(source.remaining())
        source.get(bytes)
        val nals = splitAnnexBNalsWithStartCode(bytes)

        var vps: ByteBuffer? = null
        var sps: ByteBuffer? = null
        var pps: ByteBuffer? = null

        for (nal in nals) {
            val scLen = if (nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 0 && nal[3].toInt() == 1) 4 else 3
            if (nal.size <= scLen) continue
            val rawNal = nal.copyOfRange(scLen, nal.size)
            val headerByte = rawNal[0].toInt() and 0xFF
            if (isHevc) {
                when ((headerByte shr 1) and 0x3F) {
                    32 -> vps = ByteBuffer.wrap(rawNal)
                    33 -> sps = ByteBuffer.wrap(rawNal)
                    34 -> pps = ByteBuffer.wrap(rawNal)
                }
            } else {
                when (headerByte and 0x1F) {
                    7 -> sps = ByteBuffer.wrap(rawNal)
                    8 -> pps = ByteBuffer.wrap(rawNal)
                }
            }
        }
        val finalSps = sps ?: return
        onVideoConfig(finalSps, pps, vps)
    }

    private fun splitAnnexBNalsWithStartCode(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i < data.size - 3) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i)
                    i += 3
                    continue
                } else if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return listOf(data)
        val out = mutableListOf<ByteArray>()
        for (idx in starts.indices) {
            val from = starts[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            out.add(data.copyOfRange(from, to))
        }
        return out
    }

    private fun copyBuffer(src: ByteBuffer): ByteBuffer {
        val arr = ByteArray(src.remaining())
        src.get(arr)
        return ByteBuffer.wrap(arr)
    }

    // === PURE SOLPHASELOCK™ 2.0, SOLEYE™ ROI (-2/+2 QP) & RESOLUTION LADDER MATH ===

    fun computeRationalPtsNs(
        state: SolVideoPipeline.RationalPtsState,
        nowRelNs: Long,
        outputFps: Int
    ): Pair<Long, SolVideoPipeline.RationalPtsState> {
        val safeFps = if (outputFps <= 30) 30L else 60L
        val safeNow = max(1_000L, nowRelNs)

        if (state.anchorRelNs < 0L) {
            val initState = SolVideoPipeline.RationalPtsState(
                anchorRelNs = safeNow,
                rationalIndex = 1L,
                lastPtsNs = safeNow
            )
            return safeNow to initState
        }

        val candidatePts = state.anchorRelNs + ((state.rationalIndex * 1_000_000_000L) / safeFps)
        val driftNs = safeNow - candidatePts

        if (abs(driftNs) > RATIONAL_PTS_STALL_SNAP_NS) {
            val snapped = max(state.lastPtsNs + 1_000_000L, safeNow)
            val nextState = SolVideoPipeline.RationalPtsState(
                anchorRelNs = snapped,
                rationalIndex = 1L,
                lastPtsNs = snapped
            )
            return snapped to nextState
        }

        val monotonicPts = max(state.lastPtsNs + 1_000_000L, candidatePts)
        val nextState = SolVideoPipeline.RationalPtsState(
            anchorRelNs = state.anchorRelNs,
            rationalIndex = state.rationalIndex + 1L,
            lastPtsNs = monotonicPts
        )
        return monotonicPts to nextState
    }

    fun buildSolEyeRoiRegions(
        width: Int,
        height: Int,
        mode: String,
        isVerticalShorts: Boolean,
        shortsSharpScaleY: Float = 0.45f,
        shortsTranslateY: Float = 0.0f,
        hasActiveLoupes: Boolean = false
    ): List<SolVideoPipeline.RoiRegion> {
        val safeW = max(64, width)
        val safeH = max(64, height)
        val m = mode.trim().uppercase(Locale.US)
        if (m == "OFF") return emptyList()

        val out = ArrayList<SolVideoPipeline.RoiRegion>(4)
        fun addSafe(l: Int, t: Int, r: Int, b: Int, qp: Int) {
            val cl = l.coerceIn(0, safeW - 2)
            val ct = t.coerceIn(0, safeH - 2)
            val cr = r.coerceIn(cl + 2, safeW)
            val cb = b.coerceIn(ct + 2, safeH)
            if (cr - cl >= 16 && cb - ct >= 16) {
                out.add(SolVideoPipeline.RoiRegion(cl, ct, cr, cb, qp))
            }
        }

        if (isVerticalShorts) {
            val topNdc = (shortsTranslateY + shortsSharpScaleY).coerceIn(-0.95f, 0.98f)
            val botNdc = (shortsTranslateY - shortsSharpScaleY).coerceIn(-0.98f, 0.95f)
            val gameTopPx = ((1.0f - topNdc) * 0.5f * safeH).roundToInt().coerceIn(0, safeH - 32)
            val gameBotPx = ((1.0f - botNdc) * 0.5f * safeH).roundToInt().coerceIn(gameTopPx + 32, safeH)

            if (m == "CENTER") {
                addSafe((safeW * 0.12f).roundToInt(), gameTopPx, (safeW * 0.88f).roundToInt(), gameBotPx, -2)
            } else {
                addSafe(0, gameTopPx, safeW, gameBotPx, -2)
                if (hasActiveLoupes && gameTopPx >= 80) {
                    val loupeTopPx = (safeH * 0.15f).roundToInt().coerceAtMost(gameTopPx - 32).coerceAtLeast(0)
                    addSafe(0, loupeTopPx, safeW, gameTopPx, -2)
                    if (loupeTopPx >= 32) addSafe(0, 0, safeW, loupeTopPx, +2)
                } else if (gameTopPx >= 32) {
                    addSafe(0, 0, safeW, gameTopPx, +2)
                }
                if (safeH - gameBotPx >= 32) addSafe(0, gameBotPx, safeW, safeH, +2)
            }
            return out
        }

        val cTop = (safeH * 0.18f).roundToInt()
        val cBot = (safeH * 0.82f).roundToInt()
        val cLeft = (safeW * 0.18f).roundToInt()
        val cRight = (safeW * 0.82f).roundToInt()

        when (m) {
            "CENTER" -> addSafe(cLeft, cTop, cRight, cBot, -2)
            "HUD" -> {
                addSafe((safeW * 0.72f).roundToInt(), 0, safeW, (safeH * 0.34f).roundToInt(), -1)
                addSafe(0, (safeH * 0.74f).roundToInt(), safeW, safeH, -1)
            }
            else -> {
                addSafe(cLeft, cTop, cRight, cBot, -2)
                addSafe((safeW * 0.74f).roundToInt(), 0, safeW, (safeH * 0.32f).roundToInt(), -1)
            }
        }
        return out
    }

    fun formatLegacyRoiRectSpec(regions: List<SolVideoPipeline.RoiRegion>): String {
        return buildString {
            for (r in regions) {
                append(r.top).append(',').append(r.left)
                    .append('-').append(r.bottom).append(',').append(r.right)
                    .append('=').append(r.qpOffset).append(';')
            }
        }
    }

    fun resolveInitialPacketPoolSlotBytes(maxDimPx: Int): Int =
        if (maxDimPx <= 1920) 262_144 else 786_432

    fun resolveCfrOutputFps(targetFps: Int): Int = if (targetFps <= 30) 30 else 60

    fun resolveCfrCaptureFps(targetFps: Int, sceneMode: String, coolModeActive: Boolean): Int {
        val base = resolveCfrOutputFps(targetFps)
        return if (!sceneMode.equals("LIVE", ignoreCase = true) || coolModeActive) min(base, 30) else base
    }

    fun computePhaseLockNudgeNs(
        wakeNs: Long,
        lastArrivalNs: Long,
        smoothedGamePeriodNs: Long,
        arrivalJitterNs: Long,
        frameIntervalNs: Long
    ): Long {
        if (lastArrivalNs <= 0L || smoothedGamePeriodNs !in 5_500_000L..36_000_000L) return 0L
        if (frameIntervalNs <= 0L || arrivalJitterNs > PHASE_LOCK_MAX_JITTER_NS) return 0L

        val ageNs = wakeNs - lastArrivalNs
        if (ageNs < 0L || ageNs > smoothedGamePeriodNs * 2L) return 0L

        val ratio = frameIntervalNs.toDouble() / smoothedGamePeriodNs.toDouble()
        val nearestInt = ratio.roundToInt().coerceAtLeast(1)
        if (abs(ratio - nearestInt) > 0.08) return 0L

        val phaseNs = ageNs % smoothedGamePeriodNs
        val targetPhaseNs = (smoothedGamePeriodNs * 45L) / 100L
        val errorNs = targetPhaseNs - phaseNs
        if (abs(errorNs) <= PHASE_LOCK_DEADBAND_NS) return 0L

        return (errorNs / 4L).coerceIn(-PHASE_LOCK_MAX_NUDGE_NS, PHASE_LOCK_MAX_NUDGE_NS)
    }

    fun shouldRequestPacingSyncFrame(
        sceneChanged: Boolean,
        fpsChanged: Boolean,
        effectiveFps: Int,
        targetFps: Int,
        elapsedSinceLastSyncMs: Long,
        keyframeIntervalSec: Int
    ): Boolean {
        if (sceneChanged || fpsChanged) return true
        val intervalMs = keyframeIntervalSec.coerceIn(1, 4) * 1000L
        return effectiveFps < targetFps && elapsedSinceLastSyncMs >= intervalMs
    }

    fun shouldRetryTransientCodecException(
        isTransient: Boolean,
        isRunning: Boolean,
        consecutiveTransientErrors: Int
    ): Boolean = isTransient && isRunning && consecutiveTransientErrors < MAX_TRANSIENT_CODEC_RETRIES

    fun resolveSupportedResolutionAndFps(
        report: HardwareEncoderReport,
        reqWidth: Int,
        reqHeight: Int,
        reqFps: Int
    ): Triple<Int, Int, Int> {
        val reqLong = max(reqWidth, reqHeight)
        val want60 = reqFps >= 60

        if (reqLong >= 3840) {
            if (want60 && report.supports4k60) return Triple(3840, 2160, 60)
            if (report.supports4k30 || report.supports4k60) return Triple(3840, 2160, 30)
        }
        if (reqLong >= 2560) {
            if (want60 && report.supports1440p60) return Triple(2560, 1440, 60)
            if (report.supports1440p30 || report.supports1440p60) return Triple(2560, 1440, 30)
        }
        if (reqLong >= 1920) {
            if (want60 && report.supports1080p60) return Triple(1920, 1080, 60)
            if (!want60 && (report.supports1080p30 || report.supports1080p60)) return Triple(1920, 1080, 30)
            if (report.supports1080p30) return Triple(1920, 1080, 30)
            if (want60 && report.supports720p60) return Triple(1280, 720, 60)
        }
        if (reqLong >= 1280) {
            if (want60 && report.supports720p60) return Triple(1280, 720, 60)
            if (report.supports720p30 || report.supports720p60) return Triple(1280, 720, 30)
        }
        if (reqLong >= 800) {
            if (report.supports480p60 || report.supports480p30 || report.supports480p) {
                val fps480 = if (want60 && report.supports480p60) 60 else 30
                return Triple(854, 480, fps480)
            }
            return Triple(1280, 720, if (want60 && report.supports720p60) 60 else 30)
        }
        if (report.supports360p60 || report.supports360p30 || report.supports360p) {
            val fps360 = if (want60 && report.supports360p60) 60 else 30
            return Triple(640, 360, fps360)
        }
        if (report.supports480p) return Triple(854, 480, 30)
        return Triple(1280, 720, 30)
    }

    fun buildResolutionFallbackLadder(
        report: HardwareEncoderReport,
        startLong: Int,
        startShort: Int,
        startFps: Int
    ): List<Triple<Int, Int, Int>> {
        val allTiers = buildList {
            add(Triple(startLong, startShort, startFps))
            if (startLong >= 3840 && startFps >= 60 && (report.supports4k30 || report.supports4k60)) add(Triple(3840, 2160, 30))
            if (startLong >= 3840 && report.supports1440p60 && startFps >= 60) add(Triple(2560, 1440, 60))
            if (startLong >= 2560 && (report.supports1440p30 || report.supports1440p60)) add(Triple(2560, 1440, 30))
            if (startLong >= 1920 && report.supports1080p60 && startFps >= 60) add(Triple(1920, 1080, 60))
            if (startLong >= 1920 && (report.supports1080p30 || report.supports1080p60)) add(Triple(1920, 1080, 30))
            if (startLong >= 1280 && report.supports720p60 && startFps >= 60) add(Triple(1280, 720, 60))
            if (startLong >= 1280 && (report.supports720p30 || report.supports720p60)) add(Triple(1280, 720, 30))
            if (startLong >= 800 && report.supports480p60 && startFps >= 60) add(Triple(854, 480, 60))
            if (startLong >= 800 && (report.supports480p30 || report.supports480p)) add(Triple(854, 480, 30))
            if (report.supports360p60 && startFps >= 60) add(Triple(640, 360, 60))
            if (report.supports360p30 || report.supports360p) add(Triple(640, 360, 30))
            if (startLong < 1280 && (report.supports720p30 || report.supports720p60)) add(Triple(1280, 720, 30))
        }
        return allTiers.distinct()
    }
}

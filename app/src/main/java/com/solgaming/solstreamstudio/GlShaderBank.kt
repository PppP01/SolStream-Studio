/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Self-contained OpenGL ES 3.0 (Fast-FP16 + highp Color Math) & ES 2.0 SolClarity™ Ultra shader bank.
 *
 * Zero-LUT, 0-byte VRAM single-pass broadcast pipeline (works on HEVC, H.264 & AV1 across 360p–4K, SDR & 10-Bit HDR10):
 * 1. Scale-Aware Spatial Resampler:
 *    - Downscaling (scaleRatio < 0.95): 4-Tap Rotated Grid Supersampling (RGSS) eliminates shimmer & lowers HEVC QP
 *    - Upscaling (scaleRatio >= 0.95): Precomputed uTexSize 5-tap TMU Bicubic or Lanczos
 *    - Blur passes: Single-pass 5-Tap Rotated Kawase Blur (-44.4% blur reads, 0 B extra VRAM)
 * 2. Coordinate-Locked Luminance-Only AMD FidelityFX CAS (Luma-CAS, Y-only, halo-free) + Adaptive Shadow Boost
 * 3. Zero-Darkening highp Broadcast Grades: OFF | SOL_CINEMA (Bright Filmic) | BLOCKBUSTER (RRR Gold & Teal) | ESPORTS (Clarity)
 * 4. AMOLED Vivid 2.0 (Samsung S24/S25/S26 Ultra Vivid + mDNIe glass clarity & perceptual chroma pop)
 * 5. 5-Step BT.709 Luminance-Balanced Kelvin White Balance (ICY 7500K .. WARM 4800K)
 * 6. Official ITU-R BT.2087 (BT.709 -> BT.2020) + ARIB STD-B67 / BT.2100 HLG OETF when 10-Bit HDR10 is active
 */
internal object GlShaderBank {

    const val SPATIAL_BILINEAR = 0.0f
    const val SPATIAL_RGSS_DOWNSCALE = 1.0f
    const val SPATIAL_BICUBIC_UPSCALE = 2.0f
    const val SPATIAL_LANCZOS_UPSCALE = 3.0f

    // BT.709 luminance-balanced RGB weights (0.2126*R + 0.7152*G + 0.0722*B == 1.000)
    private val KELVIN_ICY = floatArrayOf(0.9389f, 1.0069f, 1.1115f)     // 7500K
    private val KELVIN_COOL = floatArrayOf(0.9691f, 1.0034f, 1.0578f)    // 6800K
    private val KELVIN_NEUTRAL = floatArrayOf(1.0000f, 1.0000f, 1.0000f) // 6500K
    private val KELVIN_GOLDEN = floatArrayOf(1.0362f, 0.9956f, 0.9371f)  // 5600K
    private val KELVIN_WARM = floatArrayOf(1.0717f, 0.9909f, 0.8786f)    // 4800K

    // Official ITU-R BT.2100 / ARIB STD-B67 HLG OETF constants
    internal const val HLG_A = 0.17883277
    internal const val HLG_B = 0.28466892
    internal const val HLG_C = 0.55991073

    data class OesHandles(
        val programId: Int,
        val aPosLoc: Int,
        val aTexLoc: Int,
        val uMvpLoc: Int,
        val uTexMatLoc: Int,
        val uTexSamplerLoc: Int,
        val uTexelStepLoc: Int,
        val uTexSizeLoc: Int,
        val uFastPassthroughLoc: Int,
        val uSpatialModeLoc: Int,
        val uBlurModeLoc: Int,
        val uShadowBoostLoc: Int,
        val uGradeModeLoc: Int,
        val uVividLoc: Int,
        val uKelvinTintLoc: Int,
        val uSharpenLoc: Int,
        val uIsHdr10Loc: Int
    )

    data class Rgba2dHandles(
        val programId: Int,
        val aPosLoc: Int,
        val aTexLoc: Int,
        val uMvpLoc: Int,
        val uSamplerLoc: Int
    )

    fun resolveKelvinTintRgb(tempMode: String): FloatArray {
        return when (tempMode.trim().uppercase(Locale.US)) {
            "ICY" -> KELVIN_ICY
            "COOL" -> KELVIN_COOL
            "GOLDEN" -> KELVIN_GOLDEN
            "WARM" -> KELVIN_WARM
            else -> KELVIN_NEUTRAL
        }
    }

    fun resolveCinemaGradeUniform(gradeMode: String): Float {
        return when (gradeMode.trim().uppercase(Locale.US)) {
            "SOL_CINEMA", "AGX", "FILMIC", "ACES" -> 1.0f
            "BLOCKBUSTER" -> 2.0f
            "ESPORTS" -> 3.0f
            else -> 0.0f
        }
    }

    /**
     * Resolves the optimal single-pass spatial mode based on user upscaler choice and exact
     * visible output-to-input pixel ratio. Automatically switches BICUBIC/LANCZOS to 4-tap RGSS
     * anti-aliased downscaling whenever scaleRatio < 0.95 so downscaled 1080p/Shorts never shimmer.
     */
    fun resolveSpatialMode(
        upscalerMode: String,
        scaleRatio: Float,
        forceBilinear: Boolean,
        isBlurPass: Boolean,
        moderateCoolerRepeatFrame: Boolean
    ): Float {
        if (forceBilinear || isBlurPass || moderateCoolerRepeatFrame) return SPATIAL_BILINEAR
        val norm = upscalerMode.trim().uppercase(Locale.US)
        if (norm == "BILINEAR") return SPATIAL_BILINEAR
        if (scaleRatio < 0.95f) return SPATIAL_RGSS_DOWNSCALE
        return if (norm == "LANCZOS") SPATIAL_LANCZOS_UPSCALE else SPATIAL_BICUBIC_UPSCALE
    }

    // === PURE-KOTLIN CPU MIRRORS OF HIGHP SHADER MATH (FOR DETERMINISTIC JVM UNIT TESTS) ===

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (abs(edge1 - edge0) < 1e-6f) return if (x >= edge1) 1.0f else 0.0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }

    fun computeLumaCasOutputCpu(
        cL: Float,
        nL: Float,
        sL: Float,
        eL: Float,
        wL: Float,
        sharpenStrength: Float
    ): Float {
        val mn4 = min(min(nL, sL), min(eL, wL))
        val mx4 = max(max(nL, sL), max(eL, wL))
        val mn5 = min(mn4, cL)
        val mx5 = max(mx4, cL)
        val amp = sqrt((min(mn5, 1.0f - mx5) / max(mx5, 0.001f)).coerceIn(0.0f, 1.0f))
        val wLobe = amp * (-0.125f * sharpenStrength.coerceIn(0.0f, 1.0f))
        val rcpW = 1.0f / (1.0f + 4.0f * wLobe)
        return ((cL + wLobe * (nL + sL + eL + wL)) * rcpW).coerceIn(0.0f, 1.0f)
    }

    fun applyCinemaGradeCpu(gradeMode: String, rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val r0 = rIn.coerceIn(0.0f, 1.0f)
        val g0 = gIn.coerceIn(0.0f, 1.0f)
        val b0 = bIn.coerceIn(0.0f, 1.0f)
        val mode = resolveCinemaGradeUniform(gradeMode)
        if (mode < 0.5f) return floatArrayOf(r0, g0, b0)

        val luma = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0

        if (mode < 1.5f) {
            // SOL_CINEMA: Luminous bright filmic contrast + silky highlight roll-off (NEVER darker than native)
            val midPop = 0.075f * smoothstep(0.18f, 0.72f, luma) * (1.0f - luma)
            val shadowSafe = 0.020f * luma * (1.0f - luma) * (1.0f - luma)
            val targetL = (luma + midPop + shadowSafe).coerceIn(0.0f, 1.0f)
            val ratio = if (luma > 0.0005f) (targetL / luma).coerceIn(1.0f, 1.15f) else 1.0f
            val lr = (r0 * ratio).coerceIn(0.0f, 1.0f)
            val lg = (g0 * ratio).coerceIn(0.0f, 1.0f)
            val lb = (b0 * ratio).coerceIn(0.0f, 1.0f)
            val outL = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
            val hlSoft = 1.0f - 0.12f * smoothstep(0.84f, 1.0f, outL)
            val sat = 1.0f + 0.10f * hlSoft
            return floatArrayOf(
                (outL + (lr - outL) * sat).coerceIn(0.0f, 1.0f),
                (outL + (lg - outL) * sat).coerceIn(0.0f, 1.0f),
                (outL + (lb - outL) * sat).coerceIn(0.0f, 1.0f)
            )
        }

        if (mode < 2.5f) {
            // BLOCKBUSTER (RRR Gold & Teal): Luminous golden highlights + zero-darkening sapphire-teal shadows
            if (r0 <= 0.0001f && g0 <= 0.0001f && b0 <= 0.0001f) return floatArrayOf(0f, 0f, 0f)
            if (r0 >= 0.9999f && g0 >= 0.9999f && b0 >= 0.9999f) return floatArrayOf(1f, 1f, 1f)

            val midLift = 0.045f * smoothstep(0.12f, 0.70f, luma) * (1.0f - luma)
            val targetL = (luma + midLift).coerceIn(0.0f, 1.0f)
            val ratio = if (luma > 0.0005f) (targetL / luma).coerceIn(1.0f, 1.12f) else 1.0f
            var r = (r0 * ratio).coerceIn(0.0f, 1.0f)
            var g = (g0 * ratio).coerceIn(0.0f, 1.0f)
            var b = (b0 * ratio).coerceIn(0.0f, 1.0f)

            val curL = 0.2126f * r + 0.7152f * g + 0.0722f * b
            // Zero-luma-loss sapphire-teal shadow split (0.2126*(-0.022) + 0.7152*(0.003) + 0.0722*(0.035) == 0.0000)
            val shadowW = smoothstep(0.03f, 0.14f, curL) * (1.0f - smoothstep(0.14f, 0.52f, curL))
            r -= 0.022f * shadowW
            g += 0.003f * shadowW
            b += 0.035f * shadowW

            // Luminous RRR golden-amber highlight split
            val hiW = smoothstep(0.30f, 0.76f, curL) * (1.0f - smoothstep(0.88f, 0.995f, curL))
            r += 0.038f * hiW
            g += 0.008f * hiW
            b -= 0.034f * hiW

            r = r.coerceIn(0.0f, 1.0f)
            g = g.coerceIn(0.0f, 1.0f)
            b = b.coerceIn(0.0f, 1.0f)

            val outL = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val sat = 1.16f
            return floatArrayOf(
                (outL + (r - outL) * sat).coerceIn(0.0f, 1.0f),
                (outL + (g - outL) * sat).coerceIn(0.0f, 1.0f),
                (outL + (b - outL) * sat).coerceIn(0.0f, 1.0f)
            )
        }

        // ESPORTS CLARITY: Zero color tint + dark-corner readability lift + crisp midtone separation
        val shadowLift = 0.090f * luma * (1.0f - luma) * (1.0f - luma)
        val midLift = 0.035f * smoothstep(0.25f, 0.75f, luma) * (1.0f - luma)
        val targetL = (luma + shadowLift + midLift).coerceIn(0.0f, 1.0f)
        val ratio = if (luma > 0.0005f) (targetL / luma).coerceIn(1.0f, 1.18f) else 1.0f
        val r = (r0 * ratio).coerceIn(0.0f, 1.0f)
        val g = (g0 * ratio).coerceIn(0.0f, 1.0f)
        val b = (b0 * ratio).coerceIn(0.0f, 1.0f)
        val outL = 0.2126f * r + 0.7152f * g + 0.0722f * b
        return floatArrayOf(
            (outL + (r - outL) * 1.08f).coerceIn(0.0f, 1.0f),
            (outL + (g - outL) * 1.08f).coerceIn(0.0f, 1.0f),
            (outL + (b - outL) * 1.08f).coerceIn(0.0f, 1.0f)
        )
    }

    fun applyAmoledVivid2Cpu(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val r0 = rIn.coerceIn(0.0f, 1.0f)
        val g0 = gIn.coerceIn(0.0f, 1.0f)
        val b0 = bIn.coerceIn(0.0f, 1.0f)
        val vLuma = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
        val maxC = max(r0, max(g0, b0))
        val minC = min(r0, min(g0, b0))
        val curSat = maxC - minC
        val skinGuard = 1.0f - 0.22f * ((r0 - g0) * 1.4f).coerceIn(0.0f, 1.0f)
        val satBoost = 1.0f + (0.18f + 0.16f * (1.0f - curSat)) * skinGuard
        val glossL = (vLuma + 0.038f * vLuma * (1.0f - vLuma)).coerceIn(0.0f, 1.0f)
        return floatArrayOf(
            (glossL + (r0 - vLuma) * satBoost).coerceIn(0.0f, 1.0f),
            (glossL + (g0 - vLuma) * satBoost).coerceIn(0.0f, 1.0f),
            (glossL + (b0 - vLuma) * satBoost).coerceIn(0.0f, 1.0f)
        )
    }

    /**
     * Exact ITU-R BT.2087 (BT.709 -> BT.2020) + ITU-R BT.2100 / ARIB STD-B67 HLG OETF transform.
     */
    fun applySdrToHdr10HlgCpu(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val lr = srgbToLinearCpu(rIn)
        val lg = srgbToLinearCpu(gIn)
        val lb = srgbToLinearCpu(bIn)

        val r2020 = (0.6274 * lr + 0.3293 * lg + 0.0433 * lb).coerceIn(0.0, 1.0)
        val g2020 = (0.0691 * lr + 0.9195 * lg + 0.0114 * lb).coerceIn(0.0, 1.0)
        val b2020 = (0.0164 * lr + 0.0880 * lg + 0.8956 * lb).coerceIn(0.0, 1.0)

        return floatArrayOf(
            hlgOetfChannelCpu(r2020),
            hlgOetfChannelCpu(g2020),
            hlgOetfChannelCpu(b2020)
        )
    }

    private fun srgbToLinearCpu(c: Float): Double {
        val x = c.coerceIn(0.0f, 1.0f).toDouble()
        return if (x <= 0.0001) 0.0 else x.pow(2.2)
    }

    internal fun hlgOetfChannelCpu(linearE: Double): Float {
        val e = linearE.coerceIn(0.0, 1.0)
        val v = if (e <= (1.0 / 12.0)) {
            sqrt(3.0 * e)
        } else {
            HLG_A * ln(max(12.0 * e - HLG_B, 0.0001)) + HLG_C
        }
        return v.coerceIn(0.0, 1.0).toFloat()
    }

    private const val OES_VS_ES30 = """#version 300 es
        precision highp float;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        uniform vec2 uTexelStep;
        in vec4 aPosition;
        in vec4 aTexCoord;
        out vec2 vTexCoord;
        out vec2 vUvN;
        out vec2 vUvS;
        out vec2 vUvE;
        out vec2 vUvW;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vec2 uv = (uTexMatrix * aTexCoord).xy;
            vTexCoord = uv;
            vUvN = uv + vec2(0.0, uTexelStep.y);
            vUvS = uv - vec2(0.0, uTexelStep.y);
            vUvE = uv + vec2(uTexelStep.x, 0.0);
            vUvW = uv - vec2(uTexelStep.x, 0.0);
        }
    """

    private const val OES_FS_BODY_CORE = """
        uniform highp vec2 uTexelStep;
        uniform highp vec2 uTexSize;
        uniform mediump float uFastPassthrough;
        uniform mediump float uSpatialMode;
        uniform mediump float uBlurMode;
        uniform mediump float uShadowBoost;
        uniform mediump float uGradeMode;
        uniform mediump float uVivid;
        uniform highp vec3 uKelvinTint;
        uniform mediump float uSharpen;
        uniform mediump float uIsHdr10;

        highp float srgbToLinearCh(highp float c) {
            highp float x = clamp(c, 0.0, 1.0);
            return (x <= 0.0001) ? 0.0 : pow(x, 2.2);
        }

        highp float hlgOetfCh(highp float eIn) {
            highp float e = clamp(eIn, 0.0, 1.0);
            if (e <= 0.08333333) {
                return sqrt(3.0 * e);
            }
            return clamp(0.17883277 * log(max(12.0 * e - 0.28466892, 0.0001)) + 0.55991073, 0.0, 1.0);
        }

        highp vec3 convertBt709SdrToBt2020Hlg(highp vec3 sdrCol) {
            highp vec3 lin709 = vec3(
                srgbToLinearCh(sdrCol.r),
                srgbToLinearCh(sdrCol.g),
                srgbToLinearCh(sdrCol.b)
            );
            // Official ITU-R BT.2087 column-major matrix (each output row sums to exact 1.0000)
            highp mat3 m709To2020 = mat3(
                0.6274, 0.0691, 0.0164,
                0.3293, 0.9195, 0.0880,
                0.0433, 0.0114, 0.8956
            );
            highp vec3 lin2020 = clamp(m709To2020 * lin709, 0.0, 1.0);
            return vec3(
                hlgOetfCh(lin2020.r),
                hlgOetfCh(lin2020.g),
                hlgOetfCh(lin2020.b)
            );
        }

        highp vec3 applyCinemaGradeHighp(highp vec3 col, mediump float mode) {
            highp vec3 kLuma = vec3(0.2126, 0.7152, 0.0722);
            highp float luma = dot(col, kLuma);

            if (mode < 1.5) {
                // SOL_CINEMA (Bright Filmic): luminous midtones + silky highlight roll-off (never darker than native)
                highp float midPop = 0.075 * smoothstep(0.18, 0.72, luma) * (1.0 - luma);
                highp float shadowSafe = 0.020 * luma * (1.0 - luma) * (1.0 - luma);
                highp float targetL = clamp(luma + midPop + shadowSafe, 0.0, 1.0);
                highp float ratio = (luma > 0.0005) ? clamp(targetL / luma, 1.0, 1.15) : 1.0;
                highp vec3 lifted = clamp(col * ratio, 0.0, 1.0);
                highp float outL = dot(lifted, kLuma);
                highp float hlSoft = 1.0 - 0.12 * smoothstep(0.84, 1.0, outL);
                highp float sat = 1.0 + 0.10 * hlSoft;
                return clamp(vec3(outL) + (lifted - vec3(outL)) * sat, 0.0, 1.0);
            }

            if (mode < 2.5) {
                // RRR BLOCKBUSTER: luminous golden highlights + zero-luma-loss sapphire-teal shadows
                highp float midLift = 0.045 * smoothstep(0.12, 0.70, luma) * (1.0 - luma);
                highp float targetL = clamp(luma + midLift, 0.0, 1.0);
                highp float ratio = (luma > 0.0005) ? clamp(targetL / luma, 1.0, 1.12) : 1.0;
                highp vec3 c = clamp(col * ratio, 0.0, 1.0);
                highp float curL = dot(c, kLuma);

                highp float shadowW = smoothstep(0.03, 0.14, curL) * (1.0 - smoothstep(0.14, 0.52, curL));
                c += vec3(-0.022, 0.003, 0.035) * shadowW;

                highp float hiW = smoothstep(0.30, 0.76, curL) * (1.0 - smoothstep(0.88, 0.995, curL));
                c += vec3(0.038, 0.008, -0.034) * hiW;

                c = clamp(c, 0.0, 1.0);
                highp float outL = dot(c, kLuma);
                return clamp(vec3(outL) + (c - vec3(outL)) * 1.16, 0.0, 1.0);
            }

            // ESPORTS CLARITY: zero hue tint, +6% dark-corner enemy lift, crisp midtone separation
            highp float shadowLift = 0.090 * luma * (1.0 - luma) * (1.0 - luma);
            highp float midLift = 0.035 * smoothstep(0.25, 0.75, luma) * (1.0 - luma);
            highp float targetL = clamp(luma + shadowLift + midLift, 0.0, 1.0);
            highp float ratio = (luma > 0.0005) ? clamp(targetL / luma, 1.0, 1.18) : 1.0;
            highp vec3 c = clamp(col * ratio, 0.0, 1.0);
            highp float outL = dot(c, kLuma);
            return clamp(vec3(outL) + (c - vec3(outL)) * 1.08, 0.0, 1.0);
        }

        highp vec3 applyOrderedVisualFilters(highp vec3 baseCol, highp vec2 sampleUv) {
            highp vec3 col = baseCol;
            highp vec3 kLuma = vec3(0.2126, 0.7152, 0.0722);

            if (uSharpen > 0.01 || uShadowBoost > 0.5) {
                highp vec2 uvN = (uSpatialMode >= 1.5) ? (sampleUv + vec2(0.0, uTexelStep.y)) : vUvN;
                highp vec2 uvS = (uSpatialMode >= 1.5) ? (sampleUv - vec2(0.0, uTexelStep.y)) : vUvS;
                highp vec2 uvE = (uSpatialMode >= 1.5) ? (sampleUv + vec2(uTexelStep.x, 0.0)) : vUvE;
                highp vec2 uvW = (uSpatialMode >= 1.5) ? (sampleUv - vec2(uTexelStep.x, 0.0)) : vUvW;

                highp vec3 n = TEX_FETCH(sTexture, uvN).rgb;
                highp vec3 s = TEX_FETCH(sTexture, uvS).rgb;
                highp vec3 e = TEX_FETCH(sTexture, uvE).rgb;
                highp vec3 w = TEX_FETCH(sTexture, uvW).rgb;

                if (uSharpen > 0.01) {
                    // Phase-Locked Luminance-Only AMD FidelityFX CAS (zero color fringing, survives YT 4:2:0)
                    highp float cL = dot(col, kLuma);
                    highp float nL = dot(n, kLuma);
                    highp float sL = dot(s, kLuma);
                    highp float eL = dot(e, kLuma);
                    highp float wL = dot(w, kLuma);

                    highp float mn4 = min(min(nL, sL), min(eL, wL));
                    highp float mx4 = max(max(nL, sL), max(eL, wL));
                    highp float mn5 = min(mn4, cL);
                    highp float mx5 = max(mx4, cL);

                    highp float amp = sqrt(clamp(min(mn5, 1.0 - mx5) / max(mx5, 0.001), 0.0, 1.0));
                    highp float wLobe = amp * (-0.125 * clamp(uSharpen, 0.0, 1.0));
                    highp float rcpW = 1.0 / (1.0 + 4.0 * wLobe);
                    highp float sharpL = clamp((cL + wLobe * (nL + sL + eL + wL)) * rcpW, 0.0, 1.0);
                    col = clamp(col + vec3(sharpL - cL), 0.0, 1.0);
                }

                if (uShadowBoost > 0.5) {
                    highp vec3 avg = 0.25 * (n + s + e + w);
                    highp float ambLuma = dot(0.5 * (col + avg), kLuma);
                    highp float darkMask = 1.0 - smoothstep(0.08, 0.44, ambLuma);
                    col = clamp(col + (0.24 * darkMask) * col * (1.0 - col) * (1.0 - col), 0.0, 1.0);
                }
            }

            if (uGradeMode > 0.5) {
                col = applyCinemaGradeHighp(col, uGradeMode);
            }

            if (uVivid > 0.5) {
                // AMOLED Vivid 2.0: Samsung S24/S25/S26 Ultra Vivid display pop + glass clarity
                highp float vLuma = dot(col, kLuma);
                highp float maxC = max(col.r, max(col.g, col.b));
                highp float minC = min(col.r, min(col.g, col.b));
                highp float curSat = maxC - minC;
                highp float skinGuard = 1.0 - 0.22 * clamp((col.r - col.g) * 1.4, 0.0, 1.0);
                highp float satBoost = 1.0 + (0.18 + 0.16 * (1.0 - curSat)) * skinGuard;
                highp float glossL = clamp(vLuma + 0.038 * vLuma * (1.0 - vLuma), 0.0, 1.0);
                col = clamp(vec3(glossL) + (col - vec3(vLuma)) * satBoost, 0.0, 1.0);
            }

            col = clamp(col * uKelvinTint, 0.0, 1.0);
            return col;
        }

        highp vec3 sampleGameSpatial(highp vec2 uv, out highp vec2 sampleUv) {
            sampleUv = uv;
            if (uBlurMode > 0.5) {
                // Single-pass 5-tap rotated Kawase blur (-44.4% texture reads vs 9-tap, 0 B extra VRAM)
                highp vec2 dA = uTexelStep * vec2(5.0, 2.5);
                highp vec2 dB = uTexelStep * vec2(-2.5, 5.0);
                highp vec3 acc = TEX_FETCH(sTexture, uv).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv + dA).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv - dA).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv + dB).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv - dB).rgb * 0.20;
                return acc * 0.58;
            }

            if (uSpatialMode < 0.5) {
                return TEX_FETCH(sTexture, uv).rgb;
            }

            if (uSpatialMode < 1.5) {
                // 4-Tap Rotated Grid Supersampling (RGSS) anti-aliased downscaler (zero shimmer, lowers HEVC QP)
                highp vec2 o1 = uTexelStep * vec2(0.375, 0.125);
                highp vec2 o2 = uTexelStep * vec2(-0.125, 0.375);
                highp vec3 acc = TEX_FETCH(sTexture, uv + o1).rgb;
                acc += TEX_FETCH(sTexture, uv - o1).rgb;
                acc += TEX_FETCH(sTexture, uv + o2).rgb;
                acc += TEX_FETCH(sTexture, uv - o2).rgb;
                return acc * 0.25;
            }

            // Clean upscalers (precomputed uTexSize eliminates ~221M vec2 divisions/sec at 1440p60)
            highp vec2 coord = uv * uTexSize - 0.5;
            highp vec2 f = fract(coord);
            highp vec2 sf = f * f * (3.0 - 2.0 * f);
            highp vec2 smoothUv = (floor(coord) + sf + 0.5) * uTexelStep;
            sampleUv = smoothUv;

            if (uSpatialMode < 2.5) {
                highp vec3 c = TEX_FETCH(sTexture, smoothUv).rgb;
                highp vec3 n = TEX_FETCH(sTexture, smoothUv + vec2(0.0, uTexelStep.y * 0.65)).rgb;
                highp vec3 s = TEX_FETCH(sTexture, smoothUv - vec2(0.0, uTexelStep.y * 0.65)).rgb;
                highp vec3 e = TEX_FETCH(sTexture, smoothUv + vec2(uTexelStep.x * 0.65, 0.0)).rgb;
                highp vec3 w = TEX_FETCH(sTexture, smoothUv - vec2(uTexelStep.x * 0.65, 0.0)).rgb;
                highp vec3 minB = min(c, min(min(n, s), min(e, w)));
                highp vec3 maxB = max(c, max(max(n, s), max(e, w)));
                return clamp(c * 1.16 - 0.04 * (n + s + e + w), minB, maxB);
            }

            highp vec2 tmuDiag = uTexelStep * 1.2071;
            highp vec3 c0 = TEX_FETCH(sTexture, smoothUv).rgb;
            highp vec3 d1 = TEX_FETCH(sTexture, smoothUv + tmuDiag).rgb;
            highp vec3 d2 = TEX_FETCH(sTexture, smoothUv - tmuDiag).rgb;
            highp vec3 d3 = TEX_FETCH(sTexture, smoothUv + vec2(tmuDiag.x, -tmuDiag.y)).rgb;
            highp vec3 d4 = TEX_FETCH(sTexture, smoothUv + vec2(-tmuDiag.x, tmuDiag.y)).rgb;
            highp vec3 lo = min(c0, min(min(d1, d2), min(d3, d4)));
            highp vec3 hi = max(c0, max(max(d1, d2), max(d3, d4)));
            highp vec3 recon = c0 * 1.32 - 0.08 * (d1 + d2 + d3 + d4);
            return clamp(recon, lo, hi);
        }
    """

    private val OES_FS_ES30 = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        in highp vec2 vTexCoord;
        in highp vec2 vUvN;
        in highp vec2 vUvS;
        in highp vec2 vUvE;
        in highp vec2 vUvW;
        uniform samplerExternalOES sTexture;
        out highp vec4 fragColor;
        ${OES_FS_BODY_CORE.replace("TEX_FETCH", "texture")}
        void main() {
            if (uFastPassthrough > 0.5) {
                fragColor = vec4(texture(sTexture, vTexCoord).rgb, 1.0);
                return;
            }
            highp vec2 sampleUv;
            highp vec3 col = sampleGameSpatial(vTexCoord, sampleUv);
            if (uBlurMode < 0.5) {
                col = applyOrderedVisualFilters(col, sampleUv);
            }
            if (uIsHdr10 > 0.5) {
                col = convertBt709SdrToBt2020Hlg(col);
            }
            fragColor = vec4(col, 1.0);
        }
    """

    private const val OES_VS_ES20 = """
        precision highp float;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        uniform vec2 uTexelStep;
        attribute vec4 aPosition;
        attribute vec4 aTexCoord;
        varying vec2 vTexCoord;
        varying vec2 vUvN;
        varying vec2 vUvS;
        varying vec2 vUvE;
        varying vec2 vUvW;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vec2 uv = (uTexMatrix * aTexCoord).xy;
            vTexCoord = uv;
            vUvN = uv + vec2(0.0, uTexelStep.y);
            vUvS = uv - vec2(0.0, uTexelStep.y);
            vUvE = uv + vec2(uTexelStep.x, 0.0);
            vUvW = uv - vec2(uTexelStep.x, 0.0);
        }
    """

    private val OES_FS_ES20 = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying highp vec2 vTexCoord;
        varying highp vec2 vUvN;
        varying highp vec2 vUvS;
        varying highp vec2 vUvE;
        varying highp vec2 vUvW;
        uniform samplerExternalOES sTexture;
        ${OES_FS_BODY_CORE.replace("TEX_FETCH", "texture2D")}
        void main() {
            if (uFastPassthrough > 0.5) {
                gl_FragColor = vec4(texture2D(sTexture, vTexCoord).rgb, 1.0);
                return;
            }
            highp vec2 sampleUv;
            highp vec3 col = sampleGameSpatial(vTexCoord, sampleUv);
            if (uBlurMode < 0.5) {
                col = applyOrderedVisualFilters(col, sampleUv);
            }
            if (uIsHdr10 > 0.5) {
                col = convertBt709SdrToBt2020Hlg(col);
            }
            gl_FragColor = vec4(col, 1.0);
        }
    """

    private const val RGBA_VS = """
        uniform mat4 uMVPMatrix;
        attribute vec4 aPosition;
        attribute vec4 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vTexCoord = aTexCoord.xy;
        }
    """

    private const val RGBA_FS = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D sRgbaTex;
        void main() {
            gl_FragColor = texture2D(sRgbaTex, vTexCoord);
        }
    """

    fun buildOesPipelineProgram(allowEs30Shader: Boolean): OesHandles {
        var prog = 0
        if (allowEs30Shader) {
            prog = tryLinkProgram(OES_VS_ES30, OES_FS_ES30)
        }
        if (prog == 0) {
            prog = tryLinkProgram(OES_VS_ES20, OES_FS_ES20)
        }
        if (prog == 0) {
            throw IllegalStateException("Failed to compile OpenGL OES video shader")
        }
        return OesHandles(
            programId = prog,
            aPosLoc = GLES20.glGetAttribLocation(prog, "aPosition"),
            aTexLoc = GLES20.glGetAttribLocation(prog, "aTexCoord"),
            uMvpLoc = GLES20.glGetUniformLocation(prog, "uMVPMatrix"),
            uTexMatLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix"),
            uTexSamplerLoc = GLES20.glGetUniformLocation(prog, "sTexture"),
            uTexelStepLoc = GLES20.glGetUniformLocation(prog, "uTexelStep"),
            uTexSizeLoc = GLES20.glGetUniformLocation(prog, "uTexSize"),
            uFastPassthroughLoc = GLES20.glGetUniformLocation(prog, "uFastPassthrough"),
            uSpatialModeLoc = GLES20.glGetUniformLocation(prog, "uSpatialMode"),
            uBlurModeLoc = GLES20.glGetUniformLocation(prog, "uBlurMode"),
            uShadowBoostLoc = GLES20.glGetUniformLocation(prog, "uShadowBoost"),
            uGradeModeLoc = GLES20.glGetUniformLocation(prog, "uGradeMode"),
            uVividLoc = GLES20.glGetUniformLocation(prog, "uVivid"),
            uKelvinTintLoc = GLES20.glGetUniformLocation(prog, "uKelvinTint"),
            uSharpenLoc = GLES20.glGetUniformLocation(prog, "uSharpen"),
            uIsHdr10Loc = GLES20.glGetUniformLocation(prog, "uIsHdr10")
        )
    }

    fun buildRgba2dProgram(): Rgba2dHandles {
        val prog = tryLinkProgram(RGBA_VS, RGBA_FS)
        if (prog == 0) {
            throw IllegalStateException("Failed to compile OpenGL RGBA overlay shader")
        }
        return Rgba2dHandles(
            programId = prog,
            aPosLoc = GLES20.glGetAttribLocation(prog, "aPosition"),
            aTexLoc = GLES20.glGetAttribLocation(prog, "aTexCoord"),
            uMvpLoc = GLES20.glGetUniformLocation(prog, "uMVPMatrix"),
            uSamplerLoc = GLES20.glGetUniformLocation(prog, "sRgbaTex")
        )
    }

    private fun tryLinkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileChecked(GLES20.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileChecked(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileChecked(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    fun uploadBitmapTexture2d(bitmap: Bitmap, nearestFilter: Boolean = false): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0
        val filter = if (nearestFilter) GLES20.GL_NEAREST else GLES20.GL_LINEAR
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        return texId
    }

    fun updateBitmapTexture2d(texId: Int, bitmap: Bitmap) {
        if (texId == 0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
    }

    fun deleteTexture2d(texId: Int) {
        if (texId != 0) {
            try { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) } catch (_: Exception) {}
        }
    }

    fun createFloatBuffer(coords: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(coords)
                position(0)
            }
}

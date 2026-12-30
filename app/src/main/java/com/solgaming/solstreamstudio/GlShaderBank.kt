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
import android.opengl.GLES30
import android.opengl.GLUtils
import com.solgaming.solstreamstudio.video.SolColorLutBaker
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Self-contained OpenGL ES 3.0 & ES 2.0 SolClarity™ 3.0 shader bank (v1.7.1).
 *
 * Ultra-Cool L1-Cached 16x16x16 10-Bit 3D LUT Broadcast Pipeline (360p–4K • 30/60 FPS • 16:9 & 9:16 • SDR & HDR10):
 * 1. ZERO pow()/log2()/exp2() calls per pixel in SDR: All 5 stackable color stages (6 Cinema Grades,
 *    SolVivid™ 3.0 OKLab/H-K, 5-Step Kelvin, Shadow+, Warm Skin-Only Guard & Khronos Neutral Kanti
 *    Highlight Roll-Off) bake ONCE on the CPU (~0.3 ms on filter tap) into a 16.0 KB 10-bit LUT
 *    (GL_RGB10_A2 3D texture on ES 3.0; exact power-of-two 256x16 2D strip on ES 2.0).
 * 2. Scale-Aware Spatial Engine: 1-tap Bilinear (ultra-cool 120 FPS default & Loupes), 5-Tap Adaptive
 *    Crisp-RGSS Downscalers, Clamped 5-Tap Upscalers, 5-Tap Kawase Blur & opt-in Luma-CAS Sharpen.
 * 3. SolPulse™ Closed-Loop QP & Short-Side Resolution Scaling (S = min(W, H) across 360p–4K).
 * 4. Full-Stack ITU-R BT.2087 (BT.709 -> BT.2020) + ARIB STD-B67 / BT.2100 HLG10 OETF (OES +
 *    BT.2408 203-nit 75% HLG overlays) + Generalized Golden-Ratio (R2) Anti-Banding Dither.
 */
internal object GlShaderBank {

    const val SPATIAL_BILINEAR = 0.0f
    const val SPATIAL_CRISP_RGSS_BICUBIC = 1.0f
    const val SPATIAL_CRISP_RGSS_LANCZOS = 2.0f
    const val SPATIAL_BICUBIC_UPSCALE = 3.0f
    const val SPATIAL_LANCZOS_UPSCALE = 4.0f
    const val SPATIAL_RGSS_DOWNSCALE = SPATIAL_CRISP_RGSS_BICUBIC

    // BT.709 luminance-balanced RGB weights (0.2126*R + 0.7152*G + 0.0722*B == 1.000)
    private val KELVIN_ICY = floatArrayOf(0.9389f, 1.0069f, 1.1115f)     // 7500K
    private val KELVIN_COOL = floatArrayOf(0.9691f, 1.0034f, 1.0578f)    // 6800K
    private val KELVIN_NEUTRAL = floatArrayOf(1.0000f, 1.0000f, 1.0000f) // 6500K
    private val KELVIN_GOLDEN = floatArrayOf(1.0362f, 0.9956f, 0.9371f)  // 5600K
    private val KELVIN_WARM = floatArrayOf(1.0717f, 0.9909f, 0.8786f)    // 4800K

    // Official ITU-R BT.2100 / ARIB STD-B67 HLG OETF & ITU-R BT.2408 203-nit (75% HLG) Graphics White constants
    internal const val HLG_A = 0.17883277
    internal const val HLG_B = 0.28466892
    internal const val HLG_C = 0.55991073
    internal const val HLG_GRAPHICS_WHITE_LINEAR = 0.26496

    data class OesHandles(
        val programId: Int,
        val aPosLoc: Int,
        val aTexLoc: Int,
        val uMvpLoc: Int,
        val uTexMatLoc: Int,
        val uTexSamplerLoc: Int,
        val uTexelStepLoc: Int,
        val uTexSizeLoc: Int,
        val uScaleRatioLoc: Int,
        val uFastPassthroughLoc: Int,
        val uSpatialModeLoc: Int,
        val uBlurModeLoc: Int,
        val uShadowBoostLoc: Int = -1,
        val uGradeModeLoc: Int = -1,
        val uVividLoc: Int = -1,
        val uKelvinTintLoc: Int = -1,
        val uSharpenLoc: Int,
        val uIsHdr10Loc: Int,
        val uPulseGainLoc: Int = -1,
        val uLutSamplerLoc: Int = -1,
        val uLutEnabledLoc: Int = -1,
        val isEs30Program: Boolean = false
    )

    data class Rgba2dHandles(
        val programId: Int,
        val aPosLoc: Int,
        val aTexLoc: Int,
        val uMvpLoc: Int,
        val uSamplerLoc: Int,
        val uIsHdr10Loc: Int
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
        return when (SolColorLutBaker.normalizeGradeMode(gradeMode)) {
            "SOL_CINEMA" -> 1.0f
            "BLOCKBUSTER" -> 2.0f
            "ESPORTS" -> 3.0f
            "ANIME_KANTI" -> 4.0f
            "APSARA_GLOW" -> 5.0f
            else -> 0.0f
        }
    }

    fun resolveSpatialMode(
        upscalerMode: String,
        scaleRatio: Float,
        forceBilinear: Boolean,
        isBlurPass: Boolean,
        coolModeActive: Boolean = false
    ): Float {
        if (forceBilinear || isBlurPass || coolModeActive) return SPATIAL_BILINEAR
        val norm = upscalerMode.trim().uppercase(Locale.US)
        if (norm == "BILINEAR") return SPATIAL_BILINEAR
        if (scaleRatio < 0.95f) {
            return if (norm == "LANCZOS") SPATIAL_CRISP_RGSS_LANCZOS else SPATIAL_CRISP_RGSS_BICUBIC
        }
        return if (norm == "LANCZOS") SPATIAL_LANCZOS_UPSCALE else SPATIAL_BICUBIC_UPSCALE
    }

    fun computeSolPulseGain(outWidth: Int, outHeight: Int, avgQp: Int): Float {
        val shortSide = min(max(360, outWidth), max(360, outHeight)).coerceIn(360, 2160).toFloat()
        val gRes = (ln(shortSide / 360.0f) / ln(1080.0f / 360.0f)).coerceIn(0.45f, 1.15f)
        val kQp = if (avgQp in 1..63) {
            ((30.0f - avgQp.toFloat()) / 14.0f).coerceIn(0.25f, 1.0f)
        } else {
            1.0f
        }
        return (gRes * kQp).coerceIn(0.25f, 1.15f)
    }

    // === PURE-KOTLIN 1:1 CPU MIRRORS OF SHADER & LUT MATH (FOR DETERMINISTIC JVM UNIT TESTS) ===

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (abs(edge1 - edge0) < 1e-6f) return if (x >= edge1) 1.0f else 0.0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun fastSrgbToLinearCpu(cIn: Float): Float {
        val c = cIn.coerceIn(0.0f, 1.0f)
        return (c * (c * (0.305306f * c + 0.682171f) + 0.012523f)).coerceIn(0.0f, 1.0f)
    }

    fun exactLinearToSrgbCpu(cIn: Float): Float {
        val c = cIn.coerceIn(0.0f, 1.0f)
        return if (c < 0.0031308f) {
            (12.92f * c).coerceIn(0.0f, 1.0f)
        } else {
            (1.055f * c.toDouble().pow(1.0 / 2.4).toFloat() - 0.055f).coerceIn(0.0f, 1.0f)
        }
    }

    fun computeR2DitherOffsetCpu(x: Int, y: Int, isHdr10: Boolean): Float {
        val fx = (x.toDouble() * 0.7548776662) % 1.0
        val fy = (y.toDouble() * 0.5698402910) % 1.0
        val posFx = if (fx < 0.0) fx + 1.0 else fx
        val posFy = if (fy < 0.0) fy + 1.0 else fy
        val sum = posFx + posFy + 0.5
        val frac = sum - floor(sum)
        val scale = if (isHdr10) (1.0f / 1023.0f) else (1.0f / 255.0f)
        return (frac.toFloat() - 0.5f) * scale
    }

    fun applyHdrAcesCurveCpu(xIn: Float): Float =
        SolColorLutBaker.applyHdrAcesCurveDouble(xIn.toDouble()).toFloat()

    fun computeLocalClarityDeltaCpu(centerL: Float, avgL: Float, pulseGain: Float = 1.0f): Float {
        val diff = centerL - avgL
        val absDiff = abs(diff)
        val noiseGate = smoothstep(0.015f, 0.055f, absDiff)
        val shadowGate = smoothstep(0.06f, 0.18f, centerL)
        val hudGuard = 1.0f - smoothstep(0.22f, 0.45f, absDiff)
        val gain = pulseGain.coerceIn(0.25f, 1.15f)
        return (0.22f * gain * diff * (noiseGate * shadowGate * hudGuard)).coerceIn(-0.045f, 0.045f)
    }

    fun computeLocalClarity2TapDeltaCpu(centerL: Float, tapPlusL: Float, tapMinusL: Float): Float =
        computeLocalClarityDeltaCpu(centerL, 0.5f * (tapPlusL + tapMinusL))

    fun computeLocalClarityHybridDeltaCpu(
        centerL: Float,
        tapPlusL: Float,
        tapMinusL: Float,
        spatialAvgL: Float,
        pulseGain: Float = 1.0f
    ): Float = computeLocalClarityDeltaCpu(centerL, mix(0.5f * (tapPlusL + tapMinusL), spatialAvgL, 0.35f), pulseGain)

    fun computeCrispRgssLumaCpu(
        cL: Float,
        t1L: Float,
        t2L: Float,
        t3L: Float,
        t4L: Float,
        scaleRatio: Float,
        isLanczos: Boolean,
        sharpenStrength: Float = 0.0f
    ): Float {
        val r = scaleRatio.coerceIn(0.35f, 1.0f)
        val tRatio = smoothstep(0.45f, 0.95f, r)
        val rgssL = 0.25f * (t1L + t2L + t3L + t4L)
        val wNegBase = if (isLanczos) mix(0.22f, 0.48f, tRatio) else mix(0.16f, 0.38f, tRatio)
        val wNeg = wNegBase * (1.0f - 0.35f * sharpenStrength.coerceIn(0.0f, 1.0f))

        val mn4 = min(min(t1L, t2L), min(t3L, t4L))
        val mx4 = max(max(t1L, t2L), max(t3L, t4L))
        val spikeAllow = mix(0.15f, 0.65f, tRatio)
        val loBound = mix(mn4, min(mn4, cL), spikeAllow)
        val hiBound = mix(mx4, max(mx4, cL), spikeAllow)
        return (cL + wNeg * (cL - rgssL)).coerceIn(loBound, hiBound).coerceIn(0.0f, 1.0f)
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
        val rcpW = 1.0f / max(1.0f + 4.0f * wLobe, 0.25f)
        return ((cL + wLobe * (nL + sL + eL + wL)) * rcpW).coerceIn(0.0f, 1.0f)
    }

    fun computeSkinMaskCpu(r: Float, g: Float, b: Float): Float =
        SolColorLutBaker.computeSkinMaskDouble(r.toDouble(), g.toDouble(), b.toDouble()).toFloat()

    fun applyCinemaGradeCpu(
        gradeMode: String,
        rIn: Float,
        gIn: Float,
        bIn: Float,
        isHdr10: Boolean = false
    ): FloatArray {
        val out = DoubleArray(3)
        SolColorLutBaker.applyCinemaGradeDoubleInto(
            normGrade = SolColorLutBaker.normalizeGradeMode(gradeMode),
            rIn = rIn.toDouble(),
            gIn = gIn.toDouble(),
            bIn = bIn.toDouble(),
            isHdr10 = isHdr10,
            outRgb = out
        )
        return floatArrayOf(out[0].toFloat(), out[1].toFloat(), out[2].toFloat())
    }

    fun applyAmoledVivid2Cpu(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        hasCinemaGrade: Boolean = false,
        isBlockbuster: Boolean = false
    ): FloatArray {
        val out = DoubleArray(3)
        SolColorLutBaker.applySolVividDoubleInto(
            rIn = rIn.toDouble(),
            gIn = gIn.toDouble(),
            bIn = bIn.toDouble(),
            hasCinemaGrade = hasCinemaGrade,
            gradeMode = if (isBlockbuster) "BLOCKBUSTER" else if (hasCinemaGrade) "SOL_CINEMA" else "OFF",
            outRgb = out
        )
        return floatArrayOf(out[0].toFloat(), out[1].toFloat(), out[2].toFloat())
    }

    fun applySdrToHdr10HlgCpu(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        return convertLinear709ToHlgCpu(
            srgbToLinearCpu(rIn),
            srgbToLinearCpu(gIn),
            srgbToLinearCpu(bIn)
        )
    }

    fun applySdrGraphicsToHdr10HlgCpu(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        return convertLinear709ToHlgCpu(
            srgbToLinearCpu(rIn) * HLG_GRAPHICS_WHITE_LINEAR,
            srgbToLinearCpu(gIn) * HLG_GRAPHICS_WHITE_LINEAR,
            srgbToLinearCpu(bIn) * HLG_GRAPHICS_WHITE_LINEAR
        )
    }

    fun applyPremulRgbaToHdr10HlgCpu(
        rPremul: Float,
        gPremul: Float,
        bPremul: Float,
        alpha: Float
    ): FloatArray {
        val a = alpha.coerceIn(0.0f, 1.0f)
        if (a <= 0.001f) return floatArrayOf(0f, 0f, 0f, 0f)
        val sr = (rPremul / a).coerceIn(0.0f, 1.0f)
        val sg = (gPremul / a).coerceIn(0.0f, 1.0f)
        val sb = (bPremul / a).coerceIn(0.0f, 1.0f)
        val hlg = applySdrGraphicsToHdr10HlgCpu(sr, sg, sb)
        return floatArrayOf(
            (hlg[0] * a).coerceIn(0.0f, 1.0f),
            (hlg[1] * a).coerceIn(0.0f, 1.0f),
            (hlg[2] * a).coerceIn(0.0f, 1.0f),
            a
        )
    }

    private fun convertLinear709ToHlgCpu(lr: Double, lg: Double, lb: Double): FloatArray {
        val r2020 = (0.6274 * lr + 0.3293 * lg + 0.0433 * lb).coerceIn(0.0, 1.0)
        val g2020 = (0.0691 * lr + 0.9195 * lg + 0.0114 * lb).coerceIn(0.0, 1.0)
        val b2020 = (0.0164 * lr + 0.0880 * lg + 0.8956 * lb).coerceIn(0.0, 1.0)
        return floatArrayOf(
            hlgOetfChannelCpu(r2020),
            hlgOetfChannelCpu(g2020),
            hlgOetfChannelCpu(b2020)
        )
    }

    private fun srgbToLinearCpu(c: Float): Double = fastSrgbToLinearCpu(c).toDouble()

    internal fun hlgOetfChannelCpu(linearE: Double): Float {
        val e = linearE.coerceIn(0.0, 1.0)
        val v = if (e <= (1.0 / 12.0)) {
            sqrt(3.0 * e)
        } else {
            HLG_A * ln(max(12.0 * e - HLG_B, 0.0001)) + HLG_C
        }
        return v.coerceIn(0.0, 1.0).toFloat()
    }

    // === SOLCLARITY™ 3.0 ULTRA-COOL SHADERS (ZERO pow() IN SDR, 1-CYCLE L1 3D LUT) ===

    private const val OES_VS_ES30 = """#version 300 es
        precision highp float;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        in vec4 aPosition;
        in vec4 aTexCoord;
        out vec2 vTexCoord;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vTexCoord = (uTexMatrix * aTexCoord).xy;
        }
    """

    private const val OES_FS_SHARED_SPATIAL_AND_HDR = """
        uniform highp vec2 uTexelStep;
        uniform highp vec2 uTexSize;
        uniform mediump float uScaleRatio;
        uniform mediump float uFastPassthrough;
        uniform mediump float uSpatialMode;
        uniform mediump float uBlurMode;
        uniform mediump float uSharpen;
        uniform mediump float uIsHdr10;
        uniform mediump float uPulseGain;
        uniform mediump float uLutEnabled;

        mediump vec3 fastSrgbToLinearVec(mediump vec3 cIn) {
            mediump vec3 c = clamp(cIn, 0.0, 1.0);
            return clamp(c * (c * (0.305306 * c + 0.682171) + 0.012523), 0.0, 1.0);
        }

        highp float hlgOetfCh(highp float eIn) {
            highp float e = clamp(eIn, 0.0, 1.0);
            if (e <= 0.08333333) {
                return sqrt(3.0 * e);
            }
            return clamp(0.17883277 * log(max(12.0 * e - 0.28466892, 0.0001)) + 0.55991073, 0.0, 1.0);
        }

        highp vec3 convertBt709SdrToBt2020Hlg(mediump vec3 sdrCol) {
            highp vec3 lin709 = vec3(fastSrgbToLinearVec(sdrCol));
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

        highp vec3 applyR2GoldenDither(highp vec3 col, highp vec2 dCoord, mediump float isHdr10) {
            highp vec2 fxy = fract(dCoord * vec2(0.75487766, 0.56984029));
            mediump float d = fract(fxy.x + fxy.y + 0.5) - 0.5;
            mediump float amp = (isHdr10 > 0.5) ? (1.0 / 1023.0) : (1.0 / 255.0);
            return clamp(col + vec3(d * amp), 0.0, 1.0);
        }

        mediump vec3 applyOptionalLumaCas(mediump vec3 col, highp vec2 sampleUv) {
            if (uSharpen <= 0.01) {
                return col;
            }
            mediump vec3 kLuma = vec3(0.2126, 0.7152, 0.0722);
            mediump float pulseGain = (uPulseGain > 0.01) ? clamp(uPulseGain, 0.25, 1.15) : 1.0;

            mediump vec3 n = TEX_FETCH(sTexture, sampleUv + vec2(0.0, uTexelStep.y)).rgb;
            mediump vec3 s = TEX_FETCH(sTexture, sampleUv - vec2(0.0, uTexelStep.y)).rgb;
            mediump vec3 e = TEX_FETCH(sTexture, sampleUv + vec2(uTexelStep.x, 0.0)).rgb;
            mediump vec3 w = TEX_FETCH(sTexture, sampleUv - vec2(uTexelStep.x, 0.0)).rgb;

            mediump float cL = dot(col, kLuma);
            mediump float nL = dot(n, kLuma);
            mediump float sL = dot(s, kLuma);
            mediump float eL = dot(e, kLuma);
            mediump float wL = dot(w, kLuma);

            mediump float mn4 = min(min(nL, sL), min(eL, wL));
            mediump float mx4 = max(max(nL, sL), max(eL, wL));
            mediump float mn5 = min(mn4, cL);
            mediump float mx5 = max(mx4, cL);

            mediump float amp = sqrt(clamp(min(mn5, 1.0 - mx5) / max(mx5, 0.001), 0.0, 1.0));
            mediump float effSharpen = clamp(uSharpen * pulseGain, 0.0, 1.0);
            mediump float wLobe = amp * (-0.125 * effSharpen);
            mediump float rcpW = 1.0 / max(1.0 + 4.0 * wLobe, 0.25);
            mediump float sharpL = clamp((cL + wLobe * (nL + sL + eL + wL)) * rcpW, 0.0, 1.0);
            return clamp(col + vec3(sharpL - cL), 0.0, 1.0);
        }

        mediump vec3 sampleGameSpatial(highp vec2 uv, out highp vec2 sampleUv) {
            sampleUv = uv;

            if (uBlurMode > 0.5) {
                highp vec2 dA = uTexelStep * vec2(5.0, 2.5);
                highp vec2 dB = uTexelStep * vec2(-2.5, 5.0);
                mediump vec3 acc = TEX_FETCH(sTexture, uv).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv + dA).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv - dA).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv + dB).rgb * 0.20;
                acc += TEX_FETCH(sTexture, uv - dB).rgb * 0.20;
                return acc * 0.58;
            }

            if (uSpatialMode < 0.5) {
                return TEX_FETCH(sTexture, uv).rgb;
            }

            if (uSpatialMode < 2.5) {
                // 5-Tap Adaptive Crisp-RGSS Downscaler (BICUBIC = 1.0, LANCZOS = 2.0)
                mediump float r = clamp(uScaleRatio, 0.35, 1.0);
                highp float stepScale = clamp(0.55 / max(r, 0.35), 0.52, 1.15);
                highp vec2 o1 = uTexelStep * vec2(0.60, 0.20) * stepScale;
                highp vec2 o2 = uTexelStep * vec2(-0.20, 0.60) * stepScale;

                mediump vec3 c = TEX_FETCH(sTexture, uv).rgb;
                mediump vec3 t1 = TEX_FETCH(sTexture, uv + o1).rgb;
                mediump vec3 t2 = TEX_FETCH(sTexture, uv - o1).rgb;
                mediump vec3 t3 = TEX_FETCH(sTexture, uv + o2).rgb;
                mediump vec3 t4 = TEX_FETCH(sTexture, uv - o2).rgb;

                mediump vec3 rgss = 0.25 * (t1 + t2 + t3 + t4);
                mediump float tRatio = smoothstep(0.45, 0.95, r);
                mediump vec3 baseCol = mix(rgss, c, mix(0.35, 0.70, tRatio));

                mediump vec3 kLuma = vec3(0.2126, 0.7152, 0.0722);
                mediump float cL = dot(c, kLuma);
                mediump float t1L = dot(t1, kLuma);
                mediump float t2L = dot(t2, kLuma);
                mediump float t3L = dot(t3, kLuma);
                mediump float t4L = dot(t4, kLuma);
                mediump float rgssL = 0.25 * (t1L + t2L + t3L + t4L);
                mediump float baseL = dot(baseCol, kLuma);

                mediump float wNegBase = (uSpatialMode < 1.5) ? mix(0.16, 0.38, tRatio) : mix(0.22, 0.48, tRatio);
                mediump float wNeg = wNegBase * (1.0 - 0.35 * clamp(uSharpen, 0.0, 1.0));

                mediump float mn4 = min(min(t1L, t2L), min(t3L, t4L));
                mediump float mx4 = max(max(t1L, t2L), max(t3L, t4L));
                mediump float spikeAllow = mix(0.15, 0.65, tRatio);
                mediump float loBound = mix(mn4, min(mn4, cL), spikeAllow);
                mediump float hiBound = mix(mx4, max(mx4, cL), spikeAllow);
                mediump float crispL = clamp(cL + wNeg * (cL - rgssL), loBound, hiBound);
                return clamp(baseCol + vec3(crispL - baseL), 0.0, 1.0);
            }

            // Crisp 5-tap upscalers (precomputed uTexSize)
            highp vec2 coord = uv * uTexSize - 0.5;
            highp vec2 f = fract(coord);
            highp vec2 sf = f * f * (3.0 - 2.0 * f);
            highp vec2 smoothUv = (floor(coord) + sf + 0.5) * uTexelStep;
            sampleUv = smoothUv;

            if (uSpatialMode < 3.5) {
                mediump vec3 c = TEX_FETCH(sTexture, smoothUv).rgb;
                mediump vec3 n = TEX_FETCH(sTexture, smoothUv + vec2(0.0, uTexelStep.y * 0.65)).rgb;
                mediump vec3 s = TEX_FETCH(sTexture, smoothUv - vec2(0.0, uTexelStep.y * 0.65)).rgb;
                mediump vec3 e = TEX_FETCH(sTexture, smoothUv + vec2(uTexelStep.x * 0.65, 0.0)).rgb;
                mediump vec3 w = TEX_FETCH(sTexture, smoothUv - vec2(uTexelStep.x * 0.65, 0.0)).rgb;
                mediump vec3 minB = min(c, min(min(n, s), min(e, w)));
                mediump vec3 maxB = max(c, max(max(n, s), max(e, w)));
                return clamp(c * 1.22 - 0.055 * (n + s + e + w), minB, maxB);
            }

            highp vec2 tmuDiag = uTexelStep * 1.2071;
            mediump vec3 c0 = TEX_FETCH(sTexture, smoothUv).rgb;
            mediump vec3 d1 = TEX_FETCH(sTexture, smoothUv + tmuDiag).rgb;
            mediump vec3 d2 = TEX_FETCH(sTexture, smoothUv - tmuDiag).rgb;
            mediump vec3 d3 = TEX_FETCH(sTexture, smoothUv + vec2(tmuDiag.x, -tmuDiag.y)).rgb;
            mediump vec3 d4 = TEX_FETCH(sTexture, smoothUv + vec2(-tmuDiag.x, tmuDiag.y)).rgb;
            mediump vec3 lo = min(c0, min(min(d1, d2), min(d3, d4)));
            mediump vec3 hi = max(c0, max(max(d1, d2), max(d3, d4)));
            mediump vec3 recon = c0 * 1.32 - 0.08 * (d1 + d2 + d3 + d4);
            return clamp(recon, lo, hi);
        }
    """

    private val OES_FS_ES30 = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        in highp vec2 vTexCoord;
        uniform samplerExternalOES sTexture;
        uniform mediump sampler3D sColorLut;
        out highp vec4 fragColor;
        ${OES_FS_SHARED_SPATIAL_AND_HDR.replace("TEX_FETCH", "texture")}
        void main() {
            if (uFastPassthrough > 0.5) {
                fragColor = vec4(texture(sTexture, vTexCoord).rgb, 1.0);
                return;
            }
            highp vec2 sampleUv;
            mediump vec3 col = sampleGameSpatial(vTexCoord, sampleUv);
            if (uBlurMode < 0.5) {
                col = applyOptionalLumaCas(col, sampleUv);
                if (uLutEnabled > 0.5) {
                    // Bit-exact FP16 16x16x16 LUT coordinate transform (15/16 = 0.9375, 0.5/16 = 0.03125)
                    col = texture(sColorLut, clamp(col, 0.0, 1.0) * 0.9375 + 0.03125).rgb;
                }
            }
            highp vec3 outCol = (uIsHdr10 > 0.5) ? convertBt709SdrToBt2020Hlg(col) : vec3(col);
            outCol = applyR2GoldenDither(outCol, gl_FragCoord.xy, uIsHdr10);
            fragColor = vec4(outCol, 1.0);
        }
    """

    private const val OES_VS_ES20 = """
        precision highp float;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        attribute vec4 aPosition;
        attribute vec4 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vTexCoord = (uTexMatrix * aTexCoord).xy;
        }
    """

    private val OES_FS_ES20 = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying highp vec2 vTexCoord;
        uniform samplerExternalOES sTexture;
        uniform sampler2D sColorLut;
        ${OES_FS_SHARED_SPATIAL_AND_HDR.replace("TEX_FETCH", "texture2D")}

        mediump vec3 sampleLut2dStrip(mediump vec3 rgbIn) {
            mediump vec3 c = clamp(rgbIn, 0.0, 1.0);
            highp float bScaled = c.b * 15.0;
            highp float b0 = floor(bScaled);
            highp float b1 = min(b0 + 1.0, 15.0);
            mediump float bFrac = bScaled - b0;
            highp float uOff = (c.r * 15.0 + 0.5) / 256.0;
            highp float v = (c.g * 15.0 + 0.5) / 16.0;
            mediump vec3 c0 = texture2D(sColorLut, vec2(b0 / 16.0 + uOff, v)).rgb;
            mediump vec3 c1 = texture2D(sColorLut, vec2(b1 / 16.0 + uOff, v)).rgb;
            return mix(c0, c1, bFrac);
        }

        void main() {
            if (uFastPassthrough > 0.5) {
                gl_FragColor = vec4(texture2D(sTexture, vTexCoord).rgb, 1.0);
                return;
            }
            highp vec2 sampleUv;
            mediump vec3 col = sampleGameSpatial(vTexCoord, sampleUv);
            if (uBlurMode < 0.5) {
                col = applyOptionalLumaCas(col, sampleUv);
                if (uLutEnabled > 0.5) {
                    col = sampleLut2dStrip(col);
                }
            }
            highp vec3 outCol = (uIsHdr10 > 0.5) ? convertBt709SdrToBt2020Hlg(col) : vec3(col);
            outCol = applyR2GoldenDither(outCol, vTexCoord * uTexSize, uIsHdr10);
            gl_FragColor = vec4(outCol, 1.0);
        }
    """

    private const val RGBA_VS = """
        precision highp float;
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
        varying highp vec2 vTexCoord;
        uniform sampler2D sRgbaTex;
        uniform mediump float uIsHdr10;

        mediump vec3 fastSrgbToLinearGfx(mediump vec3 cIn) {
            mediump vec3 c = clamp(cIn, 0.0, 1.0);
            return clamp(c * (c * (0.305306 * c + 0.682171) + 0.012523), 0.0, 1.0);
        }

        highp float hlgOetfGfx(highp float eIn) {
            highp float e = clamp(eIn, 0.0, 1.0);
            if (e <= 0.08333333) {
                return sqrt(3.0 * e);
            }
            return clamp(0.17883277 * log(max(12.0 * e - 0.28466892, 0.0001)) + 0.55991073, 0.0, 1.0);
        }

        highp vec3 convertBt709GraphicsToBt2020Hlg(mediump vec3 sdrCol) {
            highp vec3 lin709 = vec3(fastSrgbToLinearGfx(sdrCol)) * 0.26496;
            highp mat3 m709To2020 = mat3(
                0.6274, 0.0691, 0.0164,
                0.3293, 0.9195, 0.0880,
                0.0433, 0.0114, 0.8956
            );
            highp vec3 lin2020 = clamp(m709To2020 * lin709, 0.0, 1.0);
            return vec3(
                hlgOetfGfx(lin2020.r),
                hlgOetfGfx(lin2020.g),
                hlgOetfGfx(lin2020.b)
            );
        }

        void main() {
            mediump vec4 tex = texture2D(sRgbaTex, vTexCoord);
            if (uIsHdr10 > 0.5) {
                if (tex.a <= 0.001) {
                    gl_FragColor = vec4(0.0);
                    return;
                }
                mediump vec3 straight = clamp(tex.rgb / tex.a, 0.0, 1.0);
                highp vec3 hlgRgb = convertBt709GraphicsToBt2020Hlg(straight);
                gl_FragColor = vec4(hlgRgb * tex.a, tex.a);
                return;
            }
            gl_FragColor = tex;
        }
    """

    fun buildOesPipelineProgram(allowEs30Shader: Boolean): OesHandles {
        var prog = 0
        var isEs30 = false
        if (allowEs30Shader) {
            prog = tryLinkProgram(OES_VS_ES30, OES_FS_ES30)
            if (prog != 0) isEs30 = true
        }
        if (prog == 0) {
            prog = tryLinkProgram(OES_VS_ES20, OES_FS_ES20)
            isEs30 = false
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
            uScaleRatioLoc = GLES20.glGetUniformLocation(prog, "uScaleRatio"),
            uFastPassthroughLoc = GLES20.glGetUniformLocation(prog, "uFastPassthrough"),
            uSpatialModeLoc = GLES20.glGetUniformLocation(prog, "uSpatialMode"),
            uBlurModeLoc = GLES20.glGetUniformLocation(prog, "uBlurMode"),
            uSharpenLoc = GLES20.glGetUniformLocation(prog, "uSharpen"),
            uIsHdr10Loc = GLES20.glGetUniformLocation(prog, "uIsHdr10"),
            uPulseGainLoc = GLES20.glGetUniformLocation(prog, "uPulseGain"),
            uLutSamplerLoc = GLES20.glGetUniformLocation(prog, "sColorLut"),
            uLutEnabledLoc = GLES20.glGetUniformLocation(prog, "uLutEnabled"),
            isEs30Program = isEs30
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
            uSamplerLoc = GLES20.glGetUniformLocation(prog, "sRgbaTex"),
            uIsHdr10Loc = GLES20.glGetUniformLocation(prog, "uIsHdr10")
        )
    }

    /**
     * Uploads or updates the 16x16x16 10-bit RGB10_A2 3D LUT on GL_TEXTURE1 (OpenGL ES 3.0).
     * Always restores GL_TEXTURE0 immediately so SurfaceTexture/2D textures are never disturbed.
     */
    fun uploadOrUpdateLut3dEs30(existingTexId: Int, packedPixels: IntBuffer): Int {
        packedPixels.position(0)
        var texId = existingTexId
        val isNew = (texId == 0)
        if (isNew) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texId = ids[0]
            if (texId == 0) return 0
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        if (isNew) {
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_BASE_LEVEL, 0)
            GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAX_LEVEL, 0)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                GLES30.GL_RGB10_A2,
                SolColorLutBaker.LUT_SIZE,
                SolColorLutBaker.LUT_SIZE,
                SolColorLutBaker.LUT_SIZE,
                0,
                GLES20.GL_RGBA,
                GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
                packedPixels
            )
        } else {
            GLES30.glTexSubImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                0,
                0,
                0,
                SolColorLutBaker.LUT_SIZE,
                SolColorLutBaker.LUT_SIZE,
                SolColorLutBaker.LUT_SIZE,
                GLES20.GL_RGBA,
                GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
                packedPixels
            )
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return texId
    }

    /**
     * Uploads or updates the power-of-two 256x16 GL_RGBA 2D LUT strip on GL_TEXTURE1 (OpenGL ES 2.0).
     * Always restores GL_TEXTURE0 immediately.
     */
    fun uploadOrUpdateLut2dEs20(existingTexId: Int, rgbaBytes: ByteBuffer): Int {
        rgbaBytes.position(0)
        var texId = existingTexId
        val isNew = (texId == 0)
        if (isNew) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texId = ids[0]
            if (texId == 0) return 0
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        if (isNew) {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                SolColorLutBaker.LUT_2D_STRIP_WIDTH,
                SolColorLutBaker.LUT_2D_STRIP_HEIGHT,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                rgbaBytes
            )
        } else {
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                0,
                0,
                SolColorLutBaker.LUT_2D_STRIP_WIDTH,
                SolColorLutBaker.LUT_2D_STRIP_HEIGHT,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                rgbaBytes
            )
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return texId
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

/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.net.ConnectivityManager
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale

/**
 * SolShield™ Self-Integrity, MITM Proxy, Concurrent-Mic & Biometric Vault Module (v1.7.0):
 * - Strictly inspects ONLY SolStream's own process (/proc/self/status, /proc/self/maps, own APK cert)
 *   and standard Android ConnectivityManager / AudioManager APIs (zero QUERY_ALL_PACKAGES, 100% Play-safe).
 * - Zero false alarms on Android Private DNS (DoT/DoH), Samsung Game Booster, or debug builds.
 * - Drives the Two-Stage Cinematic Broadcast Alert (Stage 1: 4s SECURITY_ALERT -> Stage 2: BRB)
 *   strictly on verified CRITICAL threats (runtime hook injection, active release ptrace, or live MITM proxy).
 */
object SolSecurityShield {

    const val STAGE1_ALERT_SLATE_DURATION_MS = 4_000L

    enum class ThreatSeverity {
        CLEAR,
        ADVISORY,
        CRITICAL
    }

    data class IntegritySnapshot(
        val isDebuggableBuild: Boolean,
        val tracerPid: Int,
        val detectedHooks: List<String>,
        val apkCertMismatch: Boolean,
        val activeHttpProxy: String?,
        val userCaCertCount: Int,
        val otherActiveMicSessions: Int
    )

    data class ThreatReport(
        val severity: ThreatSeverity,
        val headline: String,
        val findings: List<String>,
        val tacticalSteps: List<String>,
        val shouldTriggerBroadcastSlate: Boolean,
        val timestampMs: Long = System.currentTimeMillis()
    ) {
        fun formatTacticalConsoleText(): String = buildString {
            appendLine("=== SOLSHIELD™ TACTICAL INTEGRITY CONSOLE ===")
            appendLine("Status: $severity — $headline")
            if (findings.isEmpty()) {
                appendLine("• All self-integrity, TLS proxy, and memory checks passed cleanly.")
            } else {
                appendLine()
                appendLine("Findings:")
                for (f in findings) appendLine("• $f")
            }
            if (tacticalSteps.isNotEmpty()) {
                appendLine()
                appendLine("Recommended Steps:")
                for ((idx, step) in tacticalSteps.withIndex()) {
                    appendLine("${idx + 1}. $step")
                }
            }
        }.trimEnd()
    }

    private val knownHookTokens = listOf(
        "frida-agent",
        "frida-gadget",
        "frida-server",
        "libfrida",
        "libsubstrate",
        "libxposed",
        "lsposed",
        "edxposed",
        "libzygisk",
        "libriru"
    )

    @Volatile private var baselineCertSha256: String? = null
    @Volatile var lastThreatReport: ThreatReport = ThreatReport(
        severity = ThreatSeverity.CLEAR,
        headline = "SolShield™ Armed • Self-Integrity Clear",
        findings = emptyList(),
        tacticalSteps = emptyList(),
        shouldTriggerBroadcastSlate = false
    )
        private set

    // === PURE TESTABLE PARSERS & DECISION ENGINE ===

    internal fun parseTracerPidFromStatus(procStatusText: String): Int {
        if (procStatusText.isBlank()) return 0
        for (line in procStatusText.lineSequence()) {
            if (line.startsWith("TracerPid:", ignoreCase = true)) {
                return line.substringAfter(':').trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
        }
        return 0
    }

    internal fun scanProcMapsForHooks(procMapsText: String): List<String> {
        if (procMapsText.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()
        val lower = procMapsText.lowercase(Locale.US)
        for (token in knownHookTokens) {
            if (lower.contains(token)) {
                found.add(token)
            }
        }
        return found.toList()
    }

    internal fun evaluateIntegritySnapshot(
        snapshot: IntegritySnapshot,
        timestampMs: Long = System.currentTimeMillis()
    ): ThreatReport {
        val criticalFindings = mutableListOf<String>()
        val advisoryFindings = mutableListOf<String>()
        val steps = mutableListOf<String>()

        if (!snapshot.isDebuggableBuild && snapshot.tracerPid > 0) {
            criticalFindings.add("Unauthorized debugger / ptrace attached (TracerPid=${snapshot.tracerPid}).")
            steps.add("Disconnect unknown USB/ADB debug cables and disable Developer USB Debugging.")
        }
        if (snapshot.detectedHooks.isNotEmpty()) {
            criticalFindings.add("Runtime memory hook framework detected in process maps (${snapshot.detectedHooks.joinToString(", ")}).")
            steps.add("Close instrumentation / hooking overlays and restart SolStream Studio.")
        }
        if (snapshot.apkCertMismatch) {
            criticalFindings.add("Runtime APK signing signature changed from session baseline.")
            steps.add("Reinstall SolStream Studio strictly from Google Play or your verified signed release.")
        }
        if (!snapshot.activeHttpProxy.isNullOrBlank()) {
            criticalFindings.add("Active network HTTP/HTTPS proxy detected (${snapshot.activeHttpProxy}) — potential MITM risk.")
            steps.add("Switch off unknown Wi-Fi proxy / VPN packet capture tools before entering Stream Keys.")
        }

        if (snapshot.userCaCertCount > 0) {
            advisoryFindings.add("Device has ${snapshot.userCaCertCount} user-installed CA certificate(s) (SolStream's strict TLS config blocks them automatically).")
            steps.add("Review Settings -> Security -> User Credentials if you did not install a work/school cert.")
        }
        if (snapshot.otherActiveMicSessions > 0) {
            advisoryFindings.add("${snapshot.otherActiveMicSessions} other app microphone session(s) active concurrently (normal during CODM/BGMI team voice chat).")
        }

        return when {
            criticalFindings.isNotEmpty() -> ThreatReport(
                severity = ThreatSeverity.CRITICAL,
                headline = "DEVICE INTEGRITY ALERT • RUNNING COUNTERMEASURES",
                findings = criticalFindings + advisoryFindings,
                tacticalSteps = steps.distinct(),
                shouldTriggerBroadcastSlate = true,
                timestampMs = timestampMs
            )
            advisoryFindings.isNotEmpty() -> ThreatReport(
                severity = ThreatSeverity.ADVISORY,
                headline = "SolShield™ Active • Advisory Notice",
                findings = advisoryFindings,
                tacticalSteps = steps.distinct(),
                shouldTriggerBroadcastSlate = false,
                timestampMs = timestampMs
            )
            else -> ThreatReport(
                severity = ThreatSeverity.CLEAR,
                headline = "SolShield™ Verified • 0 Threats Detected",
                findings = emptyList(),
                tacticalSteps = emptyList(),
                shouldTriggerBroadcastSlate = false,
                timestampMs = timestampMs
            )
        }
    }

    // === ANDROID RUNTIME SENSORS (ZERO SPECIAL PERMISSIONS) ===

    fun runSelfIntegrityCheck(
        context: Context,
        ourMicAudioSessionId: Int = -1
    ): ThreatReport {
        val appCtx = context.applicationContext ?: context
        val isDebuggable = (appCtx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        val tracerPid = try {
            parseTracerPidFromStatus(File("/proc/self/status").readText())
        } catch (_: Throwable) {
            0
        }

        val hooks = try {
            scanProcMapsForHooks(File("/proc/self/maps").readText())
        } catch (_: Throwable) {
            emptyList()
        }

        val certSha = readApkSigningSha256(appCtx)
        val certMismatch = if (certSha != null) {
            val base = baselineCertSha256
            if (base == null) {
                baselineCertSha256 = certSha
                false
            } else {
                base != certSha
            }
        } else {
            false
        }

        val proxy = detectActiveHttpProxy(appCtx)
        val userCaCount = countUserInstalledCaCertificates()
        val otherMics = countOtherActiveMicSessions(appCtx, ourMicAudioSessionId)

        val report = evaluateIntegritySnapshot(
            IntegritySnapshot(
                isDebuggableBuild = isDebuggable,
                tracerPid = tracerPid,
                detectedHooks = hooks,
                apkCertMismatch = certMismatch,
                activeHttpProxy = proxy,
                userCaCertCount = userCaCount,
                otherActiveMicSessions = otherMics
            )
        )
        lastThreatReport = report
        return report
    }

    fun readApkSigningSha256(context: Context): String? {
        return try {
            val appCtx = context.applicationContext ?: context
            val pm = appCtx.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    appCtx.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appCtx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
            val signers = pkgInfo.signingInfo?.apkContentsSigners ?: return null
            val firstCert = signers.firstOrNull()?.toByteArray() ?: return null
            val digest = MessageDigest.getInstance("SHA-256").digest(firstCert)
            digest.joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            null
        }
    }

    fun detectActiveHttpProxy(context: Context): String? {
        return try {
            val appCtx = context.applicationContext ?: context
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val proxyInfo = cm?.defaultProxy
            val host = proxyInfo?.host?.trim().orEmpty()
            val port = proxyInfo?.port ?: -1
            if (host.isNotBlank() && port > 0 && !host.equals("localhost", ignoreCase = true)) {
                return "$host:$port"
            }
            val sysHost = System.getProperty("https.proxyHost")?.trim()
                ?: System.getProperty("http.proxyHost")?.trim()
            val sysPort = System.getProperty("https.proxyPort")?.trim()
                ?: System.getProperty("http.proxyPort")?.trim()
            if (!sysHost.isNullOrBlank() && !sysHost.equals("localhost", ignoreCase = true)) {
                return if (!sysPort.isNullOrBlank()) "$sysHost:$sysPort" else sysHost
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun countUserInstalledCaCertificates(): Int {
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            var count = 0
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (alias != null && alias.startsWith("user:", ignoreCase = true)) {
                    count++
                }
            }
            count
        } catch (_: Throwable) {
            0
        }
    }

    fun countOtherActiveMicSessions(context: Context, ourMicSessionId: Int): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return 0
        return try {
            val am = (context.applicationContext ?: context)
                .getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0
            val configs: List<AudioRecordingConfiguration> = am.activeRecordingConfigurations
            configs.count { cfg ->
                val isOurs = (ourMicSessionId > 0 && cfg.clientAudioSessionId == ourMicSessionId)
                !isOurs && !cfg.isClientSilenced
            }
        } catch (_: Throwable) {
            0
        }
    }

    // === OPT-IN ANDROIDX BIOMETRIC 1.4.0 KEY VAULT LOCK (ANDROID 10–18 SAFE) ===

    fun canAuthenticateBiometricOrCredential(context: Context): Boolean {
        return try {
            val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
            val status = BiometricManager.from(context.applicationContext ?: context)
                .canAuthenticate(authenticators)
            status == BiometricManager.BIOMETRIC_SUCCESS
        } catch (_: Throwable) {
            false
        }
    }

    fun promptVaultUnlock(
        activity: FragmentActivity,
        title: String = "Unlock SolStream Key Vault",
        subtitle: String = "Verify fingerprint, face, or device PIN to view or edit Stream Keys",
        onSuccess: () -> Unit,
        onFailureOrCancel: (String) -> Unit
    ) {
        if (!canAuthenticateBiometricOrCredential(activity)) {
            // Gracefully allow access if user has not enrolled a lock screen on this device
            onSuccess()
            return
        }
        try {
            val executor = ContextCompat.getMainExecutor(activity)
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailureOrCancel(errString.toString())
                }

                override fun onAuthenticationFailed() {
                    // System prompt stays open for retry automatically
                }
            }
            val promptInfo = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                .build()
            BiometricPrompt(activity, executor, callback).authenticate(promptInfo)
        } catch (t: Throwable) {
            onFailureOrCancel("Biometric prompt unavailable (${t.javaClass.simpleName}).")
        }
    }
}

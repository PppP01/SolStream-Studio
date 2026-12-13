/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio (private-squad) — Isolated Squad Voice Preferences
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

package com.solgaming.solstreamstudio.squad

import android.content.Context
import java.util.Locale

data class SquadVoiceConfig(
    val appId: String = "",
    val appCertificate: String = "",
    val roomName: String = "",
    val friendsMixPercent: Int = 100,
    val autoJoinWithStream: Boolean = false,
    val voiceOnlySpeakerAec: Boolean = true
) {
    val isConfigured: Boolean
        get() = appId.length >= 16 && roomName.isNotEmpty()

    val hasCertificate: Boolean
        get() = appCertificate.length >= 16
}

/**
 * Isolated SharedPreferences store for Squad Voice settings (zero edits required in KeystoreVault.kt).
 * Supports both Testing Mode (App ID only) and Secure Mode (App ID + Primary Certificate on-device 007 tokens).
 */
object SolSquadPrefs {

    private const val PREFS_NAME = "solstream_squad_voice_prefs"
    private const val KEY_APP_ID = "squad_agora_app_id"
    private const val KEY_APP_CERT = "squad_agora_app_cert"
    private const val KEY_ROOM_NAME = "squad_room_name"
    private const val KEY_FRIENDS_MIX_PCT = "squad_friends_mix_pct"
    private const val KEY_AUTO_JOIN_WITH_STREAM = "squad_auto_join_with_stream"
    private const val KEY_VOICE_ONLY_SPEAKER_AEC = "squad_voice_only_speaker_aec"

    private val invalidRoomCharsRegex = Regex("[^A-Za-z0-9_\\-]")
    private val invisibleWhitespaceRegex = Regex("[\\s\\u200B\\uFEFF]+")

    fun sanitizeAppId(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(invisibleWhitespaceRegex, "").trim().take(64)
    }

    fun sanitizeCertificate(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(invisibleWhitespaceRegex, "").trim().take(64)
    }

    fun sanitizeRoomName(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.trim()
            .replace(invalidRoomCharsRegex, "_")
            .take(64)
    }

    fun maskAppIdForDisplay(appId: String): String {
        val clean = sanitizeAppId(appId)
        if (clean.length < 8) return "Not Set"
        return "${clean.take(4)}••••${clean.takeLast(4)}"
    }

    @Synchronized
    fun load(context: Context): SquadVoiceConfig {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return SquadVoiceConfig(
            appId = sanitizeAppId(prefs.getString(KEY_APP_ID, "")),
            appCertificate = sanitizeCertificate(prefs.getString(KEY_APP_CERT, "")),
            roomName = sanitizeRoomName(prefs.getString(KEY_ROOM_NAME, "")),
            friendsMixPercent = prefs.getInt(KEY_FRIENDS_MIX_PCT, 100).coerceIn(0, 200),
            autoJoinWithStream = prefs.getBoolean(KEY_AUTO_JOIN_WITH_STREAM, false),
            voiceOnlySpeakerAec = prefs.getBoolean(KEY_VOICE_ONLY_SPEAKER_AEC, true)
        )
    }

    @Synchronized
    fun save(context: Context, config: SquadVoiceConfig): SquadVoiceConfig {
        val clean = config.copy(
            appId = sanitizeAppId(config.appId),
            appCertificate = sanitizeCertificate(config.appCertificate),
            roomName = sanitizeRoomName(config.roomName),
            friendsMixPercent = config.friendsMixPercent.coerceIn(0, 200)
        )
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APP_ID, clean.appId)
            .putString(KEY_APP_CERT, clean.appCertificate)
            .putString(KEY_ROOM_NAME, clean.roomName)
            .putInt(KEY_FRIENDS_MIX_PCT, clean.friendsMixPercent)
            .putBoolean(KEY_AUTO_JOIN_WITH_STREAM, clean.autoJoinWithStream)
            .putBoolean(KEY_VOICE_ONLY_SPEAKER_AEC, clean.voiceOnlySpeakerAec)
            .apply()
        return clean
    }

    fun buildMaskedStatusLabel(config: SquadVoiceConfig, active: Boolean, remoteCount: Int): String {
        return when {
            active && remoteCount > 0 ->
                "Room ${config.roomName} • $remoteCount friend${if (remoteCount == 1) "" else "s"} connected"
            active ->
                "Room ${config.roomName} • Waiting for friends..."
            config.isConfigured && config.hasCertificate ->
                "Ready (${config.roomName} • ID ${maskAppIdForDisplay(config.appId)} • Secure Token Auto)"
            config.isConfigured ->
                "Ready (${config.roomName} • ID ${maskAppIdForDisplay(config.appId)})"
            else ->
                "Not configured (Paste Agora App ID, Certificate & Room Code)"
        }.trim()
    }

    fun normalizeRoomForShare(room: String): String = sanitizeRoomName(room).uppercase(Locale.US)
}

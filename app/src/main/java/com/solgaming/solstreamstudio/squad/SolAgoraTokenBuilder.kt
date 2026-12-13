/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio (private-squad) — Pure Kotlin Agora AccessToken2 (007) Builder
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

package com.solgaming.solstreamstudio.squad

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.TreeMap
import java.util.zip.Deflater
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Self-contained on-device Agora AccessToken2 ("007") generator for Secure Mode projects
 * (Primary Certificate enabled). Zero external libraries, zero network calls, JVM-testable.
 *
 * Binary layout matches AgoraIO/Tools DynamicKey AccessToken2 (little-endian):
 * - signing = HMAC-SHA256(key = uint32LE(salt), msg = HMAC-SHA256(key = uint32LE(issueTs), msg = utf8(appCert)))
 * - signingInfo = packBytes(appId) + uint32LE(issueTs) + uint32LE(expire) + uint32LE(salt) + uint16LE(1) + ServiceRtc.pack()
 * - signature = HMAC-SHA256(key = signing, msg = signingInfo)
 * - token = "007" + Base64(zlibCompress(packBytes(signature) + signingInfo))
 */
object SolAgoraTokenBuilder {

    const val VERSION = "007"
    const val DEFAULT_EXPIRE_SECONDS = 86_400 // 24 hours (Agora AccessToken2 max)

    internal const val SERVICE_TYPE_RTC = 1
    internal const val PRIVILEGE_JOIN_CHANNEL = 1
    internal const val PRIVILEGE_PUBLISH_AUDIO_STREAM = 2
    internal const val PRIVILEGE_PUBLISH_VIDEO_STREAM = 3
    internal const val PRIVILEGE_PUBLISH_DATA_STREAM = 4

    private val secureRandom = SecureRandom()

    /**
     * Generates an Agora AccessToken2 ("007") RTC Publisher token for [channelName].
     *
     * @param appId 32-char Agora App ID.
     * @param appCertificate 32-char Agora Primary Certificate. Returns null when blank (Testing Mode).
     * @param channelName Room / channel name.
     * @param uid Numeric UID (`0` = wildcard so any client UID can join).
     * @param expireSeconds Token & privilege lifetime relative to [issueTsSeconds] (60..86400s).
     */
    fun buildRtcPublisherToken(
        appId: String,
        appCertificate: String,
        channelName: String,
        uid: Long = 0L,
        expireSeconds: Int = DEFAULT_EXPIRE_SECONDS,
        issueTsSeconds: Long = System.currentTimeMillis() / 1000L,
        saltOverride: Int? = null
    ): String? {
        val cleanAppId = SolSquadPrefs.sanitizeAppId(appId)
        val cleanCert = SolSquadPrefs.sanitizeCertificate(appCertificate)
        val cleanChannel = SolSquadPrefs.sanitizeRoomName(channelName)
        if (cleanAppId.isEmpty() || cleanCert.isEmpty() || cleanChannel.isEmpty()) {
            return null
        }

        val issueTs = issueTsSeconds.coerceAtLeast(1L)
        val expire = expireSeconds.coerceIn(60, DEFAULT_EXPIRE_SECONDS)
        val salt = (saltOverride ?: (1 + secureRandom.nextInt(99_999_999))).coerceAtLeast(1)

        // Agora AccessToken2 rule: uid == 0 MUST be packed as empty string "" (wildcard), never "0"
        val uidAccount = if (uid == 0L) "" else (uid and 0xFFFF_FFFFL).toString()

        val privileges = TreeMap<Int, Int>().apply {
            put(PRIVILEGE_JOIN_CHANNEL, expire)
            put(PRIVILEGE_PUBLISH_AUDIO_STREAM, expire)
            put(PRIVILEGE_PUBLISH_VIDEO_STREAM, expire)
            put(PRIVILEGE_PUBLISH_DATA_STREAM, expire)
        }

        val signingInfo = ByteArrayOutputStream(256).apply {
            writeBytesWithLength(cleanAppId.toByteArray(StandardCharsets.UTF_8))
            writeUint32LE(issueTs)
            writeUint32LE(expire.toLong())
            writeUint32LE(salt.toLong())
            writeUint16LE(1) // 1 service: ServiceRtc
            // ServiceRtc.pack(): serviceType + privilegesMap + channelName + uidAccount
            writeUint16LE(SERVICE_TYPE_RTC)
            writeUint16LE(privileges.size)
            for ((privKey, privVal) in privileges) {
                writeUint16LE(privKey)
                writeUint32LE(privVal.toLong())
            }
            writeBytesWithLength(cleanChannel.toByteArray(StandardCharsets.UTF_8))
            writeBytesWithLength(uidAccount.toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()

        val signingKey = deriveSigningKey(cleanCert, issueTs, salt)
        val signature = hmacSha256(signingKey, signingInfo)

        val content = ByteArrayOutputStream(signature.size + signingInfo.size + 4).apply {
            writeBytesWithLength(signature)
            write(signingInfo)
        }.toByteArray()

        val compressed = zlibCompress(content)
        val encoded = Base64.getEncoder().encodeToString(compressed)
        return VERSION + encoded
    }

    internal fun deriveSigningKey(appCertificate: String, issueTs: Long, salt: Int): ByteArray {
        val issueBytes = uint32LE(issueTs)
        val saltBytes = uint32LE(salt.toLong())
        val firstHash = hmacSha256(issueBytes, appCertificate.toByteArray(StandardCharsets.UTF_8))
        return hmacSha256(saltBytes, firstHash)
    }

    internal fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater()
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size + 32)
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) {
                    out.write(buf, 0, count)
                } else if (deflater.needsInput()) {
                    break
                }
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun uint32LE(value: Long): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte()
    )

    private fun ByteArrayOutputStream.writeUint16LE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUint32LE(value: Long) {
        write((value and 0xFF).toInt())
        write(((value ushr 8) and 0xFF).toInt())
        write(((value ushr 16) and 0xFF).toInt())
        write(((value ushr 24) and 0xFF).toInt())
    }

    private fun ByteArrayOutputStream.writeBytesWithLength(bytes: ByteArray) {
        writeUint16LE(bytes.size)
        write(bytes)
    }
}

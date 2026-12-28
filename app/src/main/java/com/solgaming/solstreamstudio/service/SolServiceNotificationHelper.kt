/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.solgaming.solstreamstudio.CaptureResumeActivity
import com.solgaming.solstreamstudio.DiagnosticsLogger
import com.solgaming.solstreamstudio.MainActivity
import com.solgaming.solstreamstudio.R
import com.solgaming.solstreamstudio.SolStreamService

/**
 * Notification, BAL-Safe Over-Game Reconnect Alert, and Wi-Fi Low-Latency Lock Helper:
 * Keeps SolStreamService focused purely on broadcast lifecycle, networking, thermal & integrity orchestration.
 * Zero PARTIAL_WAKE_LOCK usage (100% Google Play Vitals friendly).
 */
internal object SolServiceNotificationHelper {

    const val CHANNEL_ID = "solstream_live_channel"
    const val RECONNECT_CHANNEL_ID = "solstream_reconnect_channel"
    const val NOTIF_ID = 1001
    const val RECONNECT_NOTIF_ID = 1002

    fun ensureNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "SolStream Live Broadcast",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active gaming live stream & quick controls"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)

            val reconnCh = NotificationChannel(
                RECONNECT_CHANNEL_ID,
                "Stream Recovery Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "1-tap reconnect alert if Android closes SolStream or stops screen capture"
                setShowBadge(false)
            }
            nm.createNotificationChannel(reconnCh)
        } catch (_: Exception) {
        }
    }

    fun buildStreamNotification(
        context: Context,
        contentText: String,
        pillTouchThroughActive: Boolean
    ): Notification {
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context, 10, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(context, SolStreamService::class.java).apply {
            action = SolStreamService.ACTION_TOGGLE_MIC_MUTE
        }
        val mutePending = PendingIntent.getService(
            context, 11, muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val brbIntent = Intent(context, SolStreamService::class.java).apply {
            action = SolStreamService.ACTION_TOGGLE_BRB
        }
        val brbPending = PendingIntent.getService(
            context, 12, brbIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val thirdActionLabel: String
        val thirdPending: PendingIntent
        if (pillTouchThroughActive) {
            val unlockIntent = Intent(context, SolStreamService::class.java).apply {
                action = SolStreamService.ACTION_RESTORE_PILL_TOUCH
            }
            thirdActionLabel = "Unlock Pill"
            thirdPending = PendingIntent.getService(
                context, 14, unlockIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            val clipIntent = Intent(context, SolStreamService::class.java).apply {
                action = SolStreamService.ACTION_MARK_CLIP
            }
            thirdActionLabel = "★ Clip"
            thirdPending = PendingIntent.getService(
                context, 13, clipIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        // Exactly 3 safe notification actions (Mute Mic, Scene/BRB, ★ Clip / Unlock Pill) — no accidental Stop in shade
        return builder
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentTitle("SolStream Studio • ${DiagnosticsLogger.ENGINE_VERSION}")
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Mute Mic", mutePending).build())
            .addAction(Notification.Action.Builder(null, "Scene/BRB", brbPending).build())
            .addAction(Notification.Action.Builder(null, thirdActionLabel, thirdPending).build())
            .build()
    }

    fun updateStreamNotification(
        context: Context,
        contentText: String,
        pillTouchThroughActive: Boolean
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildStreamNotification(context, contentText, pillTouchThroughActive))
        } catch (_: Exception) {
        }
    }

    fun cancelLiveNotification(context: Context) {
        try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    fun postReconnectFallbackNotification(
        context: Context,
        killHint: String?,
        customTitle: String? = null
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        try {
            val resumeIntent = Intent(context, CaptureResumeActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            val pending = PendingIntent.getActivity(
                context,
                21,
                resumeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, RECONNECT_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            val hintSuffix = if (!killHint.isNullOrBlank()) " ($killHint)" else ""
            val title = customTitle ?: "Android closed SolStream$hintSuffix"
            val notif = builder
                .setSmallIcon(R.drawable.ic_stat_stream)
                .setContentTitle(title)
                .setContentText("Tap here to reconnect your live stream over the game.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(RECONNECT_NOTIF_ID, notif)
        } catch (_: Exception) {
        }
    }

    fun cancelReconnectNotification(context: Context) {
        try {
            (context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(RECONNECT_NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    fun launchCaptureResumeOverGame(context: Context, killHint: String?) {
        val resumeIntent = Intent(context, CaptureResumeActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }
        try {
            context.startActivity(resumeIntent)
        } catch (e: Exception) {
            DiagnosticsLogger.log(
                "RECONNECT_BAL",
                "Direct overlay activity launch blocked (${e.javaClass.simpleName}); showing 1-tap reconnect notification."
            )
            postReconnectFallbackNotification(context, killHint)
            Toast.makeText(
                context,
                "Tap the SolStream Reconnect notification at the top to resume live!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun acquireWifiLowLatencyLock(
        context: Context,
        existingLock: WifiManager.WifiLock?
    ): WifiManager.WifiLock? {
        if (existingLock?.isHeld == true) return existingLock
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return existingLock
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm.createWifiLock(lockMode, "SolStreamStudio::LowLatencyWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            existingLock
        }
    }

    fun releaseWifiLockSafely(lock: WifiManager.WifiLock?) {
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: Exception) {
        }
    }
}

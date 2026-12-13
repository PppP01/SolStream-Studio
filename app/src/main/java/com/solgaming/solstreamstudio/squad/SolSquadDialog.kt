/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio (private-squad) — Squad Voice Room Setup & Control Dialog
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 */

package com.solgaming.solstreamstudio.squad

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.solgaming.solstreamstudio.SolStreamService
import com.solgaming.solstreamstudio.ui.DashboardDialogs
import java.net.URLEncoder
import kotlin.random.Random

/**
 * Self-contained Obsidian-Glass Squad Voice Room popup UI.
 * Keeps MainActivity.kt cleanly decoupled (requires only a single button hook).
 */
object SolSquadDialog {

    const val PC_WEB_SQUAD_BASE_URL =
        "https://pppp01.github.io/SolStream-Studio-Releases/squad.html"

    fun show(
        activity: Activity,
        onStateChanged: () -> Unit = {}
    ) {
        val loaded = SolSquadPrefs.load(activity)
        val isActive = SolStreamService.isSquadActive
        val isVoiceOnly = SolStreamService.isSquadVoiceOnly
        val isBroadcastLive = SolStreamService.isBroadcastLive
        val liveEngineStatus = SolStreamService.squadStatusText
        val hasEngineError = isActive && (
            liveEngineStatus.contains("Error", ignoreCase = true) ||
                liveEngineStatus.contains("Failed", ignoreCase = true)
            )

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050A14"))
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 10))
        }

        // 1. Live Status Pill Banner (surfaces Agora errors directly in red)
        val statusAccent = when {
            hasEngineError -> "#FF1744"
            isActive -> "#10B981"
            loaded.isConfigured -> "#00E5FF"
            else -> "#F59E0B"
        }
        val modeNote = when {
            hasEngineError -> liveEngineStatus
            isActive && isBroadcastLive -> "$liveEngineStatus • Host + Live Stream (HD A2DP)"
            isActive && isVoiceOnly -> "$liveEngineStatus • Android Voice-Only"
            isActive -> liveEngineStatus
            else -> "Status: Idle (0 MB RAM • 0% CPU when OFF)"
        }
        val statusBanner = TextView(activity).apply {
            text = "${SolSquadPrefs.buildMaskedStatusLabel(loaded, isActive, SolStreamService.squadRemoteCount)}\n$modeNote"
            setTextColor(Color.parseColor(if (hasEngineError) "#FECDD3" else "#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            background = roundedDrawable(activity, if (hasEngineError) "#2B0D14" else "#0B1324", statusAccent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        }
        root.addView(statusBanner)

        // 2. Editable Agora App ID
        root.addView(makeLabel(activity, "AGORA APP ID (NEVER SHOW ON STREAM)"))
        val etAppId = EditText(activity).apply {
            setText(loaded.appId)
            hint = "Paste 32-char Agora App ID"
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            setPadding(dp(activity, 10), dp(activity, 9), dp(activity, 10), dp(activity, 9))
            background = roundedDrawable(activity, "#0E172A", "#2E4361")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 8) }
        }
        root.addView(etAppId)

        // 2b. Editable Agora Primary Certificate (Required for Secure Mode; leave blank for Testing Mode)
        root.addView(makeLabel(activity, "AGORA PRIMARY CERTIFICATE (SECURE MODE — AUTO 007 TOKEN)"))
        val etCert = EditText(activity).apply {
            setText(loaded.appCertificate)
            hint = "Paste 32-char Primary Certificate (or leave blank for Testing Mode)"
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            setPadding(dp(activity, 10), dp(activity, 9), dp(activity, 10), dp(activity, 9))
            background = roundedDrawable(activity, "#0E172A", "#2E4361")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 8) }
        }
        root.addView(etCert)

        // 3. Squad Room Code + 1-Tap Random Code Generator
        root.addView(makeLabel(activity, "SECRET ROOM CODE (SHARE PRIVATELY WITH SQUAD)"))
        val roomRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        }
        val etRoom = EditText(activity).apply {
            setText(loaded.roomName)
            hint = "e.g. SOL_MC_99"
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            setPadding(dp(activity, 10), dp(activity, 9), dp(activity, 10), dp(activity, 9))
            background = roundedDrawable(activity, "#0E172A", "#2E4361")
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(activity, 6)
            }
        }
        val btnRandom = makeCompactBtn(activity, "🎲 New", "#13284A", "#38BDF8") {
            val code = "SOL_${Random.nextInt(1000, 9999)}"
            etRoom.setText(code)
        }
        roomRow.addView(etRoom)
        roomRow.addView(btnRandom)
        root.addView(roomRow)

        // 4. Independent Friends Mix % (0..200%)
        var selectedMixPct = loaded.friendsMixPercent
        val tvMixLabel = makeLabel(activity, "FRIENDS VOICE VOLUME MIX: $selectedMixPct% (EARPHONES + STREAM)")
        root.addView(tvMixLabel)

        val seekMix = SeekBar(activity).apply {
            max = 40 // 0..200% in 5% steps
            progress = (selectedMixPct / 5).coerceIn(0, 40)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 8) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    selectedMixPct = (progress * 5).coerceIn(0, 200)
                    tvMixLabel.text = "FRIENDS VOICE VOLUME MIX: $selectedMixPct% (EARPHONES + STREAM)"
                    if (fromUser && SolStreamService.isSquadActive) {
                        SolStreamService.instance?.updateSquadFriendsMixLive(selectedMixPct)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(seekMix)

        // 5. Auto-Join & Speakerphone AEC Toggles
        val cbAutoJoin = CheckBox(activity).apply {
            text = "Auto-Join this Squad Room when tapping GO LIVE"
            isChecked = loaded.autoJoinWithStream
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        val cbSpeakerAec = CheckBox(activity).apply {
            text = "Voice-Only Speakerphone Echo-Canceller (auto ON when no earphones plugged in)"
            isChecked = loaded.voiceOnlySpeakerAec
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        }
        root.addView(cbAutoJoin)
        root.addView(cbSpeakerAec)

        fun readAndSaveForm(): SquadVoiceConfig {
            val cfg = SquadVoiceConfig(
                appId = etAppId.text?.toString().orEmpty(),
                appCertificate = etCert.text?.toString().orEmpty(),
                roomName = etRoom.text?.toString().orEmpty(),
                friendsMixPercent = selectedMixPct,
                autoJoinWithStream = cbAutoJoin.isChecked,
                voiceOnlySpeakerAec = cbSpeakerAec.isChecked
            )
            return SolSquadPrefs.save(activity, cfg)
        }

        var dialogRef: AlertDialog? = null

        // 6. Action Buttons (Context-Aware)
        if (isActive) {
            val mutedNow = SolStreamService.isSquadFriendsMuted
            root.addView(
                makeFullBtn(
                    activity,
                    if (mutedNow) "🎧 Unmute Squad Friends" else "🔇 Mute Squad Friends",
                    if (mutedNow) "#0D3652" else "#1E293B",
                    "#00E5FF"
                ) {
                    SolStreamService.instance?.toggleSquadFriendsMuteLive()
                    dialogRef?.dismiss()
                    onStateChanged()
                }
            )
            root.addView(
                makeFullBtn(activity, "🚪 Leave Squad Room", "#3B0D18", "#FF1744") {
                    readAndSaveForm()
                    val svc = SolStreamService.instance
                    if (svc != null) {
                        svc.leaveSquadRoom(stopVoiceOnlyIfIdle = true)
                    } else {
                        try {
                            activity.startService(
                                Intent(activity, SolStreamService::class.java).apply {
                                    action = SolStreamService.ACTION_STOP_SQUAD_VOICE_ONLY
                                }
                            )
                        } catch (_: Exception) {
                        }
                    }
                    dialogRef?.dismiss()
                    onStateChanged()
                }
            )
        } else {
            if (isBroadcastLive) {
                root.addView(
                    makeFullBtn(activity, "🎧 Join Squad Room (Into Live Stream)", "#0D3652", "#00E5FF") {
                        val cfg = readAndSaveForm()
                        if (!cfg.isConfigured) {
                            Toast.makeText(activity, "Paste a valid Agora App ID & Room Code first.", Toast.LENGTH_LONG).show()
                            return@makeFullBtn
                        }
                        SolStreamService.instance?.joinSquadRoomLive(cfg)
                        dialogRef?.dismiss()
                        onStateChanged()
                    }
                )
            } else {
                root.addView(
                    makeFullBtn(activity, "🎙️ Join Voice-Only Mode (Friends / Lobby)", "#0D3652", "#00E5FF") {
                        val cfg = readAndSaveForm()
                        if (!cfg.isConfigured) {
                            Toast.makeText(activity, "Paste a valid Agora App ID & Room Code first.", Toast.LENGTH_LONG).show()
                            return@makeFullBtn
                        }
                        val hasMic = ContextCompat.checkSelfPermission(
                            activity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!hasMic) {
                            Toast.makeText(activity, "Grant Microphone permission in Card 1 first!", Toast.LENGTH_LONG).show()
                            return@makeFullBtn
                        }
                        try {
                            ContextCompat.startForegroundService(
                                activity,
                                Intent(activity, SolStreamService::class.java).apply {
                                    action = SolStreamService.ACTION_START_SQUAD_VOICE_ONLY
                                }
                            )
                            dialogRef?.dismiss()
                            onStateChanged()
                        } catch (e: Exception) {
                            Toast.makeText(activity, "Could not start Voice-Only Mode (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
                        }
                    }
                )
            }
        }

        // 7. Copy Private PC Browser Link (uses URL # fragment so credentials are never sent to GitHub servers)
        root.addView(
            makeFullBtn(activity, "💻 Copy Private PC Web Link (Edge / Chrome)", "#13284A", "#38BDF8") {
                val cfg = readAndSaveForm()
                if (!cfg.isConfigured) {
                    Toast.makeText(activity, "Enter App ID & Room Code first to copy PC invite link.", Toast.LENGTH_SHORT).show()
                    return@makeFullBtn
                }
                val encRoom = URLEncoder.encode(cfg.roomName, "UTF-8")
                val encAppId = URLEncoder.encode(cfg.appId, "UTF-8")
                val certPart = if (cfg.hasCertificate) {
                    "&cert=${URLEncoder.encode(cfg.appCertificate, "UTF-8")}"
                } else {
                    ""
                }
                val privateUrl = "$PC_WEB_SQUAD_BASE_URL#room=$encRoom&appId=$encAppId$certPart"
                DashboardDialogs.copyPlainTextToClipboard(activity, "SolStream Squad Private Link", privateUrl)
                Toast.makeText(
                    activity,
                    "Private PC link copied! Send ONLY in private DM (never paste on stream).",
                    Toast.LENGTH_LONG
                ).show()
            }
        )

        val tipTv = TextView(activity).apply {
            text = "• Free Quota: 10,000 mins/mo per Agora account (~41 hrs for 4 players, ~83 hrs for 2). Keep App ID & Primary Certificate private.\n" +
                "• Bluetooth earphones stay in 48 kHz HD Stereo; Voice-Only friends on phone speaker get automatic Hardware AEC (keep speaker volume at 60–75%)."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f)
            setPadding(0, dp(activity, 6), 0, 0)
        }
        root.addView(tipTv)

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            addView(root)
        }

        dialogRef = AlertDialog.Builder(activity)
            .setTitle("🎧 Squad Voice Room (Private)")
            .setView(scroll)
            .setPositiveButton("Save & Close") { _, _ ->
                readAndSaveForm()
                onStateChanged()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun makeLabel(activity: Activity, text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.05f
            setPadding(dp(activity, 2), dp(activity, 4), 0, dp(activity, 3))
        }
    }

    private fun makeCompactBtn(
        activity: Activity,
        label: String,
        bgHex: String,
        strokeHex: String,
        onClick: () -> Unit
    ): Button {
        return Button(activity).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            background = roundedDrawable(activity, bgHex, strokeHex)
            setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
            setOnClickListener { onClick() }
        }
    }

    private fun makeFullBtn(
        activity: Activity,
        label: String,
        bgHex: String,
        strokeHex: String,
        onClick: () -> Unit
    ): Button {
        return Button(activity).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedDrawable(activity, bgHex, strokeHex)
            setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 7) }
            setOnClickListener { onClick() }
        }
    }

    private fun roundedDrawable(activity: Activity, fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(activity, 9).toFloat()
            setStroke(dp(activity, 1), Color.parseColor(strokeHex))
        }

    private fun dp(activity: Activity, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()
}

/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * Translucent over-game MediaProjection re-approval bridge for unexpected OS-kill recovery.
 * Uses ComponentActivity (compatible with Theme.Translucent.NoTitleBar, zero orientation lock)
 * so Android's official system "Start recording or casting?" dialog appears cleanly over the game
 * without kicking the player back to the full dashboard.
 */
class CaptureResumeActivity : ComponentActivity() {

    private var promptLaunched = false

    private val captureConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, SolStreamService::class.java).apply {
                action = SolStreamService.ACTION_START_STREAM
                putExtra(SolStreamService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SolStreamService.EXTRA_RESULT_DATA, result.data)
            }
            try {
                ContextCompat.startForegroundService(this, svcIntent)
            } catch (e: Exception) {
                DiagnosticsLogger.log(
                    "RECONNECT_ERR",
                    "Could not resume broadcast service (${e.javaClass.simpleName})."
                )
                Toast.makeText(
                    this,
                    "Open SolStream Studio to restart your stream.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            DiagnosticsLogger.log(
                "RECONNECT_CANCEL",
                "User declined screen-capture re-approval on over-game reconnect prompt."
            )
        }
        finishSilently()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        SolStreamService.cancelReconnectPromptIfVisible(this)

        if (SolStreamService.isBroadcastLive || SolStreamService.isBenchmarkRunning) {
            finishSilently()
            return
        }

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            Toast.makeText(
                this,
                "Grant Microphone permission in SolStream Studio first.",
                Toast.LENGTH_LONG
            ).show()
            finishSilently()
            return
        }

        val settings = KeystoreVault.loadSettings(this)
        if (KeystoreVault.buildActivePrimaryEndpoint(this, settings).isNullOrBlank()) {
            Toast.makeText(
                this,
                "Save your Stream Key in SolStream Studio first.",
                Toast.LENGTH_LONG
            ).show()
            finishSilently()
            return
        }

        promptLaunched = savedInstanceState?.getBoolean(KEY_PROMPT_LAUNCHED, false) ?: false
        if (!promptLaunched) {
            promptLaunched = true
            try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                captureConsentLauncher.launch(mpm.createScreenCaptureIntent())
            } catch (e: Exception) {
                DiagnosticsLogger.log(
                    "RECONNECT_ERR",
                    "Could not open screen-capture prompt (${e.javaClass.simpleName})."
                )
                Toast.makeText(
                    this,
                    "Could not open screen capture prompt. Open SolStream Studio to go live.",
                    Toast.LENGTH_LONG
                ).show()
                finishSilently()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PROMPT_LAUNCHED, promptLaunched)
    }

    private fun finishSilently() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val KEY_PROMPT_LAUNCHED = "sol_resume_prompt_launched"
    }
}

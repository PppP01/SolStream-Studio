/*
 * ॐ नमः शिवाय (Om Namah Shivaya)
 * SolStream Studio — Ultra-Lightweight Mobile Gaming Broadcast Engine
 * Copyright (c) 2026 Sol (@Sol_CODM / github.com/PppP01). All rights reserved.
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Commercial redistribution, rebranding, or app-store monetization prohibited without written license.
 */

package com.solgaming.solstreamstudio.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale

/**
 * Obsidian-Glass Dashboard UI Kit & Vault Tapjacking Shield (v1.7.0):
 * - Flexible minHeight/WRAP_CONTENT button builders prevent vertical text clipping on Android 18 OEM fonts.
 * - API 31+ Window.setHideOverlayWindows(true), View.setFilterTouchesWhenObscured(true) on Key Vault controls,
 *   and dynamic FLAG_SECURE while plaintext Stream Keys are revealed.
 */
internal object DashboardUiKit {

    fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    fun okWait(ok: Boolean): String = if (ok) "READY" else "NEEDED"

    fun onOff(v: Boolean): String = if (v) "ON" else "OFF"

    fun cardDrawable(context: Context, fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(context, 14).toFloat()
            setStroke(dp(context, 1), Color.parseColor(strokeHex))
        }

    fun roundedDrawable(context: Context, fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(context, 9).toFloat()
            setStroke(dp(context, 1), Color.parseColor(strokeHex))
        }

    /**
     * Enables Android 12+ (API 31+) non-system overlay hiding on the dashboard window (backed by
     * HIDE_OVERLAY_WINDOWS in AndroidManifest.xml) and rejects obscured touches on Key Vault controls.
     */
    fun applyVaultTapjackingProtection(window: Window, vararg sensitiveViews: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.setHideOverlayWindows(true)
            } catch (_: Throwable) {
            }
        }
        for (v in sensitiveViews) {
            try {
                v.filterTouchesWhenObscured = true
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Dynamically applies FLAG_SECURE strictly while plaintext Stream Keys are revealed in Card 2
     * so Recents thumbnails or accidental screen capture cannot leak live Stream Keys.
     */
    fun applyPlaintextKeyFlagSecure(window: Window, plaintextKeysVisible: Boolean) {
        try {
            if (plaintextKeysVisible) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        } catch (_: Throwable) {
        }
    }

    fun sectionCard(
        context: Context,
        heading: String,
        engineBadge: String = "",
        badgeHex: String = "#00E5FF"
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0D1526"), Color.parseColor("#0A111F"))
            ).apply {
                cornerRadius = dp(context, 16).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1B2B44"))
            }
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 14) }

            val hdrRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(context, 8))
            }
            val titleTv = TextView(context).apply {
                text = heading
                setTextColor(Color.parseColor("#F1F5F9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.0f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            hdrRow.addView(titleTv)

            if (engineBadge.isNotBlank()) {
                val badgeTv = TextView(context).apply {
                    text = engineBadge
                    setTextColor(Color.parseColor(badgeHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.0f)
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.06f
                    setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
                    background = roundedDrawable(context, "#081629", badgeHex)
                }
                hdrRow.addView(badgeTv)
            }
            addView(hdrRow)
        }
    }

    fun makeStatusChip(
        context: Context,
        initialText: String,
        fillHex: String,
        strokeHex: String,
        textHex: String
    ): TextView {
        return TextView(context).apply {
            text = initialText
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(context, 9), dp(context, 3), dp(context, 9), dp(context, 3))
            background = roundedDrawable(context, fillHex, strokeHex)
        }
    }

    fun makeHeroTile(
        context: Context,
        caption: String,
        initialValue: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(context, 10), dp(context, 11), dp(context, 10), dp(context, 11))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0D1B30"), Color.parseColor("#081120"))
            ).apply {
                cornerRadius = dp(context, 14).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#1E4E79"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val valTv = TextView(context).apply {
            text = initialValue
            setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val capTv = TextView(context).apply {
            text = caption
            setTextColor(Color.parseColor("#8FA3BD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, dp(context, 2), 0, 0)
        }
        box.addView(valTv)
        box.addView(capTv)
        return box to valTv
    }

    /**
     * Flexible-height segmented pill button (Android 18 custom OEM font-safe: WRAP_CONTENT + minHeight).
     */
    fun makeSegmentedPillButton(
        context: Context,
        label: String,
        textSp: Float = 10.6f,
        minHeightDp: Int = 38,
        marginStartDp: Int = 0,
        onClick: () -> Unit,
        onLongClick: (() -> Boolean)? = null
    ): Button {
        val minH = dp(context, minHeightDp)
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            minHeight = minH
            minimumHeight = minH
            setPadding(dp(context, 3), dp(context, 6), dp(context, 3), dp(context, 6))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                if (marginStartDp > 0) marginStart = dp(context, marginStartDp)
            }
            setOnClickListener { onClick() }
            if (onLongClick != null) {
                setOnLongClickListener { onLongClick() }
            }
        }
    }

    fun buildVolumeSeekBarRow(
        context: Context,
        minPct: Int,
        maxPct: Int,
        initialPct: Int,
        onStepClick: (Int) -> Unit,
        onSeekChanged: (Int) -> Unit
    ): Pair<LinearLayout, SeekBar> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 5); bottomMargin = dp(context, 3) }
        }
        val stepMinH = dp(context, 36)
        val btnMinus = Button(context).apply {
            text = "−10%"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            minWidth = dp(context, 58)
            minimumWidth = dp(context, 58)
            minHeight = stepMinH
            minimumHeight = stepMinH
            setPadding(dp(context, 6), dp(context, 5), dp(context, 6), dp(context, 5))
            background = roundedDrawable(context, "#13284A", "#00E5FF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onStepClick(-10) }
        }
        val seek = SeekBar(context).apply {
            max = (maxPct - minPct) / 5
            progress = ((initialPct.coerceIn(minPct, maxPct) - minPct) / 5)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#00E5FF"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#00E5FF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(context, 8)
                marginEnd = dp(context, 8)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progressVal: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val pct = (minPct + progressVal * 5).coerceIn(minPct, maxPct)
                        onSeekChanged(pct)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val btnPlus = Button(context).apply {
            text = "+10%"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            minWidth = dp(context, 58)
            minimumWidth = dp(context, 58)
            minHeight = stepMinH
            minimumHeight = stepMinH
            setPadding(dp(context, 6), dp(context, 5), dp(context, 6), dp(context, 5))
            background = roundedDrawable(context, "#13284A", "#00E5FF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onStepClick(+10) }
        }
        row.addView(btnMinus)
        row.addView(seek)
        row.addView(btnPlus)
        return row to seek
    }

    fun styleToggleBtn(
        context: Context,
        btn: Button,
        isOn: Boolean,
        activeFillHex: String = "#0D3652",
        activeStrokeHex: String = "#00E5FF"
    ) {
        if (isOn) {
            btn.setTextColor(Color.parseColor("#F8FAFC"))
            btn.background = roundedDrawable(context, activeFillHex, activeStrokeHex)
        } else {
            btn.setTextColor(Color.parseColor("#94A3B8"))
            btn.background = roundedDrawable(context, "#0F1727", "#223149")
        }
    }

    fun labelText(context: Context, txt: String): TextView = TextView(context).apply {
        text = txt
        setTextColor(Color.parseColor("#94A3B8"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(context, 8), 0, dp(context, 3))
    }

    fun bodyText(context: Context, txt: String): TextView = TextView(context).apply {
        text = txt
        setTextColor(Color.parseColor("#CBD5E1"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        setLineSpacing(dp(context, 1).toFloat(), 1.0f)
        setPadding(0, dp(context, 3), 0, dp(context, 6))
    }

    fun styledEditText(context: Context, initial: String, isPassword: Boolean): EditText = EditText(context).apply {
        setText(initial)
        setTextColor(Color.parseColor("#F8FAFC"))
        setHintTextColor(Color.parseColor("#64748B"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        isSingleLine = true
        background = cardDrawable(context, "#060B16", "#23395B")
        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        if (isPassword) {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            transformationMethod = PasswordTransformationMethod.getInstance()
        } else {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
    }

    fun actionButton(context: Context, label: String, bgHex: String, onClick: () -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#F8FAFC"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        val strokeHex = when (bgHex.uppercase(Locale.US)) {
            "#0D3652", "#00695C", "#00897B" -> "#00E5FF"
            "#153969", "#13284A" -> "#38BDF8"
            "#4C1D95", "#2E1065" -> "#8B5CF6"
            "#B71C1C", "#D50000", "#881337" -> "#FF1744"
            else -> "#23344E"
        }
        background = roundedDrawable(context, bgHex, strokeHex)
        setPadding(dp(context, 10), dp(context, 7), dp(context, 10), dp(context, 7))
        minWidth = 0
        minimumWidth = 0
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 6) }
        setOnClickListener { onClick() }
    }

    fun buttonRow(context: Context, vararg buttons: Button): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 6) }
        }
        buttons.forEachIndexed { idx, btn ->
            btn.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                if (idx > 0) marginStart = dp(context, 6)
            }
            row.addView(btn)
        }
        return row
    }
}

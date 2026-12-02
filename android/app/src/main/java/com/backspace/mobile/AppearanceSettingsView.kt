package com.backspace.mobile

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.push.PushManager
import com.backspace.mobile.voice.VoiceSessionService

internal class AppearanceSettingsView(
    private val act: AppCompatActivity,
    private val onAppearanceChanged: () -> Unit,
) : LinearLayout(act) {
    private val store = AppSettingsStore(act)
    private val languagePills = LinkedHashMap<String, TextView>()
    private val scalePills = LinkedHashMap<Int, TextView>()
    private val currentScaleBadge = txt("100%", 12f, C_SOFT, true).apply {
        background = box(C_ACTIVE, 99, C_ACCENT)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }
    private val resetScaleBtn = btn(act.getString(R.string.appearance_scale_reset), C_ACTIVE, C_TEXT, C_ACCENT) {
        applyScale(AppSettingsStore.DEFAULT_INTERFACE_SCALE)
    }

    init {
        orientation = VERTICAL
        visibility = GONE

        addView(txt(act.getString(R.string.appearance_language_section), 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
            addView(txt(act.getString(R.string.appearance_language_desc), 12f, C_MUTED), lpTop(0, 12))
            val langRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            LANGUAGE_NATIVE_LABELS.entries.forEachIndexed { idx, (code, nativeName) ->
                val pill = txt(nativeName, 14f, C_TEXT, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(46)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { applyLanguage(code) }
                }
                languagePills[code] = pill
                langRow.addView(pill, LayoutParams(0, -2, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                })
            }
            addView(langRow)
        }, lpTop(0, 14))

        addView(txt(act.getString(R.string.appearance_scale_section), 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
            val header = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(txt(act.getString(R.string.appearance_scale_title), 14f, C_TEXT, true), LayoutParams(0, -2, 1f))
                addView(currentScaleBadge, LayoutParams(-2, -2))
            }
            addView(header)
            addView(
                txt(act.getString(R.string.appearance_scale_desc), 12f, C_MUTED),
                lpTop(6, 12),
            )
            AppSettingsStore.INTERFACE_SCALES.chunked(3).forEachIndexed { rowIdx, scales ->
                val row = LinearLayout(act).apply { orientation = HORIZONTAL }
                scales.forEachIndexed { colIdx, scale ->
                    val pill = txt("${scale}%", 13f, C_TEXT, true).apply {
                        gravity = Gravity.CENTER
                        minHeight = dp(44)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { applyScale(scale) }
                    }
                    scalePills[scale] = pill
                    row.addView(pill, LayoutParams(0, -2, 1f).apply {
                        if (colIdx > 0) marginStart = dp(8)
                    })
                }
                addView(row, lpTop(if (rowIdx == 0) 0 else 8))
            }
            addView(resetScaleBtn, lpTop(12))
        }, lpTop(0, 12))

        refresh()
    }

    fun refresh() {
        val loaded = store.load()
        val currentLang = loaded.language
        languagePills.forEach { (code, pill) ->
            val selected = code == currentLang
            val label = LANGUAGE_NATIVE_LABELS[code] ?: code
            pill.isSelected = selected
            pill.contentDescription = if (selected) act.getString(R.string.common_selected_a11y, label) else label
            pill.background = box(if (selected) C_ACTIVE else C_CARD, 12, if (selected) C_SOFT else C_BORDER)
            pill.setTextColor(if (selected) C_TEXT else C_MUTED)
        }

        val current = loaded.interfaceScalePercent
        currentScaleBadge.text = "${current}%"
        scalePills.forEach { (scale, pill) ->
            val selected = scale == current
            val pctLabel = "${scale}%"
            pill.isSelected = selected
            pill.contentDescription = if (selected) act.getString(R.string.common_selected_a11y, pctLabel) else pctLabel
            pill.background = box(if (selected) C_ACTIVE else C_CARD, 12, if (selected) C_SOFT else C_BORDER)
            pill.setTextColor(if (selected) C_TEXT else C_MUTED)
        }
        val canReset = current != AppSettingsStore.DEFAULT_INTERFACE_SCALE
        resetScaleBtn.isEnabled = canReset
        resetScaleBtn.alpha = if (canReset) 1f else 0.5f
    }

    private fun applyLanguage(language: String) {
        val previous = store.load().language
        val normalized = AppSettingsStore.normalizeLanguage(language)
        if (previous == normalized) return
        store.update { it.copy(language = normalized) }
        AppStrings.init(act)
        PushManager.ensureChannel(act)
        VoiceSessionService.onLanguageChanged(act)
        refresh()
        onAppearanceChanged()
    }

    private fun applyScale(scale: Int) {
        val previous = store.load().interfaceScalePercent
        val normalized = AppSettingsStore.normalizeInterfaceScale(scale)
        if (previous == normalized) return
        store.update { it.copy(interfaceScalePercent = normalized) }
        refresh()
        onAppearanceChanged()
    }

    private fun card() = LinearLayout(act).apply {
        orientation = VERTICAL
        background = box(C_SURF, 16, C_BORDER)
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun txt(s: String, sp: Float, c: Int, bold: Boolean = false) = TextView(act).apply {
        text = s; textSize = sp; setTextColor(c); if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun btn(label: String, fill: Int, fg: Int, stroke: Int = 0, onClick: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; minHeight = dp(46); setTextColor(fg)
        background = box(fill, 12, stroke); setPadding(dp(14), dp(10), dp(14), dp(10)); setOnClickListener { onClick() }
    }

    private fun box(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    private fun lpTop(top: Int, bottom: Int = 0) = LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private companion object {
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt()
        // Deliberately untranslated native language labels so users can always recognize their own language.
        val LANGUAGE_NATIVE_LABELS = linkedMapOf(
            AppSettingsStore.LANG_KO to "한국어",
            AppSettingsStore.LANG_EN to "English",
        )
    }
}

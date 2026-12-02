package com.backspace.mobile

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.backspace.mobile.data.AppSettingsStore
import java.text.SimpleDateFormat
import java.util.Date

internal class ChatNotificationDialog(
    private val context: Context,
    private val kind: Kind,
    private val targetName: String,
    private val initialLevel: String? = null,
    private val spaceDefaultLevel: String = "mentions",
    private val initialMuted: Boolean = false,
    private val initialMutedUntil: Long? = null,
    private val initialSpaceMuted: Boolean = false,
    private val initialSpaceMutedUntil: Long? = null,
    private val canUnmuteSpace: Boolean = false,
    private val onSaveDm: ((mute: String?) -> Unit)? = null,
    private val onSaveChannel: ((level: String?, mute: String?, includeMute: Boolean) -> Unit)? = null,
    private val onUnmuteSpace: (() -> Unit)? = null,
) {
    enum class Kind { DM, GROUP_DM, TEXT_CHANNEL, VOICE_CHANNEL }

    private data class OptionSpec(val key: String?, val title: String, val desc: String)
    private data class BadgeStyle(val text: String, val fill: Int, val fg: Int, val stroke: Int)
    private data class RadioRow(
        val key: String?,
        val card: LinearLayout,
        val titleView: TextView,
        val descView: TextView,
        val ring: FrameLayout,
        val dot: View,
    )

    private val density = context.resources.displayMetrics.density
    private val dialog = Dialog(context)
    private val isDmLike = kind == Kind.DM || kind == Kind.GROUP_DM

    private var selectedLevel: String? = initialLevel
    private var selectedMute: String? = when {
        !initialMuted -> null
        initialMutedUntil == null -> "indefinite"
        else -> KEEP_TIMED
    }
    private var muteTouched = false
    private var spaceMuted = initialSpaceMuted
    private var busy = false

    private val statusBadge = label("", C_LAVENDER, 11f, true).apply {
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }
    private val timedBanner = label("", C_LAVENDER, 12f, false).apply {
        background = box(C_PURPLE_WELL, 10f, C_PURPLE_BORDER, 1f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        visibility = View.GONE
    }
    private val spaceMutedCard = LinearLayout(context)
    private val unmuteSpaceBtn = TextView(context)
    private val radioRows = mutableListOf<RadioRow>()
    private val muteChips = LinkedHashMap<String?, TextView>()
    private val errorView = TextView(context).apply {
        visibility = View.GONE
        background = box(C_ERR_BG, 10f, C_ERR_BORDER, 1f)
        setTextColor(C_ERR_FG)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
    }
    private val cancelBtn = TextView(context)
    private val saveBtn = TextView(context)

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
        }

        val eyebrowText = when (kind) {
            Kind.DM -> context.getString(R.string.notif_eyebrow_dm)
            Kind.GROUP_DM -> context.getString(R.string.notif_eyebrow_group_dm)
            Kind.TEXT_CHANNEL -> context.getString(R.string.notif_eyebrow_text_channel)
            Kind.VOICE_CHANNEL -> context.getString(R.string.notif_eyebrow_voice_channel)
        }
        val headingText = when (kind) {
            Kind.TEXT_CHANNEL -> "# ${targetName.trim().ifEmpty { context.getString(R.string.notif_default_channel) }}"
            else -> targetName.trim().ifEmpty { context.getString(R.string.notif_default_conversation) }
        }
        val subtitleText = when (kind) {
            Kind.DM -> context.getString(R.string.notif_subtitle_dm)
            Kind.GROUP_DM -> context.getString(R.string.notif_subtitle_group_dm)
            Kind.TEXT_CHANNEL -> context.getString(R.string.notif_subtitle_text_channel)
            Kind.VOICE_CHANNEL -> context.getString(R.string.notif_subtitle_voice_channel)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label(eyebrowText, C_LAVENDER, 11f, true).apply { letterSpacing = 0.06f },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
            )
            addView(statusBadge)
        }

        spaceMutedCard.apply {
            orientation = LinearLayout.VERTICAL
            background = box(C_ERR_BG, 12f, C_ERR_BORDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val untilSuffix = initialSpaceMutedUntil?.let { context.getString(R.string.notif_until_suffix, formatUntil(it)) }.orEmpty()
            addView(label(context.getString(R.string.notif_space_muted_notice, untilSuffix), C_ERR_FG, 12.5f, false))
            if (canUnmuteSpace) {
                setupBtn(unmuteSpaceBtn, context.getString(R.string.notif_unmute_space), C_SELECTED_TEXT, C_ACTIVE, C_ACCENT) {
                    if (!busy) {
                        clearError()
                        onUnmuteSpace?.invoke()
                    }
                }
                unmuteSpaceBtn.minHeight = dp(40)
                unmuteSpaceBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                addView(unmuteSpaceBtn, lp(10))
            }
        }

        val optionsHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        if (isDmLike) {
            val dmDesc = context.getString(if (kind == Kind.GROUP_DM) R.string.notif_group_dm_enable_desc else R.string.notif_dm_enable_desc)
            optionsHost.addView(label(context.getString(R.string.notif_dm_state_label), C_MUTED, 12f, true), lp(14))
            val dmOptions = listOf(
                OptionSpec(null, context.getString(R.string.notif_dm_enable_title), dmDesc),
                OptionSpec("1h", context.getString(R.string.notif_mute_1h_title), context.getString(R.string.notif_mute_1h_desc)),
                OptionSpec("8h", context.getString(R.string.notif_mute_8h_title), context.getString(R.string.notif_mute_8h_desc)),
                OptionSpec("24h", context.getString(R.string.notif_mute_24h_title), context.getString(R.string.notif_mute_24h_desc)),
                OptionSpec("indefinite", context.getString(R.string.notif_mute_indefinite_title), context.getString(R.string.notif_mute_indefinite_desc)),
            )
            dmOptions.forEachIndexed { idx, spec ->
                val row = buildRadioRow(spec.key, spec.title, spec.desc) {
                    if (!busy) {
                        selectedMute = spec.key
                        muteTouched = true
                        clearError()
                        renderState()
                    }
                }
                radioRows.add(row)
                optionsHost.addView(row.card, lp(if (idx == 0) 8 else 7))
            }
        } else {
            optionsHost.addView(label(context.getString(R.string.notif_level_label), C_MUTED, 12f, true), lp(14))
            val channelOptions = listOf(
                OptionSpec(null, context.getString(R.string.notif_level_default_title), context.getString(R.string.notif_level_default_desc, levelLabel(spaceDefaultLevel))),
                OptionSpec("all", context.getString(R.string.notif_level_all_title), context.getString(R.string.notif_level_all_desc)),
                OptionSpec("mentions", context.getString(R.string.notif_level_mentions_title), context.getString(R.string.notif_level_mentions_desc)),
                OptionSpec("nothing", context.getString(R.string.notif_level_nothing_title), context.getString(R.string.notif_level_nothing_desc)),
            )
            channelOptions.forEachIndexed { idx, spec ->
                val row = buildRadioRow(spec.key, spec.title, spec.desc) {
                    if (!busy) {
                        selectedLevel = spec.key
                        val nextEffective = spec.key ?: spaceDefaultLevel
                        if (!muteTouched && selectedMute == "indefinite" && nextEffective != "nothing") {
                            selectedMute = null
                        }
                        clearError()
                        renderState()
                    }
                }
                radioRows.add(row)
                optionsHost.addView(row.card, lp(if (idx == 0) 8 else 7))
            }

            optionsHost.addView(label(context.getString(R.string.notif_channel_mute_label), C_MUTED, 12f, true), lp(14))
            val muteRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                background = box(C_INPUT, 12f, C_STROKE, 1f)
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            MUTE_CHIPS.forEachIndexed { idx, (key, labelRes) ->
                val chip = label(context.getString(labelRes), C_MUTED, 12f, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(38)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    isClickable = true
                    isFocusable = true
                    setButtonRole(this)
                    setOnClickListener {
                        if (!busy) {
                            selectedMute = key
                            muteTouched = true
                            clearError()
                            renderState()
                        }
                    }
                }
                muteChips[key] = chip
                muteRow.addView(
                    chip,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(4)
                    },
                )
            }
            optionsHost.addView(muteRow, lp(8))
        }

        setupBtn(cancelBtn, context.getString(R.string.common_cancel), C_TEXT_SOFT, C_SURFACE, C_STROKE) { if (!busy) dismiss() }
        setupBtn(saveBtn, context.getString(R.string.common_save), Color.WHITE, C_ACCENT, C_ACCENT_STROKE) { submit() }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(saveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            elevation = dpF(16f)
            background = box(C_CARD, 20f, C_CARD_BORDER, 1f)
            setPadding(dp(20), dp(20), dp(20), dp(18))
            addView(headerRow)
            addView(
                label(headingText, C_TEXT, 19f, true).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                lp(8),
            )
            addView(label(subtitleText, C_MUTED, 13f, false), lp(4))
            addView(timedBanner, lp(12))
            if (!isDmLike) addView(spaceMutedCard, lp(12))
            addView(optionsHost)
            addView(errorView, lp(12))
            addView(actions, lp(16))
        }

        val scroll = ScrollView(context).apply {
            addView(card, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.68f)
            setLayout((context.resources.displayMetrics.widthPixels * 0.92f).toInt().coerceAtMost(dp(420)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        renderState()
    }

    fun show() {
        if (!dialog.isShowing) dialog.show()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    fun setBusy(active: Boolean) {
        busy = active
        dialog.setCancelable(!active)
        dialog.setCanceledOnTouchOutside(!active)
        renderState()
    }

    fun showError(message: String) {
        val text = message.trim()
        errorView.text = text
        errorView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    fun onSpaceUnmuted() {
        spaceMuted = false
        clearError()
        renderState()
    }

    private fun clearError() {
        errorView.visibility = View.GONE
    }

    private fun submit() {
        if (busy) return
        clearError()
        if (isDmLike) {
            if (selectedMute == KEEP_TIMED) {
                dismiss()
                return
            }
            onSaveDm?.invoke(selectedMute)
        } else {
            val includeMute = selectedMute != KEEP_TIMED
            val muteArg = if (includeMute) selectedMute else null
            onSaveChannel?.invoke(selectedLevel, muteArg, includeMute)
        }
    }

    private fun renderState() {
        val showTimed = selectedMute == KEEP_TIMED && initialMutedUntil != null
        timedBanner.visibility = if (showTimed) View.VISIBLE else View.GONE
        if (showTimed) {
            initialMutedUntil?.let { timedBanner.text = context.getString(R.string.notif_timed_banner, formatUntil(it)) }
        }
        if (!isDmLike) {
            spaceMutedCard.visibility = if (spaceMuted) View.VISIBLE else View.GONE
            unmuteSpaceBtn.isEnabled = !busy
            unmuteSpaceBtn.alpha = if (busy) 0.55f else 1f
        }

        val (badgeText, badgeFill, badgeFg, badgeStroke) = resolveStatusBadge()
        statusBadge.text = badgeText
        statusBadge.setTextColor(badgeFg)
        statusBadge.background = box(badgeFill, 99f, badgeStroke, 1f)

        radioRows.forEach { row ->
            val selected = if (isDmLike) row.key == selectedMute else row.key == selectedLevel
            row.card.isSelected = selected
            row.card.isEnabled = !busy
            row.card.alpha = if (busy) 0.65f else 1f
            val bg = box(if (selected) C_ACTIVE else C_ROW, 14f, if (selected) C_ACCENT else C_STROKE, if (selected) 1.5f else 1f)
            row.card.background = RippleDrawable(ColorStateList.valueOf(0x33C4B5FD), bg, box(Color.WHITE, 14f, Color.TRANSPARENT, 0f))
            row.titleView.setTextColor(if (selected) C_SELECTED_TEXT else C_TEXT)
            row.descView.setTextColor(if (selected) C_LAVENDER else C_MUTED)
            row.ring.background = oval(if (selected) C_PURPLE_WELL else C_INPUT, if (selected) C_LAVENDER else C_STROKE, 1.5f)
            row.dot.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            row.card.contentDescription = context.getString(
                if (selected) R.string.notif_radio_a11y_selected else R.string.notif_radio_a11y,
                row.titleView.text,
                row.descView.text,
            )
        }

        muteChips.forEach { (key, chip) ->
            val selected = selectedMute == key
            chip.isSelected = selected
            chip.isEnabled = !busy
            chip.alpha = if (busy) 0.6f else 1f
            chip.background = box(
                if (selected) C_ACTIVE_CHIP else Color.TRANSPARENT,
                9f,
                if (selected) C_LAVENDER else Color.TRANSPARENT,
                1f,
            )
            chip.setTextColor(if (selected) C_SELECTED_TEXT else C_MUTED)
            chip.contentDescription = context.getString(
                if (selected) R.string.notif_chip_a11y_selected else R.string.notif_chip_a11y,
                chip.text,
            )
        }

        cancelBtn.isEnabled = !busy
        cancelBtn.alpha = if (busy) 0.55f else 1f
        saveBtn.isEnabled = !busy
        saveBtn.alpha = if (busy) 0.6f else 1f
        saveBtn.text = context.getString(if (busy) R.string.common_saving else R.string.common_save)
    }

    private fun resolveStatusBadge(): BadgeStyle {
        if (isDmLike) {
            return when (selectedMute) {
                null -> BadgeStyle(context.getString(R.string.notif_badge_on), C_ACTIVE, C_LAVENDER, C_ACCENT)
                "1h" -> BadgeStyle(context.getString(R.string.notif_badge_1h), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
                "8h" -> BadgeStyle(context.getString(R.string.notif_badge_8h), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
                "24h" -> BadgeStyle(context.getString(R.string.notif_badge_24h), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
                KEEP_TIMED -> BadgeStyle(context.getString(R.string.notif_badge_timed), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
                else -> BadgeStyle(context.getString(R.string.notif_badge_off), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
            }
        }
        val effective = selectedLevel ?: spaceDefaultLevel
        return when {
            spaceMuted -> BadgeStyle(context.getString(R.string.notif_badge_space_muted), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
            selectedMute != null -> BadgeStyle(muteBadgeLabel(selectedMute), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
            effective == "nothing" -> BadgeStyle(context.getString(R.string.notif_level_nothing_title), C_ERR_BG, C_ERR_FG, C_ERR_BORDER)
            effective == "all" -> BadgeStyle(context.getString(R.string.notif_badge_all), C_ACTIVE, C_LAVENDER, C_ACCENT)
            else -> BadgeStyle(context.getString(R.string.notif_level_mentions_title), C_SURFACE, C_LAVENDER, C_PURPLE_BORDER)
        }
    }

    private fun buildRadioRow(key: String?, title: String, desc: String, onClick: () -> Unit): RadioRow {
        val titleView = label(title, C_TEXT, 14.5f, true)
        val descView = label(desc, C_MUTED, 12f, false)
        val dot = View(context).apply {
            background = oval(C_LAVENDER, Color.TRANSPARENT, 0f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val ring = FrameLayout(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(dot, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(titleView)
            addView(descView, lp(2))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(13), dp(10), dp(13), dp(10))
            isClickable = true
            isFocusable = true
            setButtonRole(this)
            setOnClickListener { onClick() }
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(ring, LinearLayout.LayoutParams(dp(20), dp(20)))
        }
        return RadioRow(key, card, titleView, descView, ring, dot)
    }

    private fun setButtonRole(view: View) {
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }

    private fun setupBtn(v: TextView, text: String, fg: Int, bg: Int, stroke: Int, click: () -> Unit) = v.apply {
        this.text = text
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(46)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isClickable = true
        isFocusable = true
        setButtonRole(this)
        setOnClickListener { click() }
        background = RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), box(bg, 12f, stroke, 1f), box(Color.WHITE, 12f, Color.TRANSPARENT, 0f))
    }

    private fun label(s: String, color: Int, sp: Float, bold: Boolean) = TextView(context).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun box(fill: Int, r: Float, stroke: Int, sw: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dpF(r)
        if (stroke != Color.TRANSPARENT && sw > 0f) setStroke(dpF(sw).toInt().coerceAtLeast(1), stroke)
    }

    private fun oval(fill: Int, stroke: Int, sw: Float) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (stroke != Color.TRANSPARENT && sw > 0f) setStroke(dpF(sw).toInt().coerceAtLeast(1), stroke)
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(top)
    }

    private fun dp(v: Int) = (v * density).toInt()
    private fun dpF(v: Float) = v * density

    private fun formatUntil(epochMs: Long): String =
        SimpleDateFormat(context.getString(R.string.notif_until_format), AppSettingsStore.currentLocale(context)).format(Date(epochMs))

    private fun levelLabel(level: String): String = when (level) {
        "all" -> context.getString(R.string.notif_level_all_title)
        "nothing" -> context.getString(R.string.notif_level_nothing_title)
        else -> context.getString(R.string.notif_level_mentions_title)
    }

    private fun muteBadgeLabel(mute: String?): String = when (mute) {
        "1h" -> context.getString(R.string.notif_badge_1h)
        "8h" -> context.getString(R.string.notif_badge_8h)
        "24h" -> context.getString(R.string.notif_badge_24h)
        KEEP_TIMED -> context.getString(R.string.notif_badge_timed)
        else -> context.getString(R.string.notif_badge_off)
    }

    private companion object {
        const val KEEP_TIMED = "__keep_timed__"
        val MUTE_CHIPS = listOf<Pair<String?, Int>>(
            null to R.string.notif_chip_off,
            "1h" to R.string.notif_chip_1h,
            "8h" to R.string.notif_chip_8h,
            "24h" to R.string.notif_chip_24h,
            "indefinite" to R.string.notif_chip_forever,
        )
        val C_CARD = 0xFF1A1A23.toInt()
        val C_CARD_BORDER = 0xFF35304A.toInt()
        val C_INPUT = 0xFF111118.toInt()
        val C_ROW = 0xFF20202C.toInt()
        val C_SURFACE = 0xFF252530.toInt()
        val C_STROKE = 0xFF343440.toInt()
        val C_PURPLE_WELL = 0xFF26233D.toInt()
        val C_PURPLE_BORDER = 0xFF453C6B.toInt()
        val C_ACTIVE = 0xFF302951.toInt()
        val C_ACTIVE_CHIP = 0xFF3B3165.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt()
        val C_ACCENT_STROKE = 0xFF9385FA.toInt()
        val C_LAVENDER = 0xFFC4B5FD.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt()
        val C_TEXT_SOFT = 0xFFD8D8DE.toInt()
        val C_SELECTED_TEXT = 0xFFF3EEFF.toInt()
        val C_MUTED = 0xFFA0A0AA.toInt()
        val C_ERR_BG = 0xFF2B1A22.toInt()
        val C_ERR_BORDER = 0xFF66303E.toInt()
        val C_ERR_FG = 0xFFFDA4AF.toInt()
    }
}

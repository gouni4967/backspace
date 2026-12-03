package com.backspace.mobile

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal class VoiceRoomSheet(
    private val context: Context, title: String, private val onJoin: () -> Unit,
    private val onLeave: () -> Unit, private val onMute: () -> Unit, private val onChat: () -> Unit,
    private val onToggleRemoteMicsMute: () -> Unit = {},
    private val onDismiss: () -> Unit = {},
) {
    private val dialog = Dialog(context)
    private var isJoined = false; private var isConnecting = false; private var isJoinable = true
    private val statusBadge = label(11f, "#C4B5FD", true).apply { setPadding(dp(10), dp(4), dp(10), dp(4)) }
    private val attendeeTitle = label(13f, "#D8E2EB", true)
    private val attendeeBody = label(13f, "#95A4B3").apply { setPadding(0, dp(6), 0, dp(8)); setLineSpacing(dp(3).toFloat(), 1f) }
    private val micHint = label(12f, "#C4B5FD", true)
    private val errorBanner = label(12f, "#FDA4AF").apply {
        background = rect("#331A20", "#5C2833", 10); setPadding(dp(12), dp(9), dp(12), dp(9))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        visibility = View.GONE
    }
    private val muteBtn = controlBtn { if (!isConnecting) onMute() }
    private val remoteMicMuteBtn = ImageButton(context).apply {
        setImageResource(R.drawable.ic_headphones)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#D6E0EA"))
        contentDescription = context.getString(R.string.voice_mute_remote_mics_desc)
        scaleType = ImageView.ScaleType.CENTER
        minimumWidth = dp(50)
        minimumHeight = dp(50)
        setPadding(0, 0, 0, 0)
        visibility = View.GONE
        setOnClickListener { if (!isConnecting && isJoined) onToggleRemoteMicsMute() }
    }
    private val joinBtn = controlBtn { if (!isConnecting) if (isJoined) onLeave() else if (isJoinable) onJoin() }
    private val chatBtn = controlBtn { if (!isConnecting) onChat() }

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; background = rect("#1A1A23", "#252530", 22, topOnly = true)
            setPadding(dp(20), dp(12), dp(20), dp(24))
            addView(View(context).apply {
                background = rect("#3A4652", r = 3); layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14) }
            })
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label(11f, "#C4B5FD", true).apply { text = context.getString(R.string.voice_room_eyebrow); letterSpacing = 0.06f; layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) })
                addView(statusBadge)
            })
            addView(label(20f, "#F3F7FA", true).apply {
                text = title.trim().ifEmpty { context.getString(R.string.voice_room_default) }; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(8), 0, dp(14))
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; background = rect("#1B2128", "#27313C", 14); setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(attendeeTitle); addView(attendeeBody); addView(micHint)
            })
            addView(errorBanner)
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) }
                addView(muteBtn, btnLp(0, dp(6)))
                addView(remoteMicMuteBtn, LinearLayout.LayoutParams(dp(50), dp(50)).apply { rightMargin = dp(6) })
                addView(joinBtn, btnLp(dp(3), dp(3)))
                addView(chatBtn, btnLp(dp(6), 0))
            })
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, WRAP_CONTENT); setGravity(Gravity.BOTTOM); setDimAmount(0.6f)
        }
        dialog.setOnDismissListener { onDismiss() }
        render(joined = false, connecting = false, muted = false, participants = emptyList(), canJoin = true)
    }

    fun show() { if (!dialog.isShowing) dialog.show() }
    fun dismiss() { if (dialog.isShowing) dialog.dismiss() }

    fun render(
        joined: Boolean, connecting: Boolean, muted: Boolean,
        participants: List<String>, canJoin: Boolean, error: String? = null,
        presenceSynced: Boolean = false,
        remoteMicsMuted: Boolean = false,
    ) {
        isJoined = joined; isConnecting = connecting; isJoinable = canJoin
        val members = participants.filter { it.isNotBlank() }
        val (badge, bBg, bFg, bStroke) = when {
            connecting -> listOf(context.getString(R.string.voice_badge_connecting), "#232B34", "#CBD5E1", "#384554")
            joined -> listOf(context.getString(R.string.voice_badge_joined), "#302951", "#C4B5FD", "#5F4FD0")
            else -> listOf(context.getString(R.string.voice_badge_prejoin), "#1F262E", "#9BA8B7", "#303B47")
        }
        statusBadge.apply { text = badge; setTextColor(Color.parseColor(bFg)); background = rect(bBg, bStroke, 99) }
        when {
            members.isNotEmpty() -> {
                attendeeTitle.text = context.getString(if (joined) R.string.voice_attendees_joined else R.string.voice_attendees_confirmed, members.size)
                attendeeBody.text = members.joinToString(" · ")
            }
            connecting -> { attendeeTitle.text = context.getString(R.string.voice_preparing); attendeeBody.text = context.getString(R.string.voice_connecting_room) }
            joined -> { attendeeTitle.text = context.getString(R.string.voice_badge_joined); attendeeBody.text = context.getString(R.string.voice_no_other_participants) }
            else -> {
                attendeeTitle.text = context.getString(R.string.voice_attendees_status)
                attendeeBody.text = context.getString(if (presenceSynced) R.string.voice_no_active_members else R.string.voice_join_to_see_members)
            }
        }
        micHint.text = context.getString(if (joined) { if (muted) R.string.voice_mic_muted_live else R.string.voice_mic_on_live } else { if (muted) R.string.voice_mic_muted_prejoin else R.string.voice_mic_on_prejoin })
        micHint.setTextColor(Color.parseColor(if (muted) "#FBBF24" else "#C4B5FD"))
        errorBanner.visibility = if (error.isNullOrBlank()) View.GONE else View.VISIBLE
        errorBanner.text = error.orEmpty()
        styleBtn(muteBtn, context.getString(if (muted) R.string.voice_unmute else R.string.voice_mute), if (muted) "#28333D" else "#1B2229", if (muted) "#F8FAFC" else "#D6E0EA", if (muted) "#C4B5FD" else "#313D4A", !connecting)
        remoteMicMuteBtn.visibility = if (joined) View.VISIBLE else View.GONE
        remoteMicMuteBtn.setImageResource(
            if (remoteMicsMuted) R.drawable.ic_headphones_off else R.drawable.ic_headphones,
        )
        remoteMicMuteBtn.imageTintList = ColorStateList.valueOf(
            Color.parseColor(if (remoteMicsMuted) "#F8FAFC" else "#D6E0EA"),
        )
        remoteMicMuteBtn.background = rect(
            if (remoteMicsMuted) "#28333D" else "#1B2229",
            if (remoteMicsMuted) "#C4B5FD" else "#313D4A",
            14,
        )
        remoteMicMuteBtn.contentDescription = context.getString(
            if (remoteMicsMuted) R.string.voice_unmute_remote_mics_desc else R.string.voice_mute_remote_mics_desc,
        )
        remoteMicMuteBtn.isSelected = remoteMicsMuted
        remoteMicMuteBtn.isEnabled = joined && !connecting
        remoteMicMuteBtn.alpha = if (joined && !connecting) 1f else 0.45f
        when {
            connecting -> styleBtn(joinBtn, context.getString(R.string.voice_badge_connecting), "#3B3165", "#E9E1FF", "#5F4FD0", false)
            joined -> styleBtn(joinBtn, context.getString(R.string.voice_leave), "#C93B4B", "#FFFFFF", null, true)
            else -> styleBtn(joinBtn, context.getString(if (canJoin) R.string.voice_join else R.string.voice_cannot_join), "#7C6CF6", "#0B0B10", null, canJoin)
        }
        styleBtn(chatBtn, context.getString(R.string.voice_room_chat), "#1B2229", "#D6E0EA", "#313D4A", !connecting)
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
    private fun label(sp: Float, hex: String, bold: Boolean = false) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(Color.parseColor(hex)); if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun controlBtn(onClick: () -> Unit) = label(13f, "#F3F7FA", true).apply {
        gravity = Gravity.CENTER; minHeight = dp(50); setPadding(dp(8), dp(12), dp(8), dp(12))
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setOnClickListener { onClick() }
    }
    private fun btnLp(l: Int, r: Int) = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = l; rightMargin = r }
    private fun styleBtn(v: TextView, text: String, fill: String, fg: String, stroke: String?, enabled: Boolean) {
        v.text = text; v.contentDescription = text; v.setTextColor(Color.parseColor(fg))
        v.background = rect(fill, stroke, 14); v.isEnabled = enabled; v.alpha = if (enabled) 1f else 0.45f
    }
    private fun rect(fill: String, stroke: String? = null, r: Int = 14, topOnly: Boolean = false) = GradientDrawable().apply {
        setColor(Color.parseColor(fill)); val px = dp(r).toFloat()
        if (topOnly) cornerRadii = floatArrayOf(px, px, px, px, 0f, 0f, 0f, 0f) else cornerRadius = px
        if (stroke != null) setStroke(dp(1).coerceAtLeast(1), Color.parseColor(stroke))
    }
}

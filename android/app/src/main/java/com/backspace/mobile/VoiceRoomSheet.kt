package com.backspace.mobile

import android.app.Dialog
import android.content.Context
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
import android.widget.LinearLayout
import android.widget.TextView

internal class VoiceRoomSheet(
    private val context: Context, title: String, private val onJoin: () -> Unit,
    private val onLeave: () -> Unit, private val onMute: () -> Unit, private val onChat: () -> Unit,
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
                addView(label(11f, "#C4B5FD", true).apply { text = "BACKSPACE · 음성 공간"; letterSpacing = 0.06f; layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) })
                addView(statusBadge)
            })
            addView(label(20f, "#F3F7FA", true).apply {
                text = title.trim().ifEmpty { "음성 공간" }; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(8), 0, dp(14))
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; background = rect("#1B2128", "#27313C", 14); setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(attendeeTitle); addView(attendeeBody); addView(micHint)
            })
            addView(errorBanner)
            addView(LinearLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) }
                addView(muteBtn, btnLp(0, dp(6))); addView(joinBtn, btnLp(dp(3), dp(3))); addView(chatBtn, btnLp(dp(6), 0))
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
    ) {
        isJoined = joined; isConnecting = connecting; isJoinable = canJoin
        val members = participants.filter { it.isNotBlank() }
        val (badge, bBg, bFg, bStroke) = when {
            connecting -> listOf("연결 중", "#232B34", "#CBD5E1", "#384554")
            joined -> listOf("참여 중", "#302951", "#C4B5FD", "#5F4FD0")
            else -> listOf("참여 전", "#1F262E", "#9BA8B7", "#303B47")
        }
        statusBadge.apply { text = badge; setTextColor(Color.parseColor(bFg)); background = rect(bBg, bStroke, 99) }
        when {
            members.isNotEmpty() -> {
                attendeeTitle.text = if (joined) "함께 있는 사람 · ${members.size}명" else "확인된 참여자 · ${members.size}명"
                attendeeBody.text = members.joinToString(" · ")
            }
            connecting -> { attendeeTitle.text = "연결 준비 중"; attendeeBody.text = "음성 공간에 연결하고 있어요." }
            joined -> { attendeeTitle.text = "참여 중"; attendeeBody.text = "표시할 다른 참여자가 아직 없어요." }
            else -> {
                attendeeTitle.text = "참여자 현황"
                attendeeBody.text = if (presenceSynced) "현재 참여 중인 멤버가 없어요." else "입장 후 현재 참여 중인 멤버를 확인할 수 있어요."
            }
        }
        micHint.text = if (joined) { if (muted) "내 마이크 음소거됨" else "내 마이크 켜짐" } else { if (muted) "입장 전 음소거 켜짐" else "입장 시 마이크 켜짐" }
        micHint.setTextColor(Color.parseColor(if (muted) "#FBBF24" else "#C4B5FD"))
        errorBanner.visibility = if (error.isNullOrBlank()) View.GONE else View.VISIBLE
        errorBanner.text = error.orEmpty()
        styleBtn(muteBtn, if (muted) "음소거 해제" else "음소거", if (muted) "#28333D" else "#1B2229", if (muted) "#F8FAFC" else "#D6E0EA", if (muted) "#C4B5FD" else "#313D4A", !connecting)
        when {
            connecting -> styleBtn(joinBtn, "연결 중", "#3B3165", "#E9E1FF", "#5F4FD0", false)
            joined -> styleBtn(joinBtn, "나가기", "#C93B4B", "#FFFFFF", null, true)
            else -> styleBtn(joinBtn, if (canJoin) "참여하기" else "참여 불가", "#7C6CF6", "#0B0B10", null, canJoin)
        }
        styleBtn(chatBtn, "방 채팅", "#1B2229", "#D6E0EA", "#313D4A", !connecting)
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

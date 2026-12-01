package com.backspace.mobile

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.backspace.mobile.voice.VoiceParticipant
import com.backspace.mobile.voice.VoicePhase
import com.backspace.mobile.voice.VoiceUiState

internal class ActiveVoicePane(
    private val act: AppCompatActivity,
    private val onToggleMute: () -> Unit,
    private val onHangUp: () -> Unit,
    private val onOpenChat: () -> Unit,
    private val onVisibilityChanged: () -> Unit,
) : LinearLayout(act) {

    private val backCb = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = close()
    }

    private val titleView = label(20f, COLOR_TEXT, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val statusBadge = label(11f, COLOR_LAVENDER, bold = true).apply {
        setPadding(dp(10), dp(5), dp(10), dp(5))
    }
    private val statusBanner = label(12f, COLOR_MUTED).apply {
        setPadding(dp(12), dp(9), dp(12), dp(9))
        visibility = GONE
    }
    private val tilesContainer = LinearLayout(act).apply {
        orientation = VERTICAL
        setPadding(0, dp(8), 0, dp(12))
    }
    private val muteBtn = dockButton { onToggleMute() }
    private val chatBtn = dockButton { onOpenChat() }
    private val hangUpBtn = dockButton { onHangUp() }

    init {
        orientation = VERTICAL
        setBackgroundColor(COLOR_BG)
        setPadding(dp(14), dp(12), dp(14), dp(14))
        elevation = dp(12).toFloat()
        isClickable = true
        isFocusable = true
        visibility = GONE
        act.onBackPressedDispatcher.addCallback(act, backCb)

        val minimizeBtn = label(16f, COLOR_TEXT, bold = true).apply {
            text = "↓"
            gravity = Gravity.CENTER
            contentDescription = "음성 화면 최소화"
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            setOnClickListener { close() }
        }
        val titleCol = LinearLayout(act).apply {
            orientation = VERTICAL
            addView(label(11f, COLOR_LAVENDER, bold = true).apply {
                text = "BACKSPACE · 음성 채널"
                letterSpacing = 0.06f
            })
            addView(titleView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        val topBar = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(minimizeBtn, LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) })
            addView(titleCol, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(statusBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        val scroll = ScrollView(act).apply {
            isFillViewport = true
            addView(tilesContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val dock = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rect(COLOR_CARD, COLOR_STROKE, 18)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            addView(muteBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(chatBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(hangUpBtn, LayoutParams(0, WRAP_CONTENT, 1f))
        }

        addView(topBar, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        addView(statusBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        addView(scroll, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(dock, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    fun open() {
        if (visibility == VISIBLE) return
        visibility = VISIBLE
        backCb.isEnabled = true
        onVisibilityChanged()
    }

    fun close() {
        if (visibility == GONE) return
        visibility = GONE
        backCb.isEnabled = false
        onVisibilityChanged()
    }

    private data class Badge(val text: String, val fill: Int, val foreground: Int, val stroke: Int)

    fun render(
        state: VoiceUiState,
        tiles: List<VoiceParticipant>,
        prejoinNames: List<String>,
        canOpenChat: Boolean,
    ) {
        titleView.text = state.channelName?.takeIf { it.isNotBlank() } ?: "음성 채널"
        val (badgeText, badgeFill, badgeFg, badgeStroke) = when (state.phase) {
            VoicePhase.CONNECTING -> Badge("연결 중", COLOR_SURFACE, COLOR_TEXT, COLOR_STROKE)
            VoicePhase.CONNECTED -> Badge("참여 중 · ${tiles.size.coerceAtLeast(1)}명", COLOR_ACTIVE, COLOR_LAVENDER, COLOR_ACCENT)
            VoicePhase.RECONNECTING -> Badge("재연결 중", COLOR_WARN_BG, COLOR_WARN, COLOR_WARN)
            VoicePhase.ERROR -> Badge("연결 오류", COLOR_ERR_BG, COLOR_ERR_FG, COLOR_DANGER)
            VoicePhase.IDLE -> Badge("대기", COLOR_SURFACE, COLOR_MUTED, COLOR_STROKE)
        }
        statusBadge.text = badgeText
        statusBadge.setTextColor(badgeFg)
        statusBadge.background = rect(badgeFill, badgeStroke, 99)

        val bannerMsg = state.message?.takeIf { it.isNotBlank() }
        if (bannerMsg != null) {
            val isErr = state.phase == VoicePhase.ERROR
            statusBanner.text = bannerMsg
            statusBanner.setTextColor(if (isErr) COLOR_ERR_FG else COLOR_LAVENDER)
            statusBanner.background = rect(if (isErr) COLOR_ERR_BG else COLOR_CARD, if (isErr) COLOR_DANGER else COLOR_STROKE, 12)
            statusBanner.visibility = VISIBLE
        } else {
            statusBanner.visibility = GONE
        }

        tilesContainer.removeAllViews()
        if (tiles.isEmpty()) {
            val placeholder = LinearLayout(act).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                background = rect(COLOR_CARD, COLOR_STROKE, 18)
                setPadding(dp(20), dp(28), dp(20), dp(28))
                addView(label(15f, COLOR_TEXT, bold = true).apply {
                    gravity = Gravity.CENTER
                    text = when (state.phase) {
                        VoicePhase.CONNECTING -> "음성 채널에 연결하는 중..."
                        VoicePhase.ERROR -> "음성 연결에 실패했습니다"
                        else -> "참여자를 불러오는 중..."
                    }
                })
                if (prejoinNames.isNotEmpty()) {
                    addView(label(13f, COLOR_MUTED).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(8), 0, 0)
                        text = "확인된 참여자 · ${prejoinNames.joinToString(", ")}"
                    })
                }
            }
            tilesContainer.addView(placeholder, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        } else {
            val cols = if (tiles.size == 1) 1 else 2
            tiles.chunked(cols).forEach { rowItems ->
                val row = LinearLayout(act).apply { orientation = HORIZONTAL }
                rowItems.forEachIndexed { idx, p ->
                    row.addView(
                        buildParticipantTile(p),
                        LayoutParams(0, dp(164), 1f).apply {
                            if (idx > 0) marginStart = dp(10)
                        },
                    )
                }
                if (cols == 2 && rowItems.size == 1) {
                    row.addView(View(act), LayoutParams(0, dp(164), 1f).apply { marginStart = dp(10) })
                }
                tilesContainer.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            }
        }

        val connected = state.phase == VoicePhase.CONNECTED || state.phase == VoicePhase.RECONNECTING
        styleDockButton(
            muteBtn,
            text = if (state.muted) "음소거 해제" else "음소거",
            fill = if (state.muted) COLOR_ACTIVE else COLOR_SURFACE,
            fg = if (state.muted) COLOR_LAVENDER else COLOR_TEXT,
            stroke = if (state.muted) COLOR_ACCENT else COLOR_STROKE,
            enabled = connected,
        )
        styleDockButton(
            chatBtn,
            text = "채팅",
            fill = COLOR_SURFACE,
            fg = COLOR_TEXT,
            stroke = COLOR_STROKE,
            enabled = canOpenChat && state.phase != VoicePhase.ERROR,
        )
        styleDockButton(
            hangUpBtn,
            text = if (state.phase == VoicePhase.ERROR) "닫기" else "나가기",
            fill = COLOR_DANGER,
            fg = Color.WHITE,
            stroke = null,
            enabled = true,
        )
    }

    private fun buildParticipantTile(p: VoiceParticipant): View {
        val speaking = p.isSpeaking && !p.isMuted
        val statusText = when {
            p.isMuted -> "음소거"
            speaking -> "말하는 중"
            else -> "마이크 켜짐"
        }
        val statusColor = when {
            p.isMuted -> COLOR_WARN
            speaking -> COLOR_SPEAKING
            else -> COLOR_MUTED
        }
        val initials = p.name.trim().take(2).uppercase().ifEmpty { "?" }
        val avatar = label(20f, COLOR_TEXT, bold = true).apply {
            text = initials
            gravity = Gravity.CENTER
            background = rect(
                fill = if (speaking) COLOR_ACTIVE else COLOR_AVATAR,
                stroke = if (speaking) COLOR_SPEAKING else COLOR_STROKE,
                radiusDp = 28,
                strokeDp = if (speaking) 2 else 1,
            )
        }
        val nameRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            addView(label(14f, COLOR_TEXT, bold = true).apply {
                text = p.name
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (p.isLocal) {
                addView(label(10f, COLOR_LAVENDER, bold = true).apply {
                    text = "나"
                    background = rect(COLOR_ACTIVE, COLOR_ACCENT, 8)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) })
            }
        }
        return LinearLayout(act).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = rect(
                fill = if (speaking) COLOR_TILE_SPEAKING else COLOR_CARD,
                stroke = if (speaking) COLOR_ACCENT else COLOR_STROKE,
                radiusDp = 18,
                strokeDp = if (speaking) 2 else 1,
            )
            contentDescription = "${p.name}${if (p.isLocal) " (나)" else ""}, $statusText"
            addView(avatar, LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(10) })
            addView(nameRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(label(12f, statusColor, bold = speaking || p.isMuted).apply {
                text = statusText
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            })
        }
    }

    private fun dockButton(onClick: () -> Unit) = label(13f, COLOR_TEXT, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(50)
        setPadding(dp(8), dp(12), dp(8), dp(12))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { if (isEnabled) onClick() }
    }

    private fun styleDockButton(v: TextView, text: String, fill: Int, fg: Int, stroke: Int?, enabled: Boolean) {
        v.text = text
        v.contentDescription = text
        v.setTextColor(fg)
        v.background = rect(fill, stroke, 14)
        v.isEnabled = enabled
        v.alpha = if (enabled) 1f else 0.45f
    }

    private fun label(sp: Float, color: Int, bold: Boolean = false) = TextView(act).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun rect(fill: Int, stroke: Int? = null, radiusDp: Int = 14, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
    }

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private companion object {
        val COLOR_BG = Color.parseColor("#0B0B10")
        val COLOR_CARD = Color.parseColor("#1A1A23")
        val COLOR_SURFACE = Color.parseColor("#252530")
        val COLOR_STROKE = Color.parseColor("#343440")
        val COLOR_ACCENT = Color.parseColor("#7C6CF6")
        val COLOR_LAVENDER = Color.parseColor("#C4B5FD")
        val COLOR_ACTIVE = Color.parseColor("#302951")
        val COLOR_AVATAR = Color.parseColor("#3B3165")
        val COLOR_TILE_SPEAKING = Color.parseColor("#211C36")
        val COLOR_SPEAKING = Color.parseColor("#34D399")
        val COLOR_DANGER = Color.parseColor("#C93B4B")
        val COLOR_WARN = Color.parseColor("#FBBF24")
        val COLOR_WARN_BG = Color.parseColor("#2D2518")
        val COLOR_ERR_BG = Color.parseColor("#331A20")
        val COLOR_ERR_FG = Color.parseColor("#FDA4AF")
        val COLOR_TEXT = Color.parseColor("#EFEFEF")
        val COLOR_MUTED = Color.parseColor("#A0A0AA")
    }
}

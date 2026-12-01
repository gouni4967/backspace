package com.backspace.mobile

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.backspace.mobile.voice.RemoteAudioMix
import com.backspace.mobile.voice.RemoteAudioTrackType
import com.backspace.mobile.voice.ScreenShareVideoState
import com.backspace.mobile.voice.VoiceParticipant
import com.backspace.mobile.voice.VoicePhase
import com.backspace.mobile.voice.VoiceScreenShareTile
import com.backspace.mobile.voice.VoiceSessionService
import com.backspace.mobile.voice.VoiceUiState
import io.livekit.android.renderer.TextureViewRenderer

internal class ActiveVoicePane(
    private val act: AppCompatActivity,
    private val onToggleMute: () -> Unit,
    private val onHangUp: () -> Unit,
    private val onOpenChat: () -> Unit,
    private val onVisibilityChanged: () -> Unit,
    private val onRemoteAudioMixChanged: (String, RemoteAudioTrackType, Int, Boolean) -> Unit,
) : LinearLayout(act) {

    private val backCb = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = close()
    }

    private var renderedSessionId: Long = 0L
    private val screenShareHolders = LinkedHashMap<String, ScreenShareTileHolder>()
    private var activeMicDialog: MicVolumeDialogHolder? = null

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
    private val screenShareHeader = label(12f, COLOR_LAVENDER, bold = true).apply {
        setPadding(dp(2), dp(2), dp(2), dp(8))
        visibility = GONE
    }
    private val screenShareContainer = LinearLayout(act).apply {
        orientation = VERTICAL
        visibility = GONE
    }
    private val participantsHeader = label(12f, COLOR_MUTED, bold = true).apply {
        setPadding(dp(2), dp(4), dp(2), dp(8))
        visibility = GONE
    }
    private val tilesContainer = LinearLayout(act).apply {
        orientation = VERTICAL
    }
    private val scrollContent = LinearLayout(act).apply {
        orientation = VERTICAL
        setPadding(0, dp(8), 0, dp(12))
        addView(screenShareHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(screenShareContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(participantsHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(tilesContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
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
            addView(scrollContent, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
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
        dismissMicDialog()
        releaseRenderers()
        if (visibility == GONE) return
        visibility = GONE
        backCb.isEnabled = false
        onVisibilityChanged()
    }

    fun releaseRenderers() {
        screenShareHolders.values.forEach { it.detachAndReleaseRenderer() }
        screenShareHolders.clear()
        screenShareContainer.removeAllViews()
        screenShareContainer.visibility = GONE
        screenShareHeader.visibility = GONE
        renderedSessionId = 0L
    }

    fun dispose() {
        dismissMicDialog()
        releaseRenderers()
    }

    override fun onDetachedFromWindow() {
        dispose()
        super.onDetachedFromWindow()
    }

    private data class Badge(val text: String, val fill: Int, val foreground: Int, val stroke: Int)

    fun render(
        state: VoiceUiState,
        tiles: List<VoiceParticipant>,
        screenShares: List<VoiceScreenShareTile>,
        prejoinNames: List<String>,
        canOpenChat: Boolean,
    ) {
        titleView.text = state.channelName?.takeIf { it.isNotBlank() } ?: "음성 채널"
        val (badgeText, badgeFill, badgeFg, badgeStroke) = when (state.phase) {
            VoicePhase.CONNECTING -> Badge("연결 중", COLOR_SURFACE, COLOR_TEXT, COLOR_STROKE)
            VoicePhase.CONNECTED -> {
                val shareSuffix = if (screenShares.isNotEmpty()) " · 공유 ${screenShares.size}" else ""
                Badge("참여 중 · ${tiles.size.coerceAtLeast(1)}명$shareSuffix", COLOR_ACTIVE, COLOR_LAVENDER, COLOR_ACCENT)
            }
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

        syncScreenShareTiles(state.sessionId, screenShares)
        participantsHeader.text = "참여자 · ${tiles.size}명"
        participantsHeader.visibility = if (screenShares.isNotEmpty() && tiles.isNotEmpty()) VISIBLE else GONE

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
                        LayoutParams(0, MATCH_PARENT, 1f).apply {
                            if (idx > 0) marginStart = dp(10)
                        },
                    )
                }
                if (cols == 2 && rowItems.size == 1) {
                    row.addView(View(act), LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(10) })
                }
                tilesContainer.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            }
        }
        syncActiveMicDialog(tiles)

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

    private fun syncScreenShareTiles(sessionId: Long, screenShares: List<VoiceScreenShareTile>) {
        if (sessionId == 0L || screenShares.isEmpty()) {
            if (screenShareHolders.isNotEmpty() || screenShareContainer.childCount > 0) {
                releaseRenderers()
            } else {
                renderedSessionId = sessionId
            }
            return
        }
        if (renderedSessionId != 0L && renderedSessionId != sessionId) {
            releaseRenderers()
        }
        renderedSessionId = sessionId

        val incomingKeys = screenShares.mapTo(HashSet()) { it.key }
        val iterator = screenShareHolders.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in incomingKeys) {
                entry.value.detachAndReleaseRenderer()
                screenShareContainer.removeView(entry.value.root)
                iterator.remove()
            }
        }

        screenShareHeader.text = "화면 공유 · ${screenShares.size}개"
        screenShareHeader.visibility = VISIBLE
        screenShareContainer.visibility = VISIBLE

        screenShares.forEachIndexed { index, tile ->
            val holder = screenShareHolders.getOrPut(tile.key) { ScreenShareTileHolder(tile) }
            val currentIndex = screenShareContainer.indexOfChild(holder.root)
            if (currentIndex < 0) {
                screenShareContainer.addView(
                    holder.root,
                    index.coerceAtMost(screenShareContainer.childCount),
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) },
                )
            } else if (currentIndex != index) {
                holder.detachAndReleaseRenderer()
                screenShareContainer.removeView(holder.root)
                screenShareContainer.addView(
                    holder.root,
                    index.coerceAtMost(screenShareContainer.childCount),
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) },
                )
            }
            holder.bind(sessionId, tile)
        }
    }

    private inner class ScreenShareTileHolder(initial: VoiceScreenShareTile) {
        private var currentVolumeKey: String = initial.volumeKey
        private var currentVolumePercent: Int = initial.audioVolumePercent
        private var currentMutedLocally: Boolean = initial.audioMutedLocally
        private var isDraggingSlider: Boolean = false
        private var expanded: Boolean = false
        private var renderer: TextureViewRenderer? = null
        private var boundSessionId: Long = 0L
        private var boundTrackSid: String? = null
        private var renderFailed: Boolean = false

        private val badgeView = label(10f, Color.WHITE, bold = true).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        private val titleView = label(14f, COLOR_TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val expandBtn = label(11f, COLOR_LAVENDER, bold = true).apply {
            text = "확대"
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
            setOnClickListener {
                expanded = !expanded
                applyViewportHeight()
            }
        }
        private val statusOverlay = label(13f, COLOR_MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        private val videoBox = FrameLayout(act).apply {
            setBackgroundColor(COLOR_VIDEO_BG)
            clipChildren = true
            clipToPadding = true
            addView(statusOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        }
        private val audioPublisherMuteBadge = label(10f, COLOR_WARN, bold = true).apply {
            text = "공유자 음소거"
            background = rect(COLOR_WARN_BG, COLOR_WARN, 8)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            visibility = GONE
        }
        private val audioMuteBtn = label(11f, COLOR_TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                val nextMuted = !currentMutedLocally
                currentMutedLocally = nextMuted
                renderAudioControlsState()
                onRemoteAudioMixChanged(
                    currentVolumeKey,
                    RemoteAudioTrackType.SCREEN_SHARE_AUDIO,
                    currentVolumePercent,
                    nextMuted,
                )
            }
        }
        private val audioPercentView = label(12f, COLOR_LAVENDER, bold = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minWidth = dp(44)
        }
        private val audioSeekBar = SeekBar(act).apply {
            max = RemoteAudioMix.MAX_VOLUME_PERCENT
            progress = initial.audioVolumePercent
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> v.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    currentVolumePercent = progress
                    currentMutedLocally = false
                    renderAudioControlsState()
                    onRemoteAudioMixChanged(
                        currentVolumeKey,
                        RemoteAudioTrackType.SCREEN_SHARE_AUDIO,
                        progress,
                        false,
                    )
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isDraggingSlider = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isDraggingSlider = false
                }
            })
        }
        private val audioStatusView = label(11f, COLOR_WARN).apply {
            setPadding(0, dp(4), 0, 0)
            visibility = GONE
        }
        private val audioSection = LinearLayout(act).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            val labelRow = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(11f, COLOR_MUTED, bold = true).apply { text = "화면 공유 오디오" }, LayoutParams(0, WRAP_CONTENT, 1f))
                addView(audioPublisherMuteBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            val controlRow = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(audioMuteBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
                addView(audioSeekBar, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                addView(audioPercentView, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            addView(labelRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
            addView(controlRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(audioStatusView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        private val audioUnavailableView = label(11f, COLOR_MUTED).apply {
            text = "공유 오디오 없음 (영상만 공유 중)"
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            visibility = GONE
        }

        val root: LinearLayout = LinearLayout(act).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rect(COLOR_CARD, COLOR_STROKE, 18)
            val header = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(badgeView, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
                addView(titleView, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                addView(expandBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            addView(header, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            addView(videoBox, LayoutParams(MATCH_PARENT, normalViewportHeight()).apply { bottomMargin = dp(10) })
            addView(audioSection, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(audioUnavailableView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun bind(sessionId: Long, tile: VoiceScreenShareTile) {
            currentVolumeKey = tile.volumeKey
            titleView.text = "${tile.ownerName}의 화면 공유"
            root.contentDescription = "${tile.ownerName}의 화면 공유"
            root.background = rect(
                fill = COLOR_CARD,
                stroke = if (tile.videoState == ScreenShareVideoState.LIVE) COLOR_ACCENT else COLOR_STROKE,
                radiusDp = 18,
                strokeDp = if (tile.videoState == ScreenShareVideoState.LIVE) 2 else 1,
            )
            when (tile.videoState) {
                ScreenShareVideoState.LIVE -> {
                    badgeView.text = "LIVE"
                    badgeView.setTextColor(Color.WHITE)
                    badgeView.background = rect(COLOR_DANGER, null, 8)
                }
                ScreenShareVideoState.CONNECTING -> {
                    badgeView.text = "연결 중"
                    badgeView.setTextColor(COLOR_LAVENDER)
                    badgeView.background = rect(COLOR_ACTIVE, COLOR_ACCENT, 8)
                }
                ScreenShareVideoState.MUTED, ScreenShareVideoState.PAUSED -> {
                    badgeView.text = "일시 중지"
                    badgeView.setTextColor(COLOR_WARN)
                    badgeView.background = rect(COLOR_WARN_BG, COLOR_WARN, 8)
                }
                ScreenShareVideoState.UNSUPPORTED -> {
                    badgeView.text = if (tile.videoTrackSid == null && tile.hasAudioTrack) "오디오 공유" else "재생 불가"
                    badgeView.setTextColor(COLOR_ERR_FG)
                    badgeView.background = rect(COLOR_ERR_BG, COLOR_DANGER, 8)
                }
            }
            expandBtn.visibility = if (tile.videoTrackSid != null) VISIBLE else GONE

            val sid = tile.videoTrackSid
            val wantVideo = sessionId > 0L &&
                sid != null &&
                (tile.videoState == ScreenShareVideoState.LIVE || tile.videoState == ScreenShareVideoState.PAUSED)
            if (!wantVideo) {
                detachAndReleaseRenderer()
                renderFailed = false
            } else if (renderer == null || boundSessionId != sessionId || boundTrackSid != sid) {
                detachAndReleaseRenderer()
                val fresh = TextureViewRenderer(act)
                val attached = VoiceSessionService.attachScreenShareRenderer(sessionId, sid, fresh)
                if (attached) {
                    renderer = fresh
                    boundSessionId = sessionId
                    boundTrackSid = sid
                    renderFailed = false
                    videoBox.addView(fresh, 0, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                } else {
                    renderFailed = true
                }
            }

            if (tile.videoState == ScreenShareVideoState.LIVE && renderer != null && !renderFailed) {
                statusOverlay.visibility = GONE
            } else {
                statusOverlay.text = when {
                    renderFailed -> "이 기기에서 화면 공유 영상을 표시할 수 없습니다"
                    !tile.videoStatusMessage.isNullOrBlank() -> tile.videoStatusMessage
                    else -> "화면 공유를 불러오는 중..."
                }
                statusOverlay.visibility = VISIBLE
            }

            if (!tile.hasAudioTrack) {
                audioSection.visibility = GONE
                audioUnavailableView.visibility = VISIBLE
            } else {
                audioUnavailableView.visibility = GONE
                audioSection.visibility = VISIBLE
                audioPublisherMuteBadge.visibility = if (tile.audioMutedByPublisher) VISIBLE else GONE
                if (!isDraggingSlider) {
                    currentVolumePercent = tile.audioVolumePercent
                    currentMutedLocally = tile.audioMutedLocally
                    if (audioSeekBar.progress != tile.audioVolumePercent) {
                        audioSeekBar.progress = tile.audioVolumePercent
                    }
                    renderAudioControlsState()
                }
                audioStatusView.text = tile.audioStatusMessage.orEmpty()
                audioStatusView.visibility = if (tile.audioStatusMessage.isNullOrBlank()) GONE else VISIBLE
            }
        }

        fun detachAndReleaseRenderer() {
            val current = renderer ?: return
            renderer = null
            boundSessionId = 0L
            boundTrackSid = null
            VoiceSessionService.detachScreenShareRenderer(current, releaseRenderer = true)
            videoBox.removeView(current)
        }

        private fun renderAudioControlsState() {
            val effectivelyMuted = currentMutedLocally || currentVolumePercent <= 0
            audioMuteBtn.text = if (effectivelyMuted) "음소거됨" else "음소거"
            audioMuteBtn.setTextColor(if (effectivelyMuted) COLOR_WARN else COLOR_TEXT)
            audioMuteBtn.background = rect(
                fill = if (effectivelyMuted) COLOR_WARN_BG else COLOR_CARD,
                stroke = if (effectivelyMuted) COLOR_WARN else COLOR_STROKE,
                radiusDp = 10,
            )
            audioPercentView.text = if (effectivelyMuted) "0%" else "${currentVolumePercent}%"
            audioPercentView.setTextColor(if (effectivelyMuted) COLOR_WARN else COLOR_LAVENDER)
        }

        private fun applyViewportHeight() {
            expandBtn.text = if (expanded) "축소" else "확대"
            val lp = videoBox.layoutParams
            lp.height = if (expanded) expandedViewportHeight() else normalViewportHeight()
            videoBox.layoutParams = lp
        }

        private fun normalViewportHeight(): Int = dp(220)

        private fun expandedViewportHeight(): Int =
            (act.resources.displayMetrics.heightPixels * 0.52f).toInt().coerceAtLeast(dp(320))
    }

    private inner class MicVolumeDialogHolder(initial: VoiceParticipant) {
        val volumeKey: String = initial.volumeKey
        private var currentPercent: Int = initial.micVolumePercent
        private var currentMuted: Boolean = initial.micMutedLocally
        private var isDragging: Boolean = false

        val dialog = Dialog(act)
        private val titleText = label(16f, COLOR_TEXT, bold = true)
        private val noteText = label(12f, COLOR_MUTED).apply {
            setPadding(0, dp(4), 0, dp(14))
        }
        private val percentText = label(14f, COLOR_LAVENDER, bold = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minWidth = dp(48)
        }
        private val seekBar = SeekBar(act).apply {
            max = RemoteAudioMix.MAX_VOLUME_PERCENT
            progress = initial.micVolumePercent
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    currentPercent = progress
                    currentMuted = false
                    renderControls()
                    onRemoteAudioMixChanged(volumeKey, RemoteAudioTrackType.MICROPHONE, progress, false)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isDragging = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isDragging = false
                }
            })
        }
        private val muteBtn = dockButton {
            val nextMuted = !currentMuted
            currentMuted = nextMuted
            renderControls()
            onRemoteAudioMixChanged(volumeKey, RemoteAudioTrackType.MICROPHONE, currentPercent, nextMuted)
        }
        private val resetBtn = dockButton {
            currentPercent = RemoteAudioMix.DEFAULT_VOLUME_PERCENT
            currentMuted = false
            seekBar.progress = currentPercent
            renderControls()
            onRemoteAudioMixChanged(volumeKey, RemoteAudioTrackType.MICROPHONE, currentPercent, false)
        }
        private val closeBtn = dockButton { dialog.dismiss() }

        init {
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val card = LinearLayout(act).apply {
                orientation = VERTICAL
                background = rect(COLOR_CARD, COLOR_STROKE, 20)
                setPadding(dp(18), dp(18), dp(18), dp(18))
                val sliderRow = LinearLayout(act).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(seekBar, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                    addView(percentText, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                val actionsRow = LinearLayout(act).apply {
                    orientation = HORIZONTAL
                    addView(muteBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                    addView(resetBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                    addView(closeBtn, LayoutParams(0, WRAP_CONTENT, 1f))
                }
                addView(titleText, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(noteText, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(sliderRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })
                addView(actionsRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            val wrapper = FrameLayout(act).apply {
                setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            }
            dialog.setContentView(wrapper)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(MATCH_PARENT, WRAP_CONTENT)
                setGravity(Gravity.CENTER)
                setDimAmount(0.65f)
            }
            dialog.setOnDismissListener {
                if (activeMicDialog === this) activeMicDialog = null
            }
            sync(initial)
        }

        fun sync(participant: VoiceParticipant) {
            titleText.text = "${participant.name} · 마이크 음량"
            noteText.text = buildString {
                append("화면 공유 오디오와 별도로 이 참여자의 마이크 음량만 조절합니다.")
                if (!participant.hasMicTrack) {
                    append("\n현재 수신 중인 마이크 트랙이 없으며 설정은 다음 수신 시 자동 적용됩니다.")
                }
                if (participant.hasUnsupportedAudioTrack) {
                    append("\n알 수 없는 소스의 추가 오디오 트랙은 자동 혼합되지 않습니다.")
                }
            }
            if (!isDragging) {
                currentPercent = participant.micVolumePercent
                currentMuted = participant.micMutedLocally
                if (seekBar.progress != currentPercent) seekBar.progress = currentPercent
                renderControls()
            }
        }

        private fun renderControls() {
            val effectivelyMuted = currentMuted || currentPercent <= 0
            percentText.text = if (effectivelyMuted) "0%" else "${currentPercent}%"
            percentText.setTextColor(if (effectivelyMuted) COLOR_WARN else COLOR_LAVENDER)
            styleDockButton(
                muteBtn,
                text = if (effectivelyMuted) "음소거 해제" else "음소거",
                fill = if (effectivelyMuted) COLOR_WARN_BG else COLOR_SURFACE,
                fg = if (effectivelyMuted) COLOR_WARN else COLOR_TEXT,
                stroke = if (effectivelyMuted) COLOR_WARN else COLOR_STROKE,
                enabled = true,
            )
            styleDockButton(resetBtn, "100%", COLOR_SURFACE, COLOR_TEXT, COLOR_STROKE, true)
            styleDockButton(closeBtn, "닫기", COLOR_ACTIVE, COLOR_LAVENDER, COLOR_ACCENT, true)
        }
    }

    private fun openMicVolumeDialog(participant: VoiceParticipant) {
        if (participant.isLocal || participant.volumeKey.isBlank()) return
        dismissMicDialog()
        val holder = MicVolumeDialogHolder(participant)
        activeMicDialog = holder
        holder.dialog.show()
    }

    private fun syncActiveMicDialog(tiles: List<VoiceParticipant>) {
        val holder = activeMicDialog ?: return
        if (!holder.dialog.isShowing) {
            activeMicDialog = null
            return
        }
        val match = tiles.firstOrNull { !it.isLocal && it.volumeKey == holder.volumeKey }
        if (match == null) {
            dismissMicDialog()
        } else {
            holder.sync(match)
        }
    }

    private fun dismissMicDialog() {
        val holder = activeMicDialog ?: return
        activeMicDialog = null
        runCatching {
            if (holder.dialog.isShowing) holder.dialog.dismiss()
        }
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
            minimumHeight = dp(184)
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
            if (!p.isLocal && p.volumeKey.isNotBlank()) {
                val micMutedLocal = p.micMutedLocally || p.micVolumePercent <= 0
                val micLabel = if (micMutedLocal) "마이크 음소거" else "마이크 ${p.micVolumePercent}%"
                val micPill = label(11f, if (micMutedLocal) COLOR_WARN else COLOR_LAVENDER, bold = true).apply {
                    text = micLabel
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rect(
                        fill = when {
                            micMutedLocal -> COLOR_WARN_BG
                            p.micVolumePercent != RemoteAudioMix.DEFAULT_VOLUME_PERCENT -> COLOR_ACTIVE
                            else -> COLOR_SURFACE
                        },
                        stroke = if (micMutedLocal) COLOR_WARN else COLOR_STROKE,
                        radiusDp = 99,
                    )
                    contentDescription = "${p.name} 마이크 음량 조절 ($micLabel)"
                    setOnClickListener { openMicVolumeDialog(p) }
                }
                addView(micPill, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
                setOnClickListener { openMicVolumeDialog(p) }
            }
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
        val COLOR_VIDEO_BG = Color.parseColor("#050508")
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

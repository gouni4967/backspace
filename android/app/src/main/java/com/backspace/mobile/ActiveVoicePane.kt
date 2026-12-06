package com.backspace.mobile

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.voice.DeviceAudioShareSupport
import com.backspace.mobile.voice.LocalScreenShareAudioPhase
import com.backspace.mobile.voice.LocalScreenSharePhase
import com.backspace.mobile.voice.LocalScreenShareState
import com.backspace.mobile.voice.RemoteAudioMix
import com.backspace.mobile.voice.RemoteAudioTrackType
import com.backspace.mobile.voice.ScreenSharePolicy
import com.backspace.mobile.voice.ScreenShareQualityPreset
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
    private val onToggleRemoteMicsMute: () -> Unit = {},
    private val onHangUp: () -> Unit,
    private val onOpenChat: () -> Unit,
    private val onVisibilityChanged: () -> Unit,
    private val onRemoteAudioMixChanged: (String, RemoteAudioTrackType, Int, Boolean) -> Unit,
    private val onEnterPip: (() -> Unit)? = null,
    private val onRequestStartScreenShare: (Boolean, ScreenShareQualityPreset) -> Unit = { _, _ -> },
    private val onStopScreenShare: () -> Unit = {},
    private val onToggleScreenShareAudio: (Boolean) -> Unit = {},
    private val onToggleCamera: () -> Unit = {},
    private val onSetScreenShareWatch: (Long, String, Boolean) -> Unit = { _, _, _ -> },
    private val onFullscreenChanged: (Boolean) -> Unit = {},
) : LinearLayout(act) {

    private val backCb = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (isFullscreen) {
                exitFullscreen()
            } else {
                close()
            }
        }
    }

    private var renderedSessionId: Long = 0L
    private var currentVoicePhase: VoicePhase = VoicePhase.IDLE
    private var inPipMode: Boolean = false
    private var fullscreenShareKey: String? = null
    private var hasStatusBanner: Boolean = false
    private var hasParticipantsHeader: Boolean = false
    private var currentScreenShares: List<VoiceScreenShareTile> = emptyList()
    private var currentLocalScreenShare: LocalScreenShareState = LocalScreenShareState()
    private val screenShareHolders = LinkedHashMap<String, ScreenShareTileHolder>()
    private var activeMicDialog: MicVolumeDialogHolder? = null
    private var screenShareConfirmDialog: Dialog? = null

    val isFullscreen: Boolean
        get() = fullscreenShareKey != null && !inPipMode

    private val titleView = label(20f, COLOR_TEXT, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val statusBadge = label(11f, COLOR_LAVENDER, bold = true).apply {
        setPadding(dp(10), dp(5), dp(10), dp(5))
    }
    private val pipBtn = label(11f, COLOR_LAVENDER, bold = true).apply {
        text = act.getString(R.string.active_voice_pip_btn)
        contentDescription = act.getString(R.string.active_voice_pip_desc)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
        isClickable = true
        isFocusable = true
        visibility = GONE
        setOnClickListener { onEnterPip?.invoke() }
    }
    private val pipVoiceTitle = label(15f, COLOR_TEXT, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pipVoiceSub = label(11.5f, COLOR_LAVENDER, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pipVoiceCard = LinearLayout(act).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(COLOR_BG)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
        addView(pipVoiceTitle, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(pipVoiceSub, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
    }
    private lateinit var topBar: LinearLayout
    private lateinit var contentStage: FrameLayout
    private lateinit var scroll: ScrollView
    private lateinit var dock: LinearLayout
    private val fullscreenTitleView = label(13f, COLOR_TEXT, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = rect(COLOR_FS_PILL_BG, COLOR_FS_PILL_STROKE, 12)
    }
    private val fullscreenExitBtn = label(12.5f, Color.WHITE, bold = true).apply {
        text = act.getString(R.string.active_voice_exit_fullscreen)
        contentDescription = act.getString(R.string.active_voice_exit_fullscreen_desc)
        gravity = Gravity.CENTER
        minHeight = dp(40)
        maxLines = 1
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = rect(COLOR_FS_EXIT_BG, COLOR_ACCENT, 12)
        isClickable = true
        isFocusable = true
        setOnClickListener { exitFullscreen() }
    }
    private val fullscreenOverlayBar = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(10))
        visibility = GONE
        val titleWrap = FrameLayout(act).apply {
            addView(
                fullscreenTitleView,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL),
            )
        }
        addView(titleWrap, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        addView(fullscreenExitBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }
    private val statusBanner = label(12f, COLOR_MUTED).apply {
        setPadding(dp(12), dp(9), dp(12), dp(9))
        visibility = GONE
    }
    private val localShareBadge = label(10f, Color.WHITE, bold = true).apply {
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }
    private val localShareTitle = label(14f, COLOR_TEXT, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val localShareStopBtn = label(11f, Color.WHITE, bold = true).apply {
        text = act.getString(R.string.screen_share_stop_short)
        contentDescription = act.getString(R.string.screen_share_stop_desc)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = rect(COLOR_DANGER, null, 10)
        isClickable = true
        isFocusable = true
        setOnClickListener { onStopScreenShare() }
    }
    private val localSharePresetText = label(11.5f, COLOR_LAVENDER, bold = true).apply {
        setPadding(0, dp(8), 0, 0)
        visibility = GONE
    }
    private val localShareDetail = label(12f, COLOR_MUTED).apply {
        setPadding(0, dp(6), 0, 0)
    }
    private val localShareAudioStatus = label(11.5f, COLOR_WARN).apply {
        setPadding(0, dp(6), 0, 0)
        visibility = GONE
    }
    private val localShareAudioToggleBtn = label(11.5f, COLOR_TEXT, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
        isClickable = true
        isFocusable = true
        visibility = GONE
        setOnClickListener {
            val enableNext = !currentLocalScreenShare.isAudioActive
            onToggleScreenShareAudio(enableNext)
        }
    }
    private val localShareCard = LinearLayout(act).apply {
        orientation = VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = rect(COLOR_CARD, COLOR_ACCENT, 18, strokeDp = 2)
        visibility = GONE
        val headerRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(localShareBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(localShareTitle, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(localShareStopBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(headerRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(localSharePresetText, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(localShareDetail, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(localShareAudioStatus, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(localShareAudioToggleBtn, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }
    private val localShareNoticeBanner = label(12f, COLOR_MUTED).apply {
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
        addView(localShareCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        addView(localShareNoticeBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        addView(screenShareHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(screenShareContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(participantsHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(tilesContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val cameraBtn = dockButton { onToggleCamera() }
    private val muteBtn = dockButton { onToggleMute() }
    private val remoteMicMuteBtn = ImageButton(act).apply {
        setImageResource(R.drawable.ic_headphones)
        imageTintList = ColorStateList.valueOf(COLOR_TEXT)
        contentDescription = act.getString(R.string.voice_mute_remote_mics_desc)
        scaleType = ImageView.ScaleType.CENTER
        minimumWidth = dp(50)
        minimumHeight = dp(50)
        setPadding(0, 0, 0, 0)
        setOnClickListener { if (isEnabled) onToggleRemoteMicsMute() }
    }
    private val screenShareBtn = dockButton {
        when (currentLocalScreenShare.phase) {
            LocalScreenSharePhase.ACTIVE -> onStopScreenShare()
            LocalScreenSharePhase.STARTING -> Unit
            LocalScreenSharePhase.IDLE -> if (currentLocalScreenShare.canShare) openScreenShareConfirmDialog()
        }
    }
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
            contentDescription = act.getString(R.string.active_voice_minimize_desc)
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            setOnClickListener { close() }
        }
        val titleCol = LinearLayout(act).apply {
            orientation = VERTICAL
            addView(label(11f, COLOR_LAVENDER, bold = true).apply {
                text = act.getString(R.string.active_voice_eyebrow)
                letterSpacing = 0.06f
            })
            addView(titleView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        topBar = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(minimizeBtn, LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) })
            addView(titleCol, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(pipBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) })
            addView(statusBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        scroll = ScrollView(act).apply {
            isFillViewport = true
            addView(scrollContent, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(fullscreenOverlayBar) { v, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            v.setPadding(
                dp(14) + cutout.left,
                dp(12) + cutout.top,
                dp(14) + cutout.right,
                dp(10),
            )
            insets
        }
        contentStage = FrameLayout(act).apply {
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(fullscreenOverlayBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        }

        dock = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rect(COLOR_CARD, COLOR_STROKE, 18)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            addView(muteBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(cameraBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(remoteMicMuteBtn, LayoutParams(dp(50), dp(50)).apply { marginEnd = dp(6) })
            addView(screenShareBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(chatBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(hangUpBtn, LayoutParams(0, WRAP_CONTENT, 1f))
        }

        addView(topBar, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        addView(statusBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        addView(pipVoiceCard, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(contentStage, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(dock, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    fun setPipMode(enabled: Boolean) {
        if (inPipMode == enabled) return
        inPipMode = enabled
        if (enabled) {
            if (fullscreenShareKey != null) {
                fullscreenShareKey = null
                onFullscreenChanged(false)
            }
            dismissMicDialog()
            dismissScreenShareConfirmDialog()
        }
        applyDisplayModeLayout()
    }

    private fun enterFullscreen(shareKey: String) {
        if (inPipMode || visibility != VISIBLE) return
        val resolvedKey = ScreenSharePolicy.resolveFullscreenShareKey(
            activeFullscreenKey = shareKey,
            phase = currentVoicePhase,
            inPipMode = inPipMode,
            tiles = currentScreenShares,
        ) ?: return
        if (!screenShareHolders.containsKey(resolvedKey)) return
        val tile = currentScreenShares.firstOrNull { it.key == resolvedKey } ?: return
        val changed = fullscreenShareKey != resolvedKey
        fullscreenShareKey = resolvedKey
        dismissMicDialog()
        dismissScreenShareConfirmDialog()
        updateFullscreenOverlay(tile)
        applyDisplayModeLayout()
        if (changed) {
            onFullscreenChanged(true)
        }
    }

    fun exitFullscreen() {
        if (fullscreenShareKey == null) return
        fullscreenShareKey = null
        onFullscreenChanged(false)
        if (!inPipMode) {
            applyDisplayModeLayout()
        }
    }

    private fun updateFullscreenOverlay(tile: VoiceScreenShareTile) {
        fullscreenTitleView.text = act.getString(R.string.active_voice_user_share_title, tile.ownerName)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if ((inPipMode || isFullscreen) && h > 0 && (w != oldw || h != oldh)) {
            post { if (inPipMode || isFullscreen) applyDisplayModeLayout() }
        }
    }

    private fun immersiveViewportHeight(): Int =
        height.takeIf { it > 0 } ?: contentStage.height.takeIf { it > 0 } ?: dp(180)

    private fun applyDisplayModeLayout() {
        val hasShares = screenShareHolders.isNotEmpty()
        val activeFullscreenKey = fullscreenShareKey?.takeIf { !inPipMode && screenShareHolders.containsKey(it) }
        if (inPipMode) {
            setPadding(0, 0, 0, 0)
            setBackgroundColor(COLOR_BG)
            topBar.visibility = GONE
            statusBanner.visibility = GONE
            dock.visibility = GONE
            localShareCard.visibility = GONE
            localShareNoticeBanner.visibility = GONE
            screenShareHeader.visibility = GONE
            participantsHeader.visibility = GONE
            tilesContainer.visibility = GONE
            fullscreenOverlayBar.visibility = GONE
            scrollContent.setPadding(0, 0, 0, 0)
            val preferredIndex = ScreenSharePolicy.selectPipScreenShareIndex(currentScreenShares)
            val preferredKey = currentScreenShares.getOrNull(preferredIndex)?.key
            val hasWatchedShareHolder = preferredKey != null && screenShareHolders.containsKey(preferredKey)
            if (hasWatchedShareHolder) {
                pipVoiceCard.visibility = GONE
                contentStage.visibility = VISIBLE
                scroll.visibility = VISIBLE
                screenShareContainer.visibility = VISIBLE
                screenShareHolders.entries.forEach { (key, holder) ->
                    val showThis = key == preferredKey
                    holder.root.visibility = if (showThis) VISIBLE else GONE
                    holder.setDisplayMode(pip = true, fullscreen = false)
                }
                scroll.scrollTo(0, 0)
            } else {
                screenShareHolders.values.forEach { holder ->
                    holder.root.visibility = GONE
                    holder.setDisplayMode(pip = true, fullscreen = false)
                }
                screenShareContainer.visibility = GONE
                scroll.visibility = GONE
                contentStage.visibility = GONE
                pipVoiceCard.visibility = VISIBLE
            }
        } else if (activeFullscreenKey != null) {
            setPadding(0, 0, 0, 0)
            setBackgroundColor(COLOR_VIDEO_BG)
            topBar.visibility = GONE
            statusBanner.visibility = GONE
            dock.visibility = GONE
            pipVoiceCard.visibility = GONE
            localShareCard.visibility = GONE
            localShareNoticeBanner.visibility = GONE
            screenShareHeader.visibility = GONE
            participantsHeader.visibility = GONE
            tilesContainer.visibility = GONE
            contentStage.visibility = VISIBLE
            scroll.visibility = VISIBLE
            scrollContent.setPadding(0, 0, 0, 0)
            screenShareContainer.visibility = VISIBLE
            fullscreenOverlayBar.visibility = VISIBLE
            currentScreenShares.firstOrNull { it.key == activeFullscreenKey }?.let(::updateFullscreenOverlay)
            screenShareHolders.entries.forEach { (key, holder) ->
                val showThis = key == activeFullscreenKey
                holder.root.visibility = if (showThis) VISIBLE else GONE
                holder.setDisplayMode(pip = false, fullscreen = showThis)
            }
            scroll.scrollTo(0, 0)
        } else {
            setPadding(dp(14), dp(12), dp(14), dp(14))
            setBackgroundColor(COLOR_BG)
            topBar.visibility = VISIBLE
            statusBanner.visibility = if (hasStatusBanner) VISIBLE else GONE
            dock.visibility = VISIBLE
            pipVoiceCard.visibility = GONE
            fullscreenOverlayBar.visibility = GONE
            contentStage.visibility = VISIBLE
            scroll.visibility = VISIBLE
            scrollContent.setPadding(0, dp(8), 0, dp(12))
            participantsHeader.visibility = if (hasParticipantsHeader) VISIBLE else GONE
            tilesContainer.visibility = VISIBLE
            renderLocalScreenShareCard(currentLocalScreenShare)
            screenShareHeader.visibility = if (hasShares) VISIBLE else GONE
            screenShareContainer.visibility = if (hasShares) VISIBLE else GONE
            screenShareHolders.values.forEach { holder ->
                holder.root.visibility = VISIBLE
                holder.setDisplayMode(pip = false, fullscreen = false)
            }
        }
    }

    fun open() {
        if (visibility == VISIBLE) return
        visibility = VISIBLE
        backCb.isEnabled = true
        onVisibilityChanged()
    }

    fun close() {
        exitFullscreen()
        dismissMicDialog()
        dismissScreenShareConfirmDialog()
        releaseRenderers()
        if (visibility == GONE) return
        visibility = GONE
        backCb.isEnabled = false
        onVisibilityChanged()
    }

    fun releaseRenderers() {
        exitFullscreen()
        screenShareHolders.values.forEach { it.detachAndReleaseRenderer() }
        screenShareHolders.clear()
        currentScreenShares = emptyList()
        screenShareContainer.removeAllViews()
        screenShareContainer.visibility = GONE
        screenShareHeader.visibility = GONE
        renderedSessionId = 0L
    }

    fun dispose() {
        dismissMicDialog()
        dismissScreenShareConfirmDialog()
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
        canEnterPip: Boolean = false,
    ) {
        currentVoicePhase = state.phase
        currentLocalScreenShare = state.localScreenShare
        currentScreenShares = screenShares
        val resolvedFullscreenKey = ScreenSharePolicy.resolveFullscreenShareKey(
            activeFullscreenKey = fullscreenShareKey,
            phase = state.phase,
            inPipMode = inPipMode,
            tiles = screenShares,
        )
        if (fullscreenShareKey != null && resolvedFullscreenKey == null) {
            exitFullscreen()
        }
        val resolvedTitle = state.channelName?.takeIf { it.isNotBlank() } ?: act.getString(R.string.voice_channel_default)
        titleView.text = resolvedTitle
        pipVoiceTitle.text = resolvedTitle
        val totalSharesCount = screenShares.size + if (state.localScreenShare.isActive) 1 else 0
        val (badgeText, badgeFill, badgeFg, badgeStroke) = when (state.phase) {
            VoicePhase.CONNECTING -> Badge(act.getString(R.string.voice_badge_connecting), COLOR_SURFACE, COLOR_TEXT, COLOR_STROKE)
            VoicePhase.CONNECTED -> {
                val count = tiles.size.coerceAtLeast(1)
                val txt = if (totalSharesCount > 0) {
                    act.getString(R.string.active_voice_joined_count_shares, count, totalSharesCount)
                } else {
                    act.getString(R.string.active_voice_joined_count, count)
                }
                Badge(txt, COLOR_ACTIVE, COLOR_LAVENDER, COLOR_ACCENT)
            }
            VoicePhase.RECONNECTING -> Badge(act.getString(R.string.voice_badge_reconnecting), COLOR_WARN_BG, COLOR_WARN, COLOR_WARN)
            VoicePhase.ERROR -> Badge(act.getString(R.string.voice_badge_error), COLOR_ERR_BG, COLOR_ERR_FG, COLOR_DANGER)
            VoicePhase.IDLE -> Badge(act.getString(R.string.voice_badge_idle), COLOR_SURFACE, COLOR_MUTED, COLOR_STROKE)
        }
        statusBadge.text = badgeText
        statusBadge.setTextColor(badgeFg)
        statusBadge.background = rect(badgeFill, badgeStroke, 99)
        pipBtn.visibility = if (!inPipMode && onEnterPip != null && canEnterPip) VISIBLE else GONE
        val micSummary = act.getString(if (state.muted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on)
        pipVoiceSub.text = if (state.localScreenShare.isActive) {
            "$badgeText\n${act.getString(R.string.screen_share_active_title)}"
        } else {
            "$badgeText\n$micSummary"
        }

        val bannerMsg = state.message?.takeIf { it.isNotBlank() }
        hasStatusBanner = bannerMsg != null
        if (bannerMsg != null && !inPipMode && !isFullscreen) {
            val isErr = state.phase == VoicePhase.ERROR
            statusBanner.text = bannerMsg
            statusBanner.setTextColor(if (isErr) COLOR_ERR_FG else COLOR_LAVENDER)
            statusBanner.background = rect(if (isErr) COLOR_ERR_BG else COLOR_CARD, if (isErr) COLOR_DANGER else COLOR_STROKE, 12)
            statusBanner.visibility = VISIBLE
        } else {
            statusBanner.visibility = GONE
        }

        renderLocalScreenShareCard(state.localScreenShare)
        syncScreenShareTiles(state.sessionId, screenShares)
        val activeFullscreenKey = fullscreenShareKey
        if (activeFullscreenKey != null && !screenShareHolders.containsKey(activeFullscreenKey)) {
            exitFullscreen()
        }
        val hasAnyShareSection = screenShares.isNotEmpty() || state.localScreenShare.isActive || state.localScreenShare.isStarting
        hasParticipantsHeader = hasAnyShareSection && tiles.isNotEmpty()
        participantsHeader.text = act.getString(R.string.active_voice_participants_header, tiles.size)
        participantsHeader.visibility = if (!inPipMode && !isFullscreen && hasParticipantsHeader) VISIBLE else GONE

        tilesContainer.removeAllViews()
        if (tiles.isEmpty()) {
            val placeholder = LinearLayout(act).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                background = rect(COLOR_CARD, COLOR_STROKE, 18)
                setPadding(dp(20), dp(28), dp(20), dp(28))
                addView(label(15f, COLOR_TEXT, bold = true).apply {
                    gravity = Gravity.CENTER
                    text = act.getString(when (state.phase) {
                        VoicePhase.CONNECTING -> R.string.active_voice_connecting_msg
                        VoicePhase.ERROR -> R.string.active_voice_failed_msg
                        else -> R.string.active_voice_loading_participants
                    })
                })
                if (prejoinNames.isNotEmpty()) {
                    addView(label(13f, COLOR_MUTED).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(8), 0, 0)
                        text = act.getString(R.string.active_voice_confirmed_participants, prejoinNames.joinToString(", "))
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
        val isRoomConnected = state.phase == VoicePhase.CONNECTED
        styleDockButton(cameraBtn,
            text = act.getString(if (state.cameraEnabled) R.string.voice_camera_off else R.string.voice_camera_on),
            fill = if (state.cameraEnabled) COLOR_ACTIVE else COLOR_SURFACE,
            fg = COLOR_TEXT, stroke = COLOR_STROKE,
            enabled = !state.cameraChanging && (isRoomConnected || state.cameraEnabled),
        )
        styleDockButton(
            muteBtn,
            text = act.getString(if (state.muted) R.string.voice_unmute else R.string.voice_mute),
            fill = if (state.muted) COLOR_ACTIVE else COLOR_SURFACE,
            fg = if (state.muted) COLOR_LAVENDER else COLOR_TEXT,
            stroke = if (state.muted) COLOR_ACCENT else COLOR_STROKE,
            enabled = connected,
        )
        val remoteMicsMuted = state.remoteMicsMuted
        remoteMicMuteBtn.setImageResource(
            if (remoteMicsMuted) R.drawable.ic_headphones_off else R.drawable.ic_headphones,
        )
        remoteMicMuteBtn.imageTintList = ColorStateList.valueOf(
            if (remoteMicsMuted) COLOR_LAVENDER else COLOR_TEXT,
        )
        remoteMicMuteBtn.background = rect(
            fill = if (remoteMicsMuted) COLOR_ACTIVE else COLOR_SURFACE,
            stroke = if (remoteMicsMuted) COLOR_ACCENT else COLOR_STROKE,
            radiusDp = 14,
        )
        remoteMicMuteBtn.contentDescription = act.getString(
            if (remoteMicsMuted) R.string.voice_unmute_remote_mics_desc else R.string.voice_mute_remote_mics_desc,
        )
        remoteMicMuteBtn.isSelected = remoteMicsMuted
        remoteMicMuteBtn.isEnabled = connected
        remoteMicMuteBtn.alpha = if (connected) 1f else 0.45f
        when (state.localScreenShare.phase) {
            LocalScreenSharePhase.ACTIVE -> {
                styleDockButton(
                    screenShareBtn,
                    text = act.getString(R.string.screen_share_stop_short),
                    fill = COLOR_ACTIVE,
                    fg = COLOR_LAVENDER,
                    stroke = COLOR_ACCENT,
                    enabled = true,
                )
                screenShareBtn.contentDescription = act.getString(R.string.screen_share_stop_desc)
            }
            LocalScreenSharePhase.STARTING -> {
                styleDockButton(
                    screenShareBtn,
                    text = act.getString(R.string.screen_share_starting_short),
                    fill = COLOR_SURFACE,
                    fg = COLOR_MUTED,
                    stroke = COLOR_STROKE,
                    enabled = false,
                )
                screenShareBtn.contentDescription = act.getString(R.string.screen_share_starting_short)
            }
            LocalScreenSharePhase.IDLE -> {
                val shareAllowed = isRoomConnected && state.localScreenShare.canShare
                styleDockButton(
                    screenShareBtn,
                    text = act.getString(R.string.screen_share_start_short),
                    fill = COLOR_SURFACE,
                    fg = COLOR_TEXT,
                    stroke = COLOR_STROKE,
                    enabled = shareAllowed,
                )
                screenShareBtn.contentDescription = act.getString(
                    if (state.localScreenShare.canShare) R.string.screen_share_start_desc
                    else R.string.voice_service_screen_share_no_permission,
                )
            }
        }
        styleDockButton(
            chatBtn,
            text = act.getString(R.string.active_voice_chat),
            fill = COLOR_SURFACE,
            fg = COLOR_TEXT,
            stroke = COLOR_STROKE,
            enabled = canOpenChat && state.phase != VoicePhase.ERROR,
        )
        styleDockButton(
            hangUpBtn,
            text = act.getString(if (state.phase == VoicePhase.ERROR) R.string.common_close else R.string.voice_leave),
            fill = COLOR_DANGER,
            fg = Color.WHITE,
            stroke = null,
            enabled = true,
        )
        if (inPipMode || isFullscreen) applyDisplayModeLayout()
    }

    private fun renderLocalScreenShareCard(localShare: LocalScreenShareState) {
        if (inPipMode || isFullscreen) {
            localShareCard.visibility = GONE
            localShareNoticeBanner.visibility = GONE
            return
        }
        val audioSupported = ScreenSharePolicy.deviceAudioShareSupport(Build.VERSION.SDK_INT) ==
            DeviceAudioShareSupport.SUPPORTED_OPT_IN
        when (localShare.phase) {
            LocalScreenSharePhase.ACTIVE -> {
                localShareCard.visibility = VISIBLE
                localShareNoticeBanner.visibility = GONE
                localShareBadge.text = "LIVE"
                localShareBadge.setTextColor(Color.WHITE)
                localShareBadge.background = rect(COLOR_DANGER, null, 8)
                localShareTitle.text = act.getString(R.string.screen_share_active_title)
                localSharePresetText.text = activePresetSummary(localShare.qualityPreset)
                localSharePresetText.visibility = VISIBLE
                localShareDetail.text = when (localShare.audioPhase) {
                    LocalScreenShareAudioPhase.ACTIVE -> act.getString(R.string.screen_share_active_detail_with_audio)
                    LocalScreenShareAudioPhase.STARTING -> act.getString(R.string.screen_share_active_detail_audio_starting)
                    LocalScreenShareAudioPhase.OFF,
                    LocalScreenShareAudioPhase.UNAVAILABLE,
                    -> act.getString(R.string.screen_share_active_detail)
                }
                val audioMsg = localShare.audioStatusMessage?.takeIf { it.isNotBlank() }
                if (audioMsg != null) {
                    localShareAudioStatus.text = audioMsg
                    localShareAudioStatus.visibility = VISIBLE
                } else {
                    localShareAudioStatus.visibility = GONE
                }
                if (audioSupported) {
                    localShareAudioToggleBtn.visibility = VISIBLE
                    when (localShare.audioPhase) {
                        LocalScreenShareAudioPhase.ACTIVE -> {
                            localShareAudioToggleBtn.text = act.getString(R.string.screen_share_audio_toggle_off)
                            localShareAudioToggleBtn.setTextColor(COLOR_LAVENDER)
                            localShareAudioToggleBtn.background = rect(COLOR_ACTIVE, COLOR_ACCENT, 10)
                            localShareAudioToggleBtn.isEnabled = true
                            localShareAudioToggleBtn.alpha = 1f
                        }
                        LocalScreenShareAudioPhase.STARTING -> {
                            localShareAudioToggleBtn.text = act.getString(R.string.screen_share_audio_starting_short)
                            localShareAudioToggleBtn.setTextColor(COLOR_MUTED)
                            localShareAudioToggleBtn.background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
                            localShareAudioToggleBtn.isEnabled = false
                            localShareAudioToggleBtn.alpha = 0.6f
                        }
                        LocalScreenShareAudioPhase.OFF,
                        LocalScreenShareAudioPhase.UNAVAILABLE,
                        -> {
                            localShareAudioToggleBtn.text = act.getString(R.string.screen_share_audio_toggle_on)
                            localShareAudioToggleBtn.setTextColor(COLOR_TEXT)
                            localShareAudioToggleBtn.background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
                            localShareAudioToggleBtn.isEnabled = true
                            localShareAudioToggleBtn.alpha = 1f
                        }
                    }
                } else {
                    localShareAudioToggleBtn.visibility = GONE
                }
                localShareStopBtn.visibility = VISIBLE
            }
            LocalScreenSharePhase.STARTING -> {
                localShareCard.visibility = VISIBLE
                localShareNoticeBanner.visibility = GONE
                localShareBadge.text = act.getString(R.string.voice_badge_connecting)
                localShareBadge.setTextColor(COLOR_LAVENDER)
                localShareBadge.background = rect(COLOR_ACTIVE, COLOR_ACCENT, 8)
                localShareTitle.text = act.getString(R.string.screen_share_starting_title)
                localSharePresetText.text = activePresetSummary(localShare.qualityPreset)
                localSharePresetText.visibility = VISIBLE
                localShareDetail.text = act.getString(R.string.screen_share_starting_detail)
                localShareAudioStatus.visibility = GONE
                localShareAudioToggleBtn.visibility = GONE
                localShareStopBtn.visibility = VISIBLE
            }
            LocalScreenSharePhase.IDLE -> {
                localShareCard.visibility = GONE
                localSharePresetText.visibility = GONE
                localShareAudioStatus.visibility = GONE
                localShareAudioToggleBtn.visibility = GONE
                val msg = localShare.statusMessage?.takeIf { it.isNotBlank() }
                if (msg != null) {
                    localShareNoticeBanner.text = msg
                    localShareNoticeBanner.setTextColor(if (localShare.isError) COLOR_ERR_FG else COLOR_LAVENDER)
                    localShareNoticeBanner.background = rect(
                        fill = if (localShare.isError) COLOR_ERR_BG else COLOR_CARD,
                        stroke = if (localShare.isError) COLOR_DANGER else COLOR_STROKE,
                        radiusDp = 12,
                    )
                    localShareNoticeBanner.visibility = VISIBLE
                } else {
                    localShareNoticeBanner.visibility = GONE
                }
            }
        }
    }

    private fun activePresetSummary(preset: ScreenShareQualityPreset): String = when (preset) {
        ScreenShareQualityPreset.LOW -> act.getString(R.string.screen_share_active_preset_low)
        ScreenShareQualityPreset.SMOOTH -> act.getString(R.string.screen_share_active_preset_smooth)
        ScreenShareQualityPreset.ORIGINAL -> act.getString(R.string.screen_share_active_preset_original)
    }

    private fun openScreenShareConfirmDialog() {
        dismissScreenShareConfirmDialog()
        val dialog = Dialog(act)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val audioSupport = ScreenSharePolicy.deviceAudioShareSupport(Build.VERSION.SDK_INT)
        var optInDeviceAudio = false
        var selectedPreset = ScreenShareQualityPreset.fromStorageValue(
            AppSettingsStore(act).load().screenShareQualityPreset,
        )

        val cancelBtn = dockButton { dialog.dismiss() }.also {
            styleDockButton(it, act.getString(R.string.common_cancel), COLOR_SURFACE, COLOR_TEXT, COLOR_STROKE, true)
        }
        val startBtn = dockButton {
            val includeAudio = audioSupport == DeviceAudioShareSupport.SUPPORTED_OPT_IN && optInDeviceAudio
            val chosenPreset = selectedPreset
            dialog.dismiss()
            onRequestStartScreenShare(includeAudio, chosenPreset)
        }.also {
            styleDockButton(it, act.getString(R.string.screen_share_confirm_start), COLOR_ACCENT, Color.WHITE, null, true)
        }

        class PresetOptionViews(
            val preset: ScreenShareQualityPreset,
            val container: LinearLayout,
            val indicator: TextView,
            val title: TextView,
        )
        val presetOptionViews = ArrayList<PresetOptionViews>(3)

        fun updatePresetOptionStyles() {
            presetOptionViews.forEach { option ->
                val isChosen = option.preset == selectedPreset
                option.container.isSelected = isChosen
                option.container.background = rect(
                    fill = if (isChosen) COLOR_ACTIVE else COLOR_CARD,
                    stroke = if (isChosen) COLOR_ACCENT else COLOR_STROKE,
                    radiusDp = 12,
                    strokeDp = if (isChosen) 2 else 1,
                )
                option.indicator.text = if (isChosen) "●" else "○"
                option.indicator.setTextColor(if (isChosen) COLOR_LAVENDER else COLOR_MUTED)
                option.title.setTextColor(if (isChosen) COLOR_LAVENDER else COLOR_TEXT)
            }
        }

        fun buildPresetOption(
            preset: ScreenShareQualityPreset,
            titleRes: Int,
            descRes: Int,
        ): LinearLayout {
            val indicator = label(13f, COLOR_MUTED, bold = true)
            val title = label(13f, COLOR_TEXT, bold = true).apply {
                text = act.getString(titleRes)
            }
            val desc = label(11.5f, COLOR_MUTED).apply {
                text = act.getString(descRes)
                setPadding(0, dp(4), 0, 0)
            }
            val header = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(indicator, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
                addView(title, LayoutParams(0, WRAP_CONTENT, 1f))
            }
            val optionBox = LinearLayout(act).apply {
                orientation = VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                contentDescription = "${act.getString(titleRes)}. ${act.getString(descRes)}"
                addView(header, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(desc, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                setOnClickListener {
                    selectedPreset = preset
                    updatePresetOptionStyles()
                }
            }
            presetOptionViews.add(PresetOptionViews(preset, optionBox, indicator, title))
            return optionBox
        }

        val qualityBox = LinearLayout(act).apply {
            orientation = VERTICAL
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(label(13f, COLOR_TEXT, bold = true).apply {
                text = act.getString(R.string.screen_share_quality_title)
            })
            addView(label(11.5f, COLOR_MUTED).apply {
                text = act.getString(R.string.screen_share_quality_hint)
                setPadding(0, dp(4), 0, dp(10))
            })
            addView(
                buildPresetOption(
                    preset = ScreenShareQualityPreset.LOW,
                    titleRes = R.string.screen_share_quality_low_title,
                    descRes = R.string.screen_share_quality_low_desc,
                ),
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) },
            )
            addView(
                buildPresetOption(
                    preset = ScreenShareQualityPreset.SMOOTH,
                    titleRes = R.string.screen_share_quality_smooth_title,
                    descRes = R.string.screen_share_quality_smooth_desc,
                ),
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) },
            )
            addView(
                buildPresetOption(
                    preset = ScreenShareQualityPreset.ORIGINAL,
                    titleRes = R.string.screen_share_quality_original_title,
                    descRes = R.string.screen_share_quality_original_desc,
                ),
                LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
        }
        updatePresetOptionStyles()

        val audioBox = LinearLayout(act).apply {
            orientation = VERTICAL
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (audioSupport == DeviceAudioShareSupport.SUPPORTED_OPT_IN) {
                val audioSwitch = SwitchCompat(act).apply {
                    isChecked = false
                    contentDescription = act.getString(R.string.screen_share_audio_opt_in_label)
                    setOnCheckedChangeListener { _, checked -> optInDeviceAudio = checked }
                }
                val toggleRow = LinearLayout(act).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        label(13f, COLOR_TEXT, bold = true).apply {
                            text = act.getString(R.string.screen_share_audio_opt_in_label)
                        },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
                    )
                    addView(audioSwitch, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    setOnClickListener { audioSwitch.toggle() }
                }
                addView(toggleRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(label(11.5f, COLOR_MUTED).apply {
                    text = act.getString(R.string.screen_share_audio_opt_in_desc)
                    setPadding(0, dp(6), 0, 0)
                })
            } else {
                addView(label(11.5f, COLOR_WARN, bold = true).apply {
                    text = act.getString(R.string.screen_share_audio_limit_title)
                })
                addView(label(12f, COLOR_MUTED).apply {
                    text = act.getString(R.string.screen_share_audio_limit_old_android)
                    setPadding(0, dp(4), 0, 0)
                })
            }
        }
        val card = LinearLayout(act).apply {
            orientation = VERTICAL
            background = rect(COLOR_CARD, COLOR_STROKE, 20)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(label(16f, COLOR_TEXT, bold = true).apply {
                text = act.getString(R.string.screen_share_confirm_title)
            })
            addView(label(12.5f, COLOR_MUTED).apply {
                text = act.getString(R.string.screen_share_confirm_body)
                setPadding(0, dp(8), 0, dp(12))
            })
            addView(qualityBox, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
            addView(audioBox, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })
            val actionsRow = LinearLayout(act).apply {
                orientation = HORIZONTAL
                addView(cancelBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                addView(startBtn, LayoutParams(0, WRAP_CONTENT, 1f))
            }
            addView(actionsRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val scrollWrapper = ScrollView(act).apply {
            isFillViewport = false
            addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val wrapper = FrameLayout(act).apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(scrollWrapper, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        dialog.setContentView(wrapper)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setDimAmount(0.65f)
        }
        dialog.setOnDismissListener {
            if (screenShareConfirmDialog === dialog) screenShareConfirmDialog = null
        }
        screenShareConfirmDialog = dialog
        dialog.show()
    }

    private fun dismissScreenShareConfirmDialog() {
        val current = screenShareConfirmDialog ?: return
        screenShareConfirmDialog = null
        runCatching {
            if (current.isShowing) current.dismiss()
        }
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

        screenShareHeader.text = act.getString(R.string.active_voice_screen_share_header, screenShares.size)
        screenShareHeader.visibility = if (inPipMode || isFullscreen) GONE else VISIBLE
        screenShareContainer.visibility = if (inPipMode) GONE else VISIBLE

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
        private var currentTileKey: String = initial.key
        private var currentSessionId: Long = 0L
        private var currentVolumeKey: String = initial.volumeKey
        private var currentVolumePercent: Int = initial.audioVolumePercent
        private var currentMutedLocally: Boolean = initial.audioMutedLocally
        private var isDraggingSlider: Boolean = false
        private var expanded: Boolean = false
        private var isTileWatching: Boolean = initial.isWatching
        private var tileHasVideo: Boolean = initial.videoTrackSid != null
        private var isVideoLive: Boolean = initial.videoState == ScreenShareVideoState.LIVE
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
            text = act.getString(R.string.active_voice_expand)
            maxLines = 1
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                expanded = !expanded
                applyViewportHeight()
            }
        }
        private val fullscreenBtn = label(11f, COLOR_LAVENDER, bold = true).apply {
            text = act.getString(R.string.active_voice_fullscreen)
            maxLines = 1
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rect(COLOR_SURFACE, COLOR_STROKE, 10)
            isClickable = true
            isFocusable = true
            visibility = GONE
            setOnClickListener { enterFullscreen(currentTileKey) }
        }
        private val statusOverlay = label(13f, COLOR_MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        private val notWatchingHint = label(12.5f, COLOR_MUTED).apply {
            gravity = Gravity.CENTER
        }
        private val watchBtn = label(13f, Color.WHITE, bold = true).apply {
            text = act.getString(R.string.active_voice_watch_share)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = rect(COLOR_ACCENT, null, 12)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (currentSessionId > 0L && currentTileKey.isNotBlank()) {
                    onSetScreenShareWatch(currentSessionId, currentTileKey, true)
                }
            }
        }
        private val notWatchingOverlay = LinearLayout(act).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(18), dp(16), dp(18))
            visibility = GONE
            addView(notWatchingHint, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(watchBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        }
        private val videoBox = FrameLayout(act).apply {
            setBackgroundColor(COLOR_VIDEO_BG)
            clipChildren = true
            clipToPadding = true
            addView(statusOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(notWatchingOverlay, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        private val stopWatchingBtn = label(12f, COLOR_ERR_FG, bold = true).apply {
            text = act.getString(R.string.active_voice_stop_watching_share)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rect(COLOR_ERR_BG, COLOR_DANGER, 10)
            isClickable = true
            isFocusable = true
            visibility = GONE
            setOnClickListener {
                if (currentSessionId > 0L && currentTileKey.isNotBlank()) {
                    onSetScreenShareWatch(currentSessionId, currentTileKey, false)
                }
            }
        }
        private val audioPublisherMuteBadge = label(10f, COLOR_WARN, bold = true).apply {
            text = act.getString(R.string.active_voice_publisher_muted)
            background = rect(COLOR_WARN_BG, COLOR_WARN, 8)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            visibility = GONE
        }
        private val audioMuteBtn = label(11f, COLOR_TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                val toggled = RemoteAudioMix(currentVolumePercent, currentMutedLocally).toggleMute()
                currentVolumePercent = toggled.volumePercent
                currentMutedLocally = toggled.muted
                if (audioSeekBar.progress != currentVolumePercent) {
                    audioSeekBar.progress = currentVolumePercent
                }
                renderAudioControlsState()
                onRemoteAudioMixChanged(
                    currentVolumeKey,
                    RemoteAudioTrackType.SCREEN_SHARE_AUDIO,
                    currentVolumePercent,
                    currentMutedLocally,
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
                addView(label(11f, COLOR_MUTED, bold = true).apply { text = act.getString(R.string.active_voice_share_audio) }, LayoutParams(0, WRAP_CONTENT, 1f))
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
            text = act.getString(R.string.active_voice_share_audio_unavailable)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rect(COLOR_SURFACE, COLOR_STROKE, 12)
            visibility = GONE
        }

        private val headerView = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(badgeView, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(titleView, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(expandBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(fullscreenBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) })
        }
        private var tileHasAudio = false

        val root: LinearLayout = LinearLayout(act).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rect(COLOR_CARD, COLOR_STROKE, 18)
            addView(headerView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            addView(videoBox, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            addView(stopWatchingBtn, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            addView(audioSection, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(audioUnavailableView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun setDisplayMode(pip: Boolean, fullscreen: Boolean) {
            val immersive = pip || fullscreen
            headerView.visibility = if (immersive) GONE else VISIBLE
            (root.layoutParams as? LayoutParams)?.let { rlp ->
                val nextMargin = if (immersive) 0 else dp(12)
                if (rlp.bottomMargin != nextMargin) {
                    rlp.bottomMargin = nextMargin
                    root.layoutParams = rlp
                }
            }
            if (immersive) {
                root.setPadding(0, 0, 0, 0)
                root.setBackgroundColor(COLOR_VIDEO_BG)
                notWatchingOverlay.visibility = GONE
                stopWatchingBtn.visibility = GONE
                audioSection.visibility = GONE
                audioUnavailableView.visibility = GONE
                videoBox.minimumHeight = 0
                val lp = videoBox.layoutParams as LayoutParams
                val targetHeight = immersiveViewportHeight()
                if (lp.height != targetHeight || lp.bottomMargin != 0) {
                    lp.height = targetHeight
                    lp.bottomMargin = 0
                    videoBox.layoutParams = lp
                }
            } else {
                root.setPadding(dp(12), dp(12), dp(12), dp(12))
                root.background = rect(
                    fill = COLOR_CARD,
                    stroke = if (isTileWatching && isVideoLive) COLOR_ACCENT else COLOR_STROKE,
                    radiusDp = 18,
                    strokeDp = if (isTileWatching && isVideoLive) 2 else 1,
                )
                notWatchingOverlay.visibility = if (isTileWatching) GONE else VISIBLE
                stopWatchingBtn.visibility = if (isTileWatching) VISIBLE else GONE
                audioSection.visibility = if (isTileWatching && tileHasAudio) VISIBLE else GONE
                audioUnavailableView.visibility = if (isTileWatching && !tileHasAudio) VISIBLE else GONE
                applyNonPipViewportLayout()
            }
        }

        fun bind(sessionId: Long, tile: VoiceScreenShareTile) {
            currentSessionId = sessionId
            currentTileKey = tile.key
            currentVolumeKey = tile.volumeKey
            isTileWatching = tile.isWatching
            tileHasVideo = tile.videoTrackSid != null
            tileHasAudio = tile.hasAudioTrack
            isVideoLive = tile.videoState == ScreenShareVideoState.LIVE
            val immersive = inPipMode || fullscreenShareKey == tile.key

            val shareTitle = act.getString(
                if (tile.isCamera) R.string.voice_user_camera else R.string.active_voice_user_share_title, tile.ownerName,
            )
            titleView.text = shareTitle
            root.contentDescription = shareTitle
            watchBtn.contentDescription = act.getString(R.string.active_voice_watch_share_desc, tile.ownerName)
            stopWatchingBtn.contentDescription = act.getString(R.string.active_voice_stop_watching_share_desc, tile.ownerName)
            fullscreenBtn.contentDescription = act.getString(R.string.active_voice_fullscreen_desc, tile.ownerName)

            if (!immersive) {
                root.background = rect(
                    fill = COLOR_CARD,
                    stroke = if (tile.isWatching && tile.videoState == ScreenShareVideoState.LIVE) COLOR_ACCENT else COLOR_STROKE,
                    radiusDp = 18,
                    strokeDp = if (tile.isWatching && tile.videoState == ScreenShareVideoState.LIVE) 2 else 1,
                )
            }
            when (tile.videoState) {
                ScreenShareVideoState.NOT_WATCHING -> {
                    badgeView.text = act.getString(R.string.active_voice_share_standby)
                    badgeView.setTextColor(COLOR_LAVENDER)
                    badgeView.background = rect(COLOR_SURFACE, COLOR_STROKE, 8)
                }
                ScreenShareVideoState.LIVE -> {
                    badgeView.text = "LIVE"
                    badgeView.setTextColor(Color.WHITE)
                    badgeView.background = rect(COLOR_DANGER, null, 8)
                }
                ScreenShareVideoState.CONNECTING -> {
                    badgeView.text = act.getString(R.string.voice_badge_connecting)
                    badgeView.setTextColor(COLOR_LAVENDER)
                    badgeView.background = rect(COLOR_ACTIVE, COLOR_ACCENT, 8)
                }
                ScreenShareVideoState.MUTED, ScreenShareVideoState.PAUSED -> {
                    badgeView.text = act.getString(R.string.active_voice_paused)
                    badgeView.setTextColor(COLOR_WARN)
                    badgeView.background = rect(COLOR_WARN_BG, COLOR_WARN, 8)
                }
                ScreenShareVideoState.UNSUPPORTED -> {
                    badgeView.text = act.getString(if (tile.videoTrackSid == null && tile.hasAudioTrack) R.string.active_voice_audio_share else R.string.active_voice_unplayable)
                    badgeView.setTextColor(COLOR_ERR_FG)
                    badgeView.background = rect(COLOR_ERR_BG, COLOR_DANGER, 8)
                }
            }

            if (!tile.isWatching) {
                expanded = false
                expandBtn.text = act.getString(R.string.active_voice_expand)
                expandBtn.visibility = GONE
                fullscreenBtn.visibility = GONE
                detachAndReleaseRenderer()
                renderFailed = false
                statusOverlay.visibility = GONE
                notWatchingHint.text = tile.videoStatusMessage?.takeIf { it.isNotBlank() }
                    ?: act.getString(
                        if (tile.hasAudioTrack) R.string.voice_service_share_not_watching_with_audio
                        else R.string.voice_service_share_not_watching,
                    )
                notWatchingOverlay.visibility = if (immersive) GONE else VISIBLE
                stopWatchingBtn.visibility = GONE
                audioSection.visibility = GONE
                audioUnavailableView.visibility = GONE
                if (!immersive) {
                    applyNonPipViewportLayout()
                }
                return
            }

            notWatchingOverlay.visibility = GONE
            expandBtn.visibility = if (tile.videoTrackSid != null) VISIBLE else GONE
            fullscreenBtn.visibility = if (ScreenSharePolicy.canFullscreenScreenShare(tile)) VISIBLE else GONE
            stopWatchingBtn.visibility = if (immersive) GONE else VISIBLE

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
                    renderFailed -> act.getString(R.string.active_voice_render_failed)
                    !tile.videoStatusMessage.isNullOrBlank() -> tile.videoStatusMessage
                    else -> act.getString(R.string.active_voice_share_loading)
                }
                statusOverlay.visibility = VISIBLE
            }

            if (!tile.hasAudioTrack) {
                audioSection.visibility = GONE
                audioUnavailableView.visibility = if (immersive) GONE else VISIBLE
            } else {
                audioUnavailableView.visibility = GONE
                audioSection.visibility = if (immersive) GONE else VISIBLE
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
            if (!immersive) {
                applyNonPipViewportLayout()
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
            audioMuteBtn.text = act.getString(if (effectivelyMuted) R.string.active_voice_muted_state else R.string.voice_mute)
            audioMuteBtn.setTextColor(if (effectivelyMuted) COLOR_WARN else COLOR_TEXT)
            audioMuteBtn.background = rect(
                fill = if (effectivelyMuted) COLOR_WARN_BG else COLOR_CARD,
                stroke = if (effectivelyMuted) COLOR_WARN else COLOR_STROKE,
                radiusDp = 10,
            )
            audioPercentView.text = if (effectivelyMuted) "0%" else "${currentVolumePercent}%"
            audioPercentView.setTextColor(if (effectivelyMuted) COLOR_WARN else COLOR_LAVENDER)
        }

        private fun applyNonPipViewportLayout() {
            val lp = videoBox.layoutParams as LayoutParams
            if (!isTileWatching) {
                videoBox.minimumHeight = dp(120)
                lp.height = WRAP_CONTENT
                lp.bottomMargin = 0
            } else {
                videoBox.minimumHeight = 0
                lp.height = when {
                    !tileHasVideo -> dp(128)
                    expanded -> expandedViewportHeight()
                    else -> normalViewportHeight()
                }
                lp.bottomMargin = dp(10)
            }
            videoBox.layoutParams = lp
        }

        private fun applyViewportHeight() {
            expandBtn.text = act.getString(if (expanded) R.string.active_voice_collapse else R.string.active_voice_expand)
            if (!inPipMode && fullscreenShareKey != currentTileKey) {
                applyNonPipViewportLayout()
            }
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
            val toggled = RemoteAudioMix(currentPercent, currentMuted).toggleMute()
            currentPercent = toggled.volumePercent
            currentMuted = toggled.muted
            if (seekBar.progress != currentPercent) {
                seekBar.progress = currentPercent
            }
            renderControls()
            onRemoteAudioMixChanged(volumeKey, RemoteAudioTrackType.MICROPHONE, currentPercent, currentMuted)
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
            titleText.text = act.getString(R.string.active_voice_mic_volume_title, participant.name)
            noteText.text = buildString {
                append(act.getString(R.string.active_voice_mic_volume_note))
                if (!participant.hasMicTrack) {
                    append("\n").append(act.getString(R.string.active_voice_mic_volume_no_track))
                }
                if (participant.hasUnsupportedAudioTrack) {
                    append("\n").append(act.getString(R.string.active_voice_mic_volume_unknown_track))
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
                text = act.getString(if (effectivelyMuted) R.string.voice_unmute else R.string.voice_mute),
                fill = if (effectivelyMuted) COLOR_WARN_BG else COLOR_SURFACE,
                fg = if (effectivelyMuted) COLOR_WARN else COLOR_TEXT,
                stroke = if (effectivelyMuted) COLOR_WARN else COLOR_STROKE,
                enabled = true,
            )
            styleDockButton(resetBtn, "100%", COLOR_SURFACE, COLOR_TEXT, COLOR_STROKE, true)
            styleDockButton(closeBtn, act.getString(R.string.common_close), COLOR_ACTIVE, COLOR_LAVENDER, COLOR_ACCENT, true)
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
        val statusText = act.getString(when {
            p.isMuted -> R.string.voice_mute
            speaking -> R.string.active_voice_speaking
            else -> R.string.active_voice_mic_on
        })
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
                    text = act.getString(R.string.common_me)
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
            val a11yName = if (p.isLocal) act.getString(R.string.common_me_suffix, p.name) else p.name
            contentDescription = act.getString(R.string.active_voice_participant_a11y, a11yName, statusText)
            addView(avatar, LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(10) })
            addView(nameRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(label(12f, statusColor, bold = speaking || p.isMuted).apply {
                text = statusText
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            })
            if (!p.isLocal && p.volumeKey.isNotBlank()) {
                val micMutedLocal = p.micMutedLocally || p.micVolumePercent <= 0
                val micLabel = if (micMutedLocal) act.getString(R.string.active_voice_mic_muted_pill) else act.getString(R.string.active_voice_mic_percent_pill, p.micVolumePercent)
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
                    contentDescription = act.getString(R.string.active_voice_mic_adjust_a11y, p.name, micLabel)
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
        val COLOR_FS_PILL_BG = Color.parseColor("#B30B0B10")
        val COLOR_FS_PILL_STROKE = Color.parseColor("#80343440")
        val COLOR_FS_EXIT_BG = Color.parseColor("#D91A1A23")
    }
}

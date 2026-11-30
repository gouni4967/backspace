package com.backspace.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.backspace.mobile.data.AuthSession
import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.SessionStore
import com.backspace.mobile.data.SpaceItem
import com.backspace.mobile.net.BackspaceApi
import com.backspace.mobile.voice.VoicePhase
import com.backspace.mobile.voice.VoiceSessionService
import com.backspace.mobile.voice.VoiceStateStore
import com.backspace.mobile.voice.VoiceUiState
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var sessionStore: SessionStore
    private var session: AuthSession? = null
    private var spaces: List<SpaceItem> = emptyList()
    private var selectedSpaceId: String? = null
    private var channels: List<ChannelItem> = emptyList()
    private var pendingJoinChannel: ChannelItem? = null
    private var voiceState: VoiceUiState = VoiceUiState()

    private lateinit var loginContainer: LinearLayout
    private lateinit var mainContainer: LinearLayout
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var loginButton: Button
    private lateinit var loginStatusText: TextView

    private lateinit var userTitleText: TextView
    private lateinit var statusBannerText: TextView
    private lateinit var spacesRow: LinearLayout
    private lateinit var channelsList: LinearLayout

    private lateinit var voiceCard: LinearLayout
    private lateinit var voiceTitleText: TextView
    private lateinit var voiceDetailText: TextView
    private lateinit var muteButton: Button
    private lateinit var leaveButton: Button

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val target = pendingJoinChannel
        pendingJoinChannel = null
        if (micGranted && target != null) {
            startVoiceJoin(target)
        } else if (!micGranted) {
            statusBannerText.text = "음성 채널 참가를 위해 마이크 권한이 필요합니다"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionStore = SessionStore(this)
        session = sessionStore.load()

        setContentView(buildUi())
        observeVoiceState()
        renderAuthMode()
        checkForApkUpdate()
        if (session != null) {
            loadSpaces()
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        loginContainer = buildLoginView()
        mainContainer = buildMainView()
        root.addView(loginContainer, LinearLayout.LayoutParams(MATCH, MATCH))
        root.addView(mainContainer, LinearLayout.LayoutParams(MATCH, MATCH))
        return root
    }

    private fun buildLoginView(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, 14)
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val title = TextView(this).apply {
            text = "Backspace"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
        }
        val subtitle = TextView(this).apply {
            text = "기존 Backspace 계정으로 로그인"
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(4), 0, dp(16))
        }
        usernameInput = EditText(this).apply {
            hint = "아이디"
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isSingleLine = true
        }
        passwordInput = EditText(this).apply {
            hint = "비밀번호"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isSingleLine = true
        }
        loginButton = styledButton("로그인", COLOR_ACCENT) {
            performLogin()
        }
        loginStatusText = TextView(this).apply {
            textSize = 13f
            setTextColor(COLOR_DANGER)
            setPadding(0, dp(10), 0, 0)
        }

        val logo = android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_backspace)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(logo, LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(12) })
        card.addView(title)
        card.addView(subtitle)
        card.addView(usernameInput, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(passwordInput, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        card.addView(loginButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) })
        card.addView(loginStatusText)
        box.addView(card, LinearLayout.LayoutParams(MATCH, WRAP))
        return box
    }

    private lateinit var spaceTitle: TextView

    private fun buildMainView(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(COLOR_CARD, 20)
            setPadding(dp(12), dp(4), dp(6), dp(4))
        }
        val profileLogo = android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_backspace)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        header.addView(profileLogo, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        userTitleText = TextView(this).apply {
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
        }
        val refreshBtn = styledButton("새로고침", COLOR_SURFACE) { loadSpaces() }
        val logoutBtn = styledButton("로그아웃", COLOR_SURFACE) { logout() }
        header.addView(userTitleText, LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(refreshBtn, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
        header.addView(logoutBtn, LinearLayout.LayoutParams(WRAP, WRAP))

        statusBannerText = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, dp(6))
        }

        val spacesHeader = android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_backspace)
            contentDescription = "Backspace"
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        val spacesScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        spacesRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        spacesScroll.addView(spacesRow, ViewGroup.LayoutParams(MATCH, WRAP))

        spaceTitle = TextView(this).apply {
            text = "스페이스"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val channelsHeader = sectionLabel("음성 채널")
        val channelsScroll = ScrollView(this)
        channelsList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        channelsScroll.addView(channelsList, ViewGroup.LayoutParams(MATCH, WRAP))

        voiceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        voiceTitleText = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
        }
        voiceDetailText = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(4), 0, dp(10))
        }
        val voiceButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        muteButton = styledButton("음소거", COLOR_SURFACE) {
            VoiceSessionService.toggleMute(this)
        }
        leaveButton = styledButton("나가기", COLOR_DANGER) {
            VoiceSessionService.leave(this)
        }
        voiceButtons.addView(muteButton, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) })
        voiceButtons.addView(leaveButton, LinearLayout.LayoutParams(0, WRAP, 1f))
        voiceCard.addView(voiceTitleText)
        voiceCard.addView(voiceDetailText)
        voiceCard.addView(voiceButtons)

        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, 16)
            setPadding(dp(6), dp(12), dp(6), dp(6))
            addView(spacesHeader, LinearLayout.LayoutParams(MATCH, dp(42)).apply { bottomMargin = dp(12) })
            addView(spacesScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        val channelPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, 22)
            setPadding(dp(14), dp(14), dp(14), dp(6))
            addView(spaceTitle, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(statusBannerText, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) })
            addView(channelsHeader, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
            addView(channelsScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        body.addView(rail, LinearLayout.LayoutParams(dp(64), MATCH).apply { marginEnd = dp(10) })
        body.addView(channelPane, LinearLayout.LayoutParams(0, MATCH, 1f))
        container.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(6) })
        container.addView(voiceCard, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        container.addView(header, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        return container
    }

    private fun observeVoiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceStateStore.state.collect { state ->
                    voiceState = state
                    renderVoiceBar()
                    renderChannels()
                }
            }
        }
    }

    private fun renderAuthMode() {
        val current = session
        if (current == null) {
            loginContainer.visibility = View.VISIBLE
            mainContainer.visibility = View.GONE
        } else {
            loginContainer.visibility = View.GONE
            mainContainer.visibility = View.VISIBLE
            userTitleText.text = current.displayName
        }
    }

    private fun performLogin() {
        val user = usernameInput.text.toString().trim()
        val pass = passwordInput.text.toString()
        if (user.isBlank() || pass.isBlank()) {
            loginStatusText.text = "아이디와 비밀번호를 입력하세요"
            return
        }
        loginButton.isEnabled = false
        loginStatusText.text = "로그인 중..."
        lifecycleScope.launch {
            runCatching { BackspaceApi.login(user, pass) }
                .onSuccess { auth ->
                    sessionStore.save(auth)
                    session = auth
                    passwordInput.text.clear()
                    loginStatusText.text = ""
                    renderAuthMode()
                    loadSpaces()
                }
                .onFailure { err ->
                    loginStatusText.text = err.message ?: "로그인에 실패했습니다"
                }
            loginButton.isEnabled = true
        }
    }

    private fun loadSpaces() {
        val current = session ?: return
        statusBannerText.text = "스페이스 불러오는 중..."
        lifecycleScope.launch {
            runCatching { BackspaceApi.getSpaces(current.token) }
                .onSuccess { list ->
                    spaces = list
                    if (selectedSpaceId == null || list.none { it.id == selectedSpaceId }) {
                        selectedSpaceId = list.firstOrNull()?.id
                    }
                    renderSpaces()
                    val spaceId = selectedSpaceId
                    if (spaceId != null) {
                        loadVoiceChannels(spaceId)
                    } else {
                        channels = emptyList()
                        renderChannels()
                        statusBannerText.text = "참여 가능한 스페이스가 없습니다"
                    }
                }
                .onFailure { err ->
                    statusBannerText.text = err.message ?: "스페이스 목록 조회 실패"
                }
        }
    }

    private fun loadVoiceChannels(spaceId: String) {
        val current = session ?: return
        statusBannerText.text = "음성 채널 불러오는 중..."
        lifecycleScope.launch {
            runCatching { BackspaceApi.getVoiceChannels(current.token, spaceId) }
                .onSuccess { list ->
                    channels = list
                    renderChannels()
                    statusBannerText.text = if (list.isEmpty()) "음성 채널이 없습니다" else "음성 채널 ${list.size}개"
                }
                .onFailure { err ->
                    statusBannerText.text = err.message ?: "채널 목록 조회 실패"
                }
        }
    }

    private fun renderSpaces() {
        spacesRow.removeAllViews()
        spaceTitle.text = spaces.firstOrNull { it.id == selectedSpaceId }?.name ?: "스페이스"
        spaces.forEach { space ->
            val selected = space.id == selectedSpaceId
            val initials = space.name.trim().take(2).uppercase()
            val btn = styledButton(initials, if (selected) COLOR_ACCENT else COLOR_SURFACE) {
                selectedSpaceId = space.id
                renderSpaces()
                loadVoiceChannels(space.id)
            }
            btn.setPadding(dp(6), dp(4), dp(6), dp(4))
            btn.minHeight = dp(48)
            btn.textSize = 16f
            btn.maxLines = 1
            btn.isSelected = selected
            btn.ellipsize = android.text.TextUtils.TruncateAt.END
            btn.contentDescription = if (selected) "${space.name}, 선택됨" else space.name
            spacesRow.addView(btn, LinearLayout.LayoutParams(MATCH, dp(48)).apply { bottomMargin = dp(8) })
        }
    }

    private fun renderChannels() {
        channelsList.removeAllViews()
        channels.forEach { ch ->
            val active = voiceState.channelId == ch.id && voiceState.phase != VoicePhase.IDLE && voiceState.phase != VoicePhase.ERROR
            val label = if (active) "[참여 중] ${ch.name}" else ch.name
            val row = Button(this).apply {
                text = label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(COLOR_TEXT)
                minHeight = dp(52)
                setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_mic, 0, 0, 0)
                compoundDrawablePadding = dp(10)
                background = roundedBg(if (active) COLOR_ACTIVE else COLOR_SURFACE, 14)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnClickListener { requestJoinVoice(ch) }
            }
            channelsList.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
    }

    private fun renderVoiceBar() {
        if (voiceState.phase == VoicePhase.IDLE) {
            voiceCard.visibility = View.GONE
            return
        }
        voiceCard.visibility = View.VISIBLE
        val statusLabel = when (voiceState.phase) {
            VoicePhase.CONNECTING -> "연결 중"
            VoicePhase.CONNECTED -> if (voiceState.muted) "연결됨 (음소거)" else "연결됨"
            VoicePhase.RECONNECTING -> "재연결 중"
            VoicePhase.ERROR -> "오류"
            VoicePhase.IDLE -> ""
        }
        voiceTitleText.text = "${voiceState.channelName ?: "음성 채널"} · $statusLabel"
        val detail = buildString {
            if (voiceState.participants.isNotEmpty()) {
                append("참여자: ")
                append(voiceState.participants.joinToString(", "))
            }
            voiceState.message?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append("\n")
                append(it)
            }
        }
        voiceDetailText.text = detail
        muteButton.text = if (voiceState.muted) "음소거 해제" else "음소거"
        val connected = voiceState.phase == VoicePhase.CONNECTED || voiceState.phase == VoicePhase.RECONNECTING
        muteButton.isEnabled = connected
    }

    private fun requestJoinVoice(channel: ChannelItem) {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            pendingJoinChannel = channel
            permissionLauncher.launch(needed.toTypedArray())
            return
        }
        startVoiceJoin(channel)
    }

    private fun startVoiceJoin(channel: ChannelItem) {
        val current = session ?: return
        VoiceSessionService.join(this, current.token, channel.id, channel.name)
    }

    private fun logout() {
        VoiceSessionService.leave(this)
        sessionStore.clear()
        session = null
        spaces = emptyList()
        channels = emptyList()
        selectedSpaceId = null
        renderAuthMode()
    }

    private fun sectionLabel(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        setTextColor(COLOR_MUTED)
    }

    private fun styledButton(label: String, bgColor: Int, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(COLOR_TEXT)
        background = roundedBg(bgColor, 10)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        val COLOR_BG = Color.parseColor("#101619")
        val COLOR_CARD = Color.parseColor("#192529")
        val COLOR_SURFACE = Color.parseColor("#27363A")
        val COLOR_ACCENT = Color.parseColor("#146F66")
        val COLOR_ACTIVE = Color.parseColor("#1A5048")
        val COLOR_DANGER = Color.parseColor("#C93B4B")
        val COLOR_TEXT = Color.parseColor("#F2F4F8")
        val COLOR_MUTED = Color.parseColor("#9AA4B5")
    }
}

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
    private var categories: List<com.backspace.mobile.data.CategoryItem> = emptyList(); private var channels: List<ChannelItem> = emptyList()
    private var channelsLoading = false; private var channelsError: String? = null; private var spacesReqId = 0; private var detailReqId = 0; private var chatPane: TextChatPane? = null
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
            showFriendHome()
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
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

    private lateinit var friendHome: FriendHomePane
    private lateinit var channelNavigation: LinearLayout
    private var friendsRequest = 0

    private fun showFriendHome() {
        chatPane?.close()
        channelNavigation.visibility = View.GONE
        friendHome.visibility = View.VISIBLE
        loadFriends()
    }

    private fun showChannelNavigation() {
        friendHome.visibility = View.GONE
        channelNavigation.visibility = View.VISIBLE
    }

    private fun loadFriends() {
        val current = session ?: return
        val request = ++friendsRequest
        friendHome.render(emptyList(), true, null)
        lifecycleScope.launch {
            val result = runCatching { BackspaceApi.getHomeFriends(current.token) }
            if (request != friendsRequest || session?.token != current.token) return@launch
            result.onSuccess { friendHome.render(it, false, null) }
                .onFailure { friendHome.render(emptyList(), false, it.message ?: "친구 목록을 불러오지 못했습니다") }
        }
    }

    private fun addHomeFriend() {
        val current = session ?: return
        val input = EditText(this).apply {
            hint = "사용자 이름"
            isSingleLine = true
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("친구 추가")
            .setView(input)
            .setNegativeButton("취소", null)
            .setPositiveButton("요청 보내기", null)
            .show()
        val send = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        send.setOnClickListener {
            val username = input.text.toString().trim()
            if (username.isEmpty()) {
                input.error = "사용자 이름을 입력하세요"
                return@setOnClickListener
            }
            send.isEnabled = false
            lifecycleScope.launch {
                val result = runCatching { BackspaceApi.sendHomeFriendRequest(current.token, username) }
                if (!dialog.isShowing || session?.token != current.token) return@launch
                send.isEnabled = true
                result.onSuccess {
                    dialog.dismiss()
                    android.widget.Toast.makeText(this@MainActivity, "친구 요청을 보냈습니다", android.widget.Toast.LENGTH_SHORT).show()
                }.onFailure {
                    input.error = it.message ?: "친구 요청을 보내지 못했습니다"
                }
            }
        }
    }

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
        val refreshBtn = styledButton("새로고침", COLOR_SURFACE) {
            if (friendHome.visibility == View.VISIBLE) loadFriends() else loadSpaces()
        }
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
            contentDescription = "Backspace 친구 홈"
            isFocusable = true
            setOnClickListener { showFriendHome() }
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
            val chatButton = styledButton("채팅", COLOR_SURFACE) { showChannelNavigation() }.apply {
                setPadding(dp(2), 0, dp(2), 0)
                minHeight = dp(48)
                textSize = 13f
            }
            addView(chatButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) })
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
        channelsHeader.text = "채널"; val chat = TextChatPane(this, channelPane).also { chatPane = it }
        body.addView(rail, LinearLayout.LayoutParams(dp(64), MATCH).apply { marginEnd = dp(10) })
        val pane = android.widget.FrameLayout(this)
        channelNavigation = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(64))
            visibility = View.GONE
            addView(channelPane, LinearLayout.LayoutParams(0, MATCH, 1f))
            addView(chat, LinearLayout.LayoutParams(0, MATCH, 1f))
        }
        friendHome = FriendHomePane(this, ::addHomeFriend, ::loadFriends)
        pane.addView(channelNavigation, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        pane.addView(friendHome, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        body.addView(pane, LinearLayout.LayoutParams(0, MATCH, 1f))
        val content = android.widget.FrameLayout(this)
        content.addView(body, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        header.elevation = dp(8).toFloat()
        content.addView(header, android.widget.FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        container.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(6) })
        container.addView(voiceCard, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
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
                    showFriendHome()
                }
                .onFailure { err ->
                    loginStatusText.text = err.message ?: "로그인에 실패했습니다"
                }
            loginButton.isEnabled = true
        }
    }

    private fun loadSpaces() {
        val current = session ?: return; val reqId = ++spacesReqId
        statusBannerText.text = "스페이스 불러오는 중..."
        lifecycleScope.launch {
            runCatching { BackspaceApi.getSpaces(current.token) }
                .onSuccess { list ->
                    if (reqId != spacesReqId || session?.token != current.token) return@onSuccess
                    spaces = list
                    if (selectedSpaceId == null || list.none { it.id == selectedSpaceId }) {
                        selectedSpaceId = list.firstOrNull()?.id
                    }
                    renderSpaces()
                    val spaceId = selectedSpaceId
                    if (spaceId != null) {
                        loadVoiceChannels(spaceId)
                    } else {
                        detailReqId++; categories = emptyList(); channels = emptyList(); channelsLoading = false; channelsError = null; chatPane?.close()
                        renderChannels()
                        statusBannerText.text = "참여 가능한 스페이스가 없습니다"
                    }
                }
                .onFailure { err ->
                    if (reqId == spacesReqId && session?.token == current.token) statusBannerText.text = err.message ?: "스페이스 목록 조회 실패"
                }
        }
    }

    private fun loadVoiceChannels(spaceId: String) {
        val current = session ?: return; val reqId = ++detailReqId
        if (chatPane?.spaceId != null && chatPane?.spaceId != spaceId) chatPane?.close()
        channelsLoading = true; channelsError = null; statusBannerText.text = "채널 불러오는 중..."; renderChannels()
        lifecycleScope.launch {
            runCatching { BackspaceApi.getSpaceDetail(current.token, spaceId) }
                .onSuccess { detail ->
                    if (reqId != detailReqId || selectedSpaceId != spaceId || session?.token != current.token) return@onSuccess
                    channelsLoading = false; channelsError = null; categories = detail.categories; channels = detail.channels; renderChannels()
                    statusBannerText.text = if (channels.isEmpty()) "접근 가능한 채널이 없습니다" else "텍스트 ${channels.count { it.isText }}개 · 음성 ${channels.count { !it.isText }}개"
                    chatPane?.currentId()?.let { id -> channels.firstOrNull { it.id == id && it.isText }?.let { chatPane?.sync(current.token, it) } ?: run { chatPane?.close(); statusBannerText.text = "선택한 채널에 더 이상 접근할 수 없습니다" } }
                }
                .onFailure { err ->
                    if (reqId != detailReqId || selectedSpaceId != spaceId || session?.token != current.token) return@onFailure
                    channelsLoading = false; channelsError = err.message ?: "채널 목록 조회 실패"; statusBannerText.text = channelsError; renderChannels()
                }
        }
    }

    private fun renderSpaces() {
        val ctx = this
        spacesRow.removeAllViews()
        spaceTitle.text = spaces.firstOrNull { it.id == selectedSpaceId }?.name ?: "스페이스"
        val tealAccent = android.graphics.Color.parseColor("#2DD4BF")
        val selectedFill = android.graphics.Color.parseColor("#124847")
        val idleFill = android.graphics.Color.parseColor("#1A2328")
        val idleStroke = android.graphics.Color.parseColor("#28353C")
        val selectedText = android.graphics.Color.parseColor("#F0FDFA")
        val idleText = android.graphics.Color.parseColor("#B6C7CF")
        val rippleColor = android.graphics.Color.parseColor("#332DD4BF")
        spaces.forEach { space ->
            val selected = space.id == selectedSpaceId
            val initials = space.name.trim().take(2).uppercase().ifEmpty { "?" }
            val corner = dp(if (selected) 14 else 18).toFloat()
            val tileBg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = corner
                setColor(if (selected) selectedFill else idleFill)
                setStroke(dp(if (selected) 2 else 1), if (selected) tealAccent else idleStroke)
            }
            val tileMask = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = corner
                setColor(android.graphics.Color.WHITE)
            }
            val indicator = View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(if (selected) tealAccent else android.graphics.Color.TRANSPARENT)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val tile = android.widget.TextView(ctx).apply {
                text = initials
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
                letterSpacing = 0.04f
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = if (selected) {
                    android.graphics.Typeface.DEFAULT_BOLD
                } else {
                    android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                }
                setTextColor(if (selected) selectedText else idleText)
                setPadding(dp(3), 0, dp(3), 0)
                isDuplicateParentStateEnabled = true
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(rippleColor),
                    tileBg,
                    tileMask
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val item = android.widget.FrameLayout(ctx).apply {
                minimumHeight = dp(52)
                isClickable = true
                isFocusable = true
                isSelected = selected
                contentDescription = if (selected) "${space.name}, 선택됨" else space.name
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: android.view.accessibility.AccessibilityNodeInfo
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = android.widget.Button::class.java.name
                    }
                }
                setOnClickListener {
                    showChannelNavigation()
                    if (selectedSpaceId == space.id) { chatPane?.close(); return@setOnClickListener }
                    selectedSpaceId = space.id; chatPane?.close(); categories = emptyList(); channels = emptyList()
                    renderSpaces()
                    loadVoiceChannels(space.id)
                }
                addView(
                    indicator,
                    android.widget.FrameLayout.LayoutParams(
                        dp(4),
                        dp(if (selected) 26 else 8),
                        Gravity.START or Gravity.CENTER_VERTICAL
                    )
                )
                addView(
                    tile,
                    android.widget.FrameLayout.LayoutParams(
                        MATCH,
                        dp(48),
                        Gravity.CENTER_VERTICAL
                    ).apply {
                        marginStart = dp(6)
                        marginEnd = dp(1)
                    }
                )
            }
            spacesRow.addView(
                item,
                LinearLayout.LayoutParams(MATCH, dp(52)).apply { bottomMargin = dp(8) }
            )
        }
    }

    private fun renderChannels() {
        val ctx = this
        channelsList.removeAllViews()
        val tealAccent = android.graphics.Color.parseColor("#2DD4BF")
        val tealIcon = android.graphics.Color.parseColor("#5EEAD4")
        val activeRowFill = android.graphics.Color.parseColor("#112C2E")
        val idleRowFill = android.graphics.Color.parseColor("#182126")
        val idleRowStroke = android.graphics.Color.parseColor("#26333A")
        val activeBadgeFill = android.graphics.Color.parseColor("#164649")
        val idleBadgeFill = android.graphics.Color.parseColor("#212D34")
        val idleBadgeStroke = android.graphics.Color.parseColor("#2F3F48")
        val activeTitleColor = android.graphics.Color.parseColor("#F0FDFA")
        val idleTitleColor = android.graphics.Color.parseColor("#E5EEF2")
        val activeSubColor = android.graphics.Color.parseColor("#7CCAC2")
        val idleSubColor = android.graphics.Color.parseColor("#7D939E")
        val activePillText = android.graphics.Color.parseColor("#CCFBF1")
        val idlePillText = android.graphics.Color.parseColor("#A9BDC7")
        val idleIconColor = android.graphics.Color.parseColor("#9BB0BA")
        val rippleColor = android.graphics.Color.parseColor("#2E2DD4BF")
        if (showChannelEmpty(ctx, channelsList, channelsLoading, channelsError, channels.isEmpty()) { selectedSpaceId?.let(::loadVoiceChannels) }) return
        groupChannels(categories, channels).forEach { (cat, ch) ->
            if (cat != null) { channelsList.addView(sectionLabel(if (cat.isPrivate) "${cat.name} · 비공개" else cat.name).apply { setPadding(dp(4), dp(if (channelsList.childCount == 0) 2 else 10), dp(4), dp(6)) }, LinearLayout.LayoutParams(MATCH, WRAP)); return@forEach }
            if (ch == null) return@forEach
            if (ch.isText) { channelsList.addView(buildTextChannelRow(ctx, ch) { session?.token?.let { t -> chatPane?.open(t, selectedSpaceId, ch) } }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }); return@forEach }
            val active = voiceState.channelId == ch.id && voiceState.phase != VoicePhase.IDLE && voiceState.phase != VoicePhase.ERROR
            val rowRadius = dp(16).toFloat()
            val rowBg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = rowRadius
                setColor(if (active) activeRowFill else idleRowFill)
                setStroke(dp(1), if (active) tealAccent else idleRowStroke)
            }
            val rowMask = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = rowRadius
                setColor(android.graphics.Color.WHITE)
            }
            val indicator = View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(if (active) tealAccent else android.graphics.Color.TRANSPARENT)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val icon = android.widget.ImageView(ctx).apply {
                setImageResource(R.drawable.ic_mic)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (active) tealIcon else idleIconColor
                )
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val iconBadge = android.widget.FrameLayout(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(if (active) activeBadgeFill else idleBadgeFill)
                    setStroke(dp(1), if (active) tealAccent else idleBadgeStroke)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(
                    icon,
                    android.widget.FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                )
            }
            val titleView = android.widget.TextView(ctx).apply {
                text = ch.name
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = if (active) {
                    android.graphics.Typeface.DEFAULT_BOLD
                } else {
                    android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                }
                setTextColor(if (active) activeTitleColor else idleTitleColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val subtitleView = android.widget.TextView(ctx).apply {
                text = "음성 채널"
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(if (active) activeSubColor else idleSubColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val textColumn = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(titleView, LinearLayout.LayoutParams(MATCH, WRAP))
                addView(
                    subtitleView,
                    LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(3) }
                )
            }
            val statusPill = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(if (active) activeBadgeFill else idleBadgeFill)
                    setStroke(dp(1), if (active) tealAccent else idleBadgeStroke)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (active) {
                    val liveDot = View(ctx).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(tealAccent)
                        }
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(
                        liveDot,
                        LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(6) }
                    )
                }
                val pillLabel = android.widget.TextView(ctx).apply {
                    text = if (active) "참여 중" else "입장"
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = android.graphics.Typeface.create(
                        "sans-serif-medium",
                        android.graphics.Typeface.NORMAL
                    )
                    setTextColor(if (active) activePillText else idlePillText)
                    maxLines = 1
                    includeFontPadding = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(pillLabel, LinearLayout.LayoutParams(WRAP, WRAP))
            }
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(6), dp(10), dp(12), dp(10))
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(rippleColor),
                    rowBg,
                    rowMask
                )
                isClickable = true
                isFocusable = true
                isSelected = active
                contentDescription = if (active) {
                    "${ch.name}, 음성 채널, 참여 중"
                } else {
                    "${ch.name}, 음성 채널, 입장"
                }
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: android.view.accessibility.AccessibilityNodeInfo
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = android.widget.Button::class.java.name
                    }
                }
                setOnClickListener { requestJoinVoice(ch) }
                addView(
                    indicator,
                    LinearLayout.LayoutParams(dp(3), dp(24)).apply { marginEnd = dp(9) }
                )
                addView(iconBadge, LinearLayout.LayoutParams(dp(38), dp(38)))
                addView(
                    textColumn,
                    LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                        marginStart = dp(12)
                        marginEnd = dp(10)
                    }
                )
                addView(statusPill, LinearLayout.LayoutParams(WRAP, WRAP))
            }
            channelsList.addView(
                row,
                LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }
            )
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
        if (!channel.can(ChannelItem.CONNECT)) { statusBannerText.text = "이 음성 채널에 접속할 권한이 없습니다"; return }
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
        spacesReqId++; detailReqId++; chatPane?.close(); categories = emptyList(); channels = emptyList(); channelsLoading = false; channelsError = null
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

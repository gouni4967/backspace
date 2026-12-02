package com.backspace.mobile

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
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
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.data.AuthSession
import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.PushNotificationTarget
import com.backspace.mobile.data.SessionStore
import com.backspace.mobile.data.SpaceItem
import com.backspace.mobile.net.BackspaceApi
import com.backspace.mobile.push.ActiveConversationTracker
import com.backspace.mobile.push.PushManager
import com.backspace.mobile.voice.VoiceParticipant
import com.backspace.mobile.voice.VoicePhase
import com.backspace.mobile.voice.VoiceScreenShareTile
import com.backspace.mobile.voice.VoiceSessionService
import com.backspace.mobile.voice.VoiceStateStore
import com.backspace.mobile.voice.VoiceUiState
import com.backspace.mobile.voice.VoiceVolumeStore
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var sessionStore: SessionStore
    private var session: AuthSession? = null
    private var spaces: List<SpaceItem> = emptyList()
    private var selectedSpaceId: String? = null
    private var categories: List<com.backspace.mobile.data.CategoryItem> = emptyList(); private var channels: List<ChannelItem> = emptyList()
    private var channelsLoading = false; private var channelsError: String? = null; private var spacesReqId = 0; private var detailReqId = 0; private var chatPane: TextChatPane? = null
    private var pendingJoinChannel: ChannelItem? = null
    private var pendingNotificationTarget: PushNotificationTarget? = null
    private var notifOpenReqId = 0
    private var voiceState: VoiceUiState = VoiceUiState()
    private var voicePresence: VoicePresenceSnapshot = VoicePresenceSnapshot()
    private val spaceMemberNamesBySpace = LinkedHashMap<String, Map<String, String>>()
    private lateinit var activeVoicePane: ActiveVoicePane
    private var activeVoiceChannel: ChannelItem? = null
    private var activeVoiceSpaceId: String? = null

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

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            PushManager.ensureChannel(this)
            session?.token?.let { PushManager.syncRegistration(applicationContext, it) }
        }
    }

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
            android.widget.Toast.makeText(this, statusBannerText.text, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private val settingsMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (::settingsPane.isInitialized) settingsPane.refreshVoiceState()
        if (!granted) {
            android.widget.Toast.makeText(this, "마이크 권한이 거부되었습니다", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettingsStore.applyDisplayScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionStore = SessionStore(this)
        session = sessionStore.load()

        setContentView(buildUi())
        observeVoiceState()
        renderAuthMode()
        checkForApkUpdate()
        PushManager.ensureChannel(this)
        pendingNotificationTarget = PushManager.parseIntentTarget(intent)
        if (session != null) {
            maybeRequestNotificationPermission(autoOnly = true)
            session?.token?.let { PushManager.syncRegistration(applicationContext, it) }
            loadSpaces()
            showFriendHome()
            consumePendingNotificationTarget()
            savedInstanceState?.getString(STATE_SETTINGS_MODE)?.takeIf { it.isNotBlank() }?.let { savedMode ->
                session?.let { settingsPane.open(it, savedMode) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = PushManager.parseIntentTarget(intent) ?: return
        pendingNotificationTarget = target
        if (session != null) consumePendingNotificationTarget()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::settingsPane.isInitialized && settingsPane.visibility == View.VISIBLE) {
            outState.putString(STATE_SETTINGS_MODE, settingsPane.currentModeName())
        }
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (::passwordInput.isInitialized) applyPasswordMask(passwordInput)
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
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            applyPasswordMask(this)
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
    private var dmRequest = 0
    private var friends = emptyList<HomeFriend>()
    private var friendsLoading = false
    private var friendsError: String? = null
    private var dmEntries = emptyList<DmUnreadEntry>()
    private lateinit var homeUnreadDot: View
    private lateinit var homeIndicator: View
    private lateinit var spacesHeader: android.widget.ImageView
    private lateinit var dmChat: TextChatPane
    private lateinit var settingsPane: UserSettingsPane
    private var dmRetry: kotlinx.coroutines.Job? = null
    private val dmConnection: DmUnreadConnection by lazy {
        DmUnreadConnection(BuildConfig.BASE_URL, BackspaceApi.httpClient,
            onState = { entries -> runOnUiThread {
                if (session != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    dmEntries = entries
                    refreshHomeBadges()
                }
            } },
            onMessage = { id -> runOnUiThread {
                dmChat.receiveChatChange(id)
                chatPane?.receiveChatChange(id)
            } },
            onReady = { runOnUiThread {
                dmChat.receiveChatChange()
                chatPane?.receiveChatChange()
            } },
            onFriendsChanged = { runOnUiThread { loadFriends() } },
            onVoicePresence = { snapshot -> runOnUiThread {
                if (session != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    voicePresence = snapshot
                    renderChannels()
                    updateRoomSheet()
                    renderVoiceBar()
                    renderActiveVoice()
                }
            } },
            onNotificationSettingsChanged = { runOnUiThread {
                dmChat.refreshNotificationState()
                chatPane?.refreshNotificationState()
            } },
            onRetry = { runOnUiThread {
                if (session != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && dmRetry?.isActive != true) {
                    dmRetry = lifecycleScope.launch {
                        kotlinx.coroutines.delay(1500)
                        restartDmConnection()
                    }
                }
            } },
        )
    }

    private fun restartDmConnection() { session?.token?.let(dmConnection::start) }

    override fun onStart() {
        super.onStart()
        ActiveConversationTracker.setForeground(true)
        session?.token?.let {
            dmConnection.start(it)
            PushManager.syncRegistration(applicationContext, it)
        }
    }

    override fun onStop() {
        ActiveConversationTracker.setForeground(false)
        if (::activeVoicePane.isInitialized) activeVoicePane.releaseRenderers()
        dmRetry?.cancel()
        dmConnection.stop()
        super.onStop()
    }

    override fun onDestroy() {
        if (::activeVoicePane.isInitialized) activeVoicePane.dispose()
        super.onDestroy()
    }

    private fun refreshHomeBadges() {
        val unreadPeers = dmEntries.filter { !it.isGroup && it.unreadCount > 0 }.flatMap { it.peerIds }.toSet()
        val groupDms = dmEntries.filter { it.isGroup }.map {
            HomeGroupDm(
                id = it.dmId,
                name = it.peerName.ifBlank { "그룹 메시지" },
                memberCount = (it.peerIds.size + 1).coerceAtLeast(2),
                unread = it.unreadCount > 0,
            )
        }
        friendHome.render(friends.map { it.copy(unread = it.id in unreadPeers) }, friendsLoading, friendsError, groupDms)
        val hasUnread = friends.any { it.id in unreadPeers } || groupDms.any { it.unread }
        homeUnreadDot.visibility = if (hasUnread) View.VISIBLE else View.GONE
    }

    private fun openGroupDm(group: HomeGroupDm) {
        val current = session ?: return
        dmRequest++
        dmChat.open(
            current.token,
            null,
            ChannelItem(id = group.id, name = group.name, type = "dm", myPermissions = "1"),
            profile = null,
            onRead = { channelId, messageId -> dmConnection.ack(channelId, messageId) },
        )
    }

    private fun maybeRequestNotificationPermission(autoOnly: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (autoOnly && PushManager.wasPermissionPrompted(this)) return
        PushManager.markPermissionPrompted(this)
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun consumePendingNotificationTarget() {
        val target = pendingNotificationTarget ?: return
        val current = session ?: return
        pendingNotificationTarget = null
        val reqId = ++notifOpenReqId
        if (::settingsPane.isInitialized) settingsPane.close()
        roomSheet?.dismiss()
        if (::activeVoicePane.isInitialized) activeVoicePane.close()

        when (target.conversationType) {
            "dm", "group_dm" -> {
                showFriendHome()
                lifecycleScope.launch {
                    val dms = runCatching { BackspaceApi.getDmChannels(current.token, current.username) }.getOrNull()
                    if (reqId != notifOpenReqId || session?.token != current.token) return@launch
                    val matched = dms?.firstOrNull { it.id == target.conversationId }
                    if (matched == null) {
                        android.widget.Toast.makeText(this@MainActivity, "대화에 접근할 수 없습니다", android.widget.Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val profile = if (!matched.isGroup) {
                        friends.firstOrNull { it.id in matched.peerIds }
                    } else {
                        null
                    }
                    dmChat.open(
                        current.token,
                        null,
                        ChannelItem(id = matched.id, name = profile?.name ?: matched.name, type = "dm", myPermissions = "1"),
                        profile = profile,
                        onRead = { channelId, messageId -> dmConnection.ack(channelId, messageId) },
                    )
                }
            }
            "channel", "voice_channel" -> {
                val sid = target.spaceId ?: return
                showChannelNavigation()
                selectedSpaceId = sid
                renderSpaces()
                lifecycleScope.launch {
                    val detail = runCatching { BackspaceApi.getSpaceDetail(current.token, sid) }.getOrNull()
                    if (reqId != notifOpenReqId || session?.token != current.token) return@launch
                    val channel = detail?.channels?.firstOrNull { it.id == target.conversationId }
                    if (channel == null) {
                        android.widget.Toast.makeText(this@MainActivity, "채널에 접근할 수 없습니다", android.widget.Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    categories = detail.categories
                    channels = detail.channels
                    if (detail.members.isNotEmpty()) {
                        spaceMemberNamesBySpace[sid] = detail.members.associate { it.userId to it.name }
                    }
                    renderChannels()
                    dmChat.close()
                    chatPane?.open(current.token, sid, channel)
                }
            }
        }
    }

    private fun openFriendDm(friend: HomeFriend) {
        val current = session ?: return
        val request = ++dmRequest
        lifecycleScope.launch {
            val result = runCatching { BackspaceApi.openFriendDm(current.token, friend.id) }
            if (request != dmRequest || session?.token != current.token || friendHome.visibility != View.VISIBLE) return@launch
            result.onSuccess { id ->
                dmChat.open(current.token, null,
                    ChannelItem(id = id, name = friend.name, type = "dm", myPermissions = "1"),
                    profile = friend,
                    onRead = { channelId, messageId -> dmConnection.ack(channelId, messageId) },
                )
            }.onFailure {
                android.widget.Toast.makeText(this@MainActivity, it.message ?: "대화를 열지 못했습니다", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showFriendHome() {
        dmRequest++
        dmChat.close()
        chatPane?.close()
        channelNavigation.visibility = View.GONE
        friendHome.visibility = View.VISIBLE
        renderSpaces()
        loadFriends()
    }

    private fun showChannelNavigation() {
        dmRequest++
        dmChat.close()
        friendHome.visibility = View.GONE
        channelNavigation.visibility = View.VISIBLE
        renderSpaces()
    }

    private fun loadFriends() {
        val current = session ?: return
        val request = ++friendsRequest
        friendsLoading = true
        friendsError = null
        refreshHomeBadges()
        lifecycleScope.launch {
            val result = runCatching { BackspaceApi.getHomeFriends(current.token) }
            if (request != friendsRequest || session?.token != current.token) return@launch
            friendsLoading = false
            result.onSuccess { friends = it }
                .onFailure { friendsError = it.message ?: "친구 목록을 불러오지 못했습니다" }
            refreshHomeBadges()
        }
    }

    private fun addHomeFriend() {
        val current = session ?: return
        lateinit var dialog: AddFriendDialog
        var pendingReqId = 0; var pending = emptyList<IncomingFriendRequest>(); val busyIds = mutableSetOf<String>()
        fun loadPending() {
            val reqId = ++pendingReqId
            dialog.setPendingRequests(pending, loading = true, busyIds = busyIds)
            lifecycleScope.launch {
                val res = runCatching { BackspaceApi.getIncomingFriendRequests(current.token) }
                if (!dialog.isShowing || session?.token != current.token || reqId != pendingReqId) return@launch
                res.onSuccess { pending = it; dialog.setPendingRequests(it, loading = false, busyIds = busyIds) }
                    .onFailure { dialog.setPendingRequests(pending, loading = false, error = it.message ?: "받은 친구 요청을 불러오지 못했습니다", busyIds = busyIds) }
            }
        }
        fun respondPending(req: IncomingFriendRequest, accept: Boolean) {
            if (!busyIds.add(req.id)) return
            dialog.setPendingRequests(pending, loading = false, busyIds = busyIds)
            lifecycleScope.launch {
                val res = runCatching { BackspaceApi.respondToFriendRequest(current.token, req.id, accept) }
                busyIds.remove(req.id)
                if (res.isSuccess && accept && session?.token == current.token) loadFriends()
                if (!dialog.isShowing || session?.token != current.token) return@launch
                res.onSuccess {
                    android.widget.Toast.makeText(this@MainActivity, if (accept) "친구 요청을 수락했습니다" else "친구 요청을 거절했습니다", android.widget.Toast.LENGTH_SHORT).show()
                    loadPending()
                }.onFailure { dialog.setPendingRequests(pending, loading = false, error = it.message ?: "친구 요청을 처리하지 못했습니다", busyIds = busyIds) }
            }
        }
        dialog = AddFriendDialog(this, { r, a -> respondPending(r, a) }, { loadPending() }) { username ->
            dialog.setSending(true)
            lifecycleScope.launch {
                val result = runCatching { BackspaceApi.sendHomeFriendRequest(current.token, username) }
                if (!dialog.isShowing || session?.token != current.token) return@launch
                dialog.setSending(false)
                result.onSuccess {
                    dialog.dismiss()
                    android.widget.Toast.makeText(this@MainActivity, "친구 요청을 보냈습니다", android.widget.Toast.LENGTH_SHORT).show()
                }.onFailure {
                    dialog.showError(it.message ?: "친구 요청을 보내지 못했습니다")
                }
            }
        }
        dialog.show()
        loadPending()
    }

    private fun buildMainView(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(COLOR_SURFACE, 20).apply {
                setStroke(dp(1), Color.parseColor("#484354"))
            }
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
        val settingsBtn = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings); contentDescription = "설정"
            background = roundedBg(COLOR_SURFACE, 12); scaleType = android.widget.ImageView.ScaleType.CENTER
            setOnClickListener { session?.let { settingsPane.open(it) } }
        }
        header.addView(userTitleText, LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(settingsBtn, LinearLayout.LayoutParams(dp(48), dp(48)))

        statusBannerText = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, dp(6))
        }

        val spacesHeader = android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_backspace)
            contentDescription = "Backspace 친구 홈"
            isFocusable = true
            background = roundedBg(COLOR_SURFACE, 15)
            clipToOutline = true
            setOnClickListener { showFriendHome() }
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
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
        val search = EditText(this).apply {
            hint = "채널 검색"
            isSingleLine = true
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(12), 0, dp(12), 0)
            background = roundedBg(COLOR_SURFACE, 12)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    channelSearch = s?.toString()?.trim().orEmpty()
                    renderChannels()
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
        }
        val spaceActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(search, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(styledButton("초대", COLOR_ACCENT, ::shareSpaceInvite), LinearLayout.LayoutParams(WRAP, WRAP).apply {
                marginStart = dp(8)
            })
        }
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
            isClickable = true
            isFocusable = true
            setOnClickListener { openActiveVoice() }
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
            leaveActiveVoice()
        }
        voiceButtons.addView(muteButton, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) })
        voiceButtons.addView(leaveButton, LinearLayout.LayoutParams(0, WRAP, 1f))
        voiceCard.addView(voiceTitleText)
        voiceCard.addView(voiceDetailText)
        voiceCard.addView(voiceButtons)

        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        homeIndicator = View(this@MainActivity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val homeTile = android.widget.FrameLayout(this).apply {
            addView(
                homeIndicator,
                android.widget.FrameLayout.LayoutParams(dp(4), dp(26), Gravity.START or Gravity.CENTER_VERTICAL),
            )
            addView(
                spacesHeader,
                android.widget.FrameLayout.LayoutParams(MATCH, dp(46), Gravity.CENTER_VERTICAL).apply {
                    marginStart = dp(6)
                    marginEnd = dp(1)
                },
            )
            homeUnreadDot = View(this@MainActivity).apply {
                visibility = View.GONE
                background = roundedBg(COLOR_ACCENT, 8)
            }
            addView(homeUnreadDot, android.widget.FrameLayout.LayoutParams(dp(9), dp(9), Gravity.END or Gravity.TOP))
        }
        val homeDivider = View(this).apply {
            background = roundedBg(COLOR_RAIL_DIVIDER, 1)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_BG, 16)
            setPadding(dp(6), dp(12), dp(6), dp(66))
            spacesScroll.setPadding(0, 0, 0, dp(12))
            spacesScroll.clipToPadding = false
            addView(homeTile, LinearLayout.LayoutParams(MATCH, dp(48)))
            addView(homeDivider, LinearLayout.LayoutParams(dp(28), dp(1).coerceAtLeast(1)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8); bottomMargin = dp(10) })
            addView(spacesScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        val channelPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, 22).apply { setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#383846")) }
            setPadding(dp(14), dp(14), dp(14), dp(6))
            addView(spaceTitle, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(statusBannerText, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) })
            addView(spaceActions, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
            addView(channelsScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        val navigationLayer = android.widget.FrameLayout(this)
        fun updateNavigation() {
            val overlay = chatPane?.visibility == View.VISIBLE || (::dmChat.isInitialized && dmChat.visibility == View.VISIBLE) || (::settingsPane.isInitialized && settingsPane.visibility == View.VISIBLE)
            navigationLayer.visibility = if (overlay) View.GONE else View.VISIBLE
        }
        val chat = TextChatPane(this, channelPane, ::loadSpaces, ::updateNavigation, onEnsureNotificationPermission = { maybeRequestNotificationPermission(autoOnly = false) }).also { chatPane = it }
        body.addView(rail, LinearLayout.LayoutParams(dp(64), MATCH).apply { marginEnd = dp(10) })
        val pane = android.widget.FrameLayout(this)
        channelNavigation = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(64))
            visibility = View.GONE
            addView(channelPane, LinearLayout.LayoutParams(0, MATCH, 1f))
        }
        friendHome = FriendHomePane(this, ::addHomeFriend, ::loadFriends, ::openFriendDm, ::openGroupDm)
        pane.addView(channelNavigation, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        pane.addView(friendHome, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        renderSpaces()
        dmChat = TextChatPane(this, friendHome, ::loadSpaces, ::updateNavigation, onEnsureNotificationPermission = { maybeRequestNotificationPermission(autoOnly = false) })
        body.addView(pane, LinearLayout.LayoutParams(0, MATCH, 1f))
        val content = android.widget.FrameLayout(this)
        navigationLayer.addView(body, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        header.elevation = dp(8).toFloat()
        navigationLayer.addView(header, android.widget.FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        content.addView(navigationLayer, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        content.addView(chat, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        content.addView(dmChat, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        settingsPane = UserSettingsPane(
            act = this,
            onSessionUpdated = ::applySessionUpdate,
            onLogout = ::logout,
            onNavigationChanged = ::updateNavigation,
            onDisplayScaleChanged = { recreate() },
            onRequestMicPermission = {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    settingsPane.refreshVoiceState()
                } else {
                    settingsMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
        )
        content.addView(settingsPane, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        activeVoicePane = ActiveVoicePane(
            act = this,
            onToggleMute = { VoiceSessionService.toggleMute(this) },
            onHangUp = { leaveActiveVoice() },
            onOpenChat = { openActiveVoiceChat() },
            onVisibilityChanged = { renderVoiceBar() },
            onRemoteAudioMixChanged = { volumeKey, trackType, volumePercent, muted ->
                VoiceSessionService.setRemoteAudioMix(this, volumeKey, trackType, volumePercent, muted)
            },
        )
        content.addView(activeVoicePane, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        container.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(6) })
        container.addView(voiceCard, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        return container
    }

    private fun observeVoiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceStateStore.state.collect { state ->
                    voiceState = state
                    if (state.phase == VoicePhase.IDLE) {
                        activeVoiceChannel = null
                        activeVoiceSpaceId = null
                        activeVoicePane.close()
                    }
                    renderVoiceBar()
                    renderActiveVoice()
                    updateRoomSheet()
                    renderChannels()
                }
            }
        }
    }

    private fun renderAuthMode() {
        val current = session
        if (current == null) {
            applyPasswordMask(passwordInput)
            loginContainer.visibility = View.VISIBLE
            mainContainer.visibility = View.GONE
        } else {
            loginContainer.visibility = View.GONE
            mainContainer.visibility = View.VISIBLE
            userTitleText.text = current.displayName
        }
    }

    private fun applyPasswordMask(input: EditText) {
        val sel = input.selectionEnd.coerceIn(0, input.text?.length ?: 0)
        input.maxLines = 1
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        input.transformationMethod = PasswordTransformationMethod.getInstance()
        input.typeface = Typeface.DEFAULT
        input.setSelection(sel)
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
                    maybeRequestNotificationPermission(autoOnly = true)
                    PushManager.syncRegistration(applicationContext, auth.token)
                    loadSpaces()
                    session?.token?.let(dmConnection::start)
                    showFriendHome()
                    consumePendingNotificationTarget()
                }
                .onFailure { err ->
                    loginStatusText.text = err.message ?: "로그인에 실패했습니다"
                }
            loginButton.isEnabled = true
        }
    }

    private fun openSpaceActionDialog() {
        val current = session ?: return
        lateinit var dialog: SpaceActionDialog
        dialog = SpaceActionDialog(
            context = this,
            onCreate = { name, visibility, description ->
                dialog.setBusy(true)
                lifecycleScope.launch {
                    val res = runCatching { BackspaceApi.createSpace(current.token, name, visibility, description) }
                    if (!dialog.isShowing || session?.token != current.token) return@launch
                    dialog.setBusy(false)
                    res.onSuccess { created ->
                        dialog.dismiss()
                        loadSpaces(preferredSpaceId = created.id, openSelectedSpace = true)
                        android.widget.Toast.makeText(this@MainActivity, "'${created.name}' 스페이스를 만들었습니다", android.widget.Toast.LENGTH_SHORT).show()
                    }.onFailure { dialog.showError(it.message ?: "스페이스를 만들지 못했습니다") }
                }
            },
            onJoin = { rawInvite ->
                dialog.setBusy(true)
                lifecycleScope.launch {
                    val res = runCatching { BackspaceApi.joinSpace(current.token, rawInvite) }
                    if (!dialog.isShowing || session?.token != current.token) return@launch
                    dialog.setBusy(false)
                    res.onSuccess { outcome ->
                        when (outcome) {
                            is BackspaceApi.SpaceJoinResult.Joined -> {
                                dialog.dismiss()
                                loadSpaces(preferredSpaceId = outcome.space.id, openSelectedSpace = true)
                                android.widget.Toast.makeText(this@MainActivity, "'${outcome.space.name}' 스페이스에 참가했습니다", android.widget.Toast.LENGTH_SHORT).show()
                            }
                            is BackspaceApi.SpaceJoinResult.RequestRequired -> dialog.showJoinRequestForm(outcome.spaceId)
                            BackspaceApi.SpaceJoinResult.RequestPending -> dialog.showInfo("이미 참가 신청을 보냈습니다. 관리자 승인을 기다려 주세요.")
                        }
                    }.onFailure { dialog.showError(it.message ?: "스페이스에 참가하지 못했습니다") }
                }
            },
            onRequestJoin = { spaceId, message ->
                dialog.setBusy(true)
                lifecycleScope.launch {
                    val res = runCatching { BackspaceApi.requestJoinSpace(current.token, spaceId, message) }
                    if (!dialog.isShowing || session?.token != current.token) return@launch
                    dialog.setBusy(false)
                    res.onSuccess {
                        dialog.dismiss()
                        android.widget.Toast.makeText(this@MainActivity, "참가 신청을 보냈습니다", android.widget.Toast.LENGTH_SHORT).show()
                    }.onFailure { dialog.showError(it.message ?: "참가 신청을 보내지 못했습니다") }
                }
            },
        )
        dialog.show()
    }

    private fun loadSpaces() = loadSpaces(preferredSpaceId = null, openSelectedSpace = false)

    private fun loadSpaces(preferredSpaceId: String?, openSelectedSpace: Boolean) {
        val current = session ?: return; val reqId = ++spacesReqId
        statusBannerText.text = "스페이스 불러오는 중..."
        lifecycleScope.launch {
            runCatching { BackspaceApi.getSpaces(current.token) }
                .onSuccess { list ->
                    if (reqId != spacesReqId || session?.token != current.token) return@onSuccess
                    spaces = list
                    if (preferredSpaceId != null && list.any { it.id == preferredSpaceId }) {
                        selectedSpaceId = preferredSpaceId
                    } else if (selectedSpaceId == null || list.none { it.id == selectedSpaceId }) {
                        selectedSpaceId = list.firstOrNull()?.id
                    }
                    renderSpaces()
                    if (openSelectedSpace && selectedSpaceId != null) showChannelNavigation()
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
                    if (detail.members.isNotEmpty()) {
                        spaceMemberNamesBySpace[spaceId] = detail.members.associate { it.userId to it.name }
                        renderChannels(); updateRoomSheet(); renderVoiceBar(); renderActiveVoice()
                    }
                    statusBannerText.text = if (channels.isEmpty()) "접근 가능한 채널이 없습니다" else "텍스트 ${channels.count { it.isText }}개 · 음성 ${channels.count { !it.isText }}개"
                    chatPane?.currentId()?.let { id -> channels.firstOrNull { it.id == id }?.let { chatPane?.sync(current.token, it) } ?: run { chatPane?.close(); statusBannerText.text = "선택한 채널에 더 이상 접근할 수 없습니다" } }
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
        val lavenderAccent = android.graphics.Color.parseColor("#C4B5FD")
        val selectedFill = android.graphics.Color.parseColor("#3B3165")
        val idleFill = android.graphics.Color.parseColor("#252530")
        val idleStroke = android.graphics.Color.parseColor("#343440")
        val selectedText = android.graphics.Color.parseColor("#F3EEFF")
        val idleText = android.graphics.Color.parseColor("#D8D8DE")
        val rippleColor = android.graphics.Color.parseColor("#33C4B5FD")
        val homeSelected = friendHome.visibility == View.VISIBLE
        homeIndicator.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(2).toFloat()
            setColor(if (homeSelected) lavenderAccent else android.graphics.Color.TRANSPARENT)
        }
        (homeIndicator.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            lp.height = dp(if (homeSelected) 26 else 8)
            homeIndicator.layoutParams = lp
        }
        spacesHeader.background = roundedBg(if (homeSelected) selectedFill else idleFill, 15).apply {
            setStroke(dp(if (homeSelected) 2 else 1), if (homeSelected) lavenderAccent else idleStroke)
        }
        spaces.forEach { space ->
            val selected = channelNavigation.visibility == View.VISIBLE && space.id == selectedSpaceId
            val initials = space.name.trim().take(2).uppercase().ifEmpty { "?" }
            val corner = dp(15).toFloat()
            val tileBg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = corner
                setColor(if (selected) selectedFill else idleFill)
                setStroke(dp(if (selected) 2 else 1), if (selected) lavenderAccent else idleStroke)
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
                    setColor(if (selected) lavenderAccent else android.graphics.Color.TRANSPARENT)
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
        spacesRow.addView(
            buildAddSpaceItem(),
            LinearLayout.LayoutParams(MATCH, dp(52)).apply { bottomMargin = dp(8) },
        )
    }

    private fun buildAddSpaceItem(): View {
        val addBtn = TextView(this).apply {
            text = "+"
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(Color.parseColor("#C4B5FD"))
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.parseColor("#33C4B5FD")),
                roundedBg(Color.parseColor("#221F33"), 15).apply {
                    setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#453C6B"))
                },
                roundedBg(Color.WHITE, 15),
            )
            isClickable = true
            isFocusable = true
            contentDescription = "스페이스 추가"
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
            setOnClickListener { openSpaceActionDialog() }
        }
        return android.widget.FrameLayout(this).apply {
            minimumHeight = dp(52)
            addView(
                addBtn,
                android.widget.FrameLayout.LayoutParams(MATCH, dp(48), Gravity.CENTER_VERTICAL).apply {
                    marginStart = dp(6)
                    marginEnd = dp(1)
                },
            )
        }
    }

    private var channelSearch = ""
    private var roomSheet: VoiceRoomSheet? = null
    private var sheetChannel: ChannelItem? = null
    private var joinMuted = false

    private fun openRoomSheet(channel: ChannelItem) {
        roomSheet?.dismiss()
        sheetChannel = channel
        joinMuted = false
        roomSheet = VoiceRoomSheet(this, channel.name,
            onJoin = { requestJoinVoice(channel) },
            onLeave = { VoiceSessionService.leave(this) },
            onMute = {
                if (voiceState.channelId == channel.id && voiceState.phase == VoicePhase.CONNECTED) {
                    VoiceSessionService.toggleMute(this)
                } else {
                    joinMuted = !joinMuted
                    updateRoomSheet()
                }
            },
            onChat = {
                roomSheet?.dismiss()
                session?.token?.let {
                    dmChat.close()
                    chatPane?.open(it, selectedSpaceId, channel)
                }
            },
            onDismiss = { if (sheetChannel?.id == channel.id) { sheetChannel = null; roomSheet = null } },
        ).also { it.show() }
        updateRoomSheet()
    }

    private fun updateRoomSheet() {
        val channel = sheetChannel ?: return
        val state = voiceState
        val sameRoom = state.channelId == channel.id
        val joining = sameRoom && (state.phase == VoicePhase.CONNECTING || state.phase == VoicePhase.RECONNECTING)
        val liveNames = if (sameRoom && state.participantTiles.isNotEmpty()) resolvedActiveParticipantNames() else emptyList()
        val shownParticipants = if (liveNames.isNotEmpty()) liveNames else prejoinParticipantNames(channel.id, selectedSpaceId)
        roomSheet?.render(
            joined = sameRoom && state.phase == VoicePhase.CONNECTED,
            connecting = joining,
            muted = if (sameRoom) state.muted else joinMuted,
            participants = shownParticipants,
            canJoin = channel.can(ChannelItem.CONNECT),
            error = state.message.takeIf { sameRoom && state.phase == VoicePhase.ERROR },
            presenceSynced = voicePresence.synced,
        )
    }

    private fun shareSpaceInvite() {
        val current = session ?: return
        val spaceId = selectedSpaceId ?: return
        lifecycleScope.launch {
            val result = runCatching { BackspaceApi.createSpaceInvite(current.token, spaceId) }
            if (session?.token != current.token || selectedSpaceId != spaceId) return@launch
            result.onSuccess { url ->
                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, url)
                }
                startActivity(android.content.Intent.createChooser(share, "스페이스 초대"))
            }.onFailure {
                android.widget.Toast.makeText(this@MainActivity, "초대 링크를 만들 수 없습니다. 초대 권한을 확인하세요.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderChannels() {
        channelsList.removeAllViews()
        val visible = channels.filter { it.name.contains(channelSearch, ignoreCase = true) }
        if (showChannelEmpty(this, channelsList, channelsLoading, channelsError, channels.isEmpty()) {
                selectedSpaceId?.let(::loadVoiceChannels)
            }) return
        if (visible.isEmpty()) {
            channelsList.addView(sectionLabel("검색 결과가 없습니다"))
            return
        }
        groupChannels(categories, visible).forEach { (category, channel) ->
            if (category != null) {
                channelsList.addView(sectionLabel(category.name).apply { setPadding(dp(4), dp(14), 0, dp(6)) })
                return@forEach
            }
            val item = channel ?: return@forEach
            val active = voiceState.channelId == item.id &&
                voiceState.phase != VoicePhase.IDLE && voiceState.phase != VoicePhase.ERROR
            val occupants = if (!item.isText) {
                if (active && voiceState.participantTiles.isNotEmpty()) resolvedActiveParticipantNames()
                else prejoinParticipantNames(item.id, selectedSpaceId)
            } else emptyList()
            val row = styledButton(if (item.isText) "#  ${item.name}" else item.name,
                if (active) COLOR_ACTIVE else COLOR_SURFACE) {
                if (item.isText) session?.token?.let { chatPane?.open(it, selectedSpaceId, item) }
                else if (active) openActiveVoice()
                else openRoomSheet(item)
            }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                background = roundedBg(if (active) COLOR_ACTIVE else COLOR_SURFACE, 12).apply {
                    setStroke(dp(1).coerceAtLeast(1), Color.parseColor(if (active) "#665A9A" else "#383846"))
                }
                minHeight = dp(48)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                if (!item.isText) {
                    setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_mic, 0, 0, 0)
                    compoundDrawablePadding = dp(10)
                }
                contentDescription = when {
                    item.isText -> "${item.name}, 텍스트 채널"
                    active -> "${item.name}, 음성 채널, 참여 중"
                    occupants.isNotEmpty() -> "${item.name}, 음성 채널, 참여자 ${occupants.size}명: ${occupants.joinToString(", ")}"
                    else -> "${item.name}, 음성 채널"
                }
            }
            channelsList.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(if (occupants.isEmpty()) 6 else 2)
            })
            if (occupants.isNotEmpty()) {
                val sub = TextView(this).apply {
                    text = "참여 중 (${occupants.size}) · ${occupants.joinToString(", ")}"
                    textSize = 12f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(if (active) Color.parseColor("#C4B5FD") else COLOR_MUTED)
                    setPadding(dp(38), 0, dp(12), dp(8))
                    setOnClickListener { if (active) openActiveVoice() else openRoomSheet(item) }
                }
                channelsList.addView(sub, LinearLayout.LayoutParams(MATCH, WRAP))
            }
        }
    }

    private fun renderVoiceBar() {
        if (voiceState.phase == VoicePhase.IDLE || activeVoicePane.visibility == View.VISIBLE) {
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
        voiceTitleText.text = "${voiceState.channelName ?: "음성 채널"} · $statusLabel  ↗"
        val names = resolvedActiveParticipantNames().ifEmpty { voiceState.participants }
        val detail = buildString {
            if (names.isNotEmpty()) {
                append("참여자: ")
                append(names.joinToString(", "))
            }
            if (voiceState.screenShareTiles.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append("화면 공유 ${voiceState.screenShareTiles.size}개")
            }
            voiceState.message?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append("\n")
                append(it)
            }
        }
        voiceDetailText.text = detail
        muteButton.text = if (voiceState.muted) "음소거 해제" else "음소거"
        leaveButton.text = if (voiceState.phase == VoicePhase.ERROR) "닫기" else "나가기"
        val connected = voiceState.phase == VoicePhase.CONNECTED || voiceState.phase == VoicePhase.RECONNECTING
        muteButton.isEnabled = connected
    }

    private fun openActiveVoice() {
        if (voiceState.phase == VoicePhase.IDLE) return
        activeVoicePane.open()
        renderActiveVoice()
    }

    private fun renderActiveVoice() {
        if (activeVoicePane.visibility != View.VISIBLE) return
        val channelId = voiceState.channelId
        val resolvedTiles = resolvedActiveParticipantTiles()
        val resolvedShares = resolvedActiveScreenShareTiles()
        val prejoin = channelId?.let { prejoinParticipantNames(it, activeVoiceSpaceId ?: voicePresence.channelToSpace[it]) }.orEmpty()
        activeVoicePane.render(
            state = voiceState,
            tiles = resolvedTiles,
            screenShares = resolvedShares,
            prejoinNames = prejoin,
            canOpenChat = resolveActiveVoiceTarget() != null,
        )
    }

    private fun leaveActiveVoice() {
        activeVoicePane.close()
        if (voiceState.phase == VoicePhase.ERROR) {
            VoiceStateStore.reset()
        } else {
            VoiceSessionService.leave(this)
        }
    }

    private fun openActiveVoiceChat() {
        val current = session ?: return
        val (spaceId, channel) = resolveActiveVoiceTarget() ?: return
        activeVoicePane.close()
        dmChat.close()
        chatPane?.open(current.token, spaceId, channel)
    }

    private fun resolveActiveVoiceTarget(): Pair<String?, ChannelItem>? {
        val channelId = voiceState.channelId ?: return null
        activeVoiceChannel?.takeIf { it.id == channelId }?.let { return activeVoiceSpaceId to it }
        channels.firstOrNull { it.id == channelId }?.let { return selectedSpaceId to it }
        return voicePresence.voiceChannels[channelId]?.let { (sid, ch) -> sid.ifBlank { null } to ch }
    }

    private fun prejoinParticipantNames(channelId: String, spaceIdHint: String?): List<String> {
        val sid = spaceIdHint ?: voicePresence.channelToSpace[channelId]
        val extra = sid?.let(spaceMemberNamesBySpace::get).orEmpty()
        return voicePresence.participantNames(channelId, extra)
    }

    private fun resolvedActiveParticipantTiles(): List<VoiceParticipant> {
        val channelId = voiceState.channelId
        val sid = activeVoiceSpaceId ?: channelId?.let(voicePresence.channelToSpace::get)
        val extra = sid?.let(spaceMemberNamesBySpace::get).orEmpty()
        return voiceState.participantTiles.map { tile ->
            val resolved = tile.userId?.let { uid ->
                voicePresence.resolveName(channelId, uid, extra, fallback = tile.name)
            } ?: tile.name
            if (resolved == tile.name) tile else tile.copy(name = resolved)
        }
    }

    private fun resolvedActiveScreenShareTiles(): List<VoiceScreenShareTile> {
        val channelId = voiceState.channelId
        val sid = activeVoiceSpaceId ?: channelId?.let(voicePresence.channelToSpace::get)
        val extra = sid?.let(spaceMemberNamesBySpace::get).orEmpty()
        return voiceState.screenShareTiles.map { share ->
            val resolved = share.userId?.let { uid ->
                voicePresence.resolveName(channelId, uid, extra, fallback = share.ownerName)
            } ?: share.ownerName
            if (resolved == share.ownerName) share else share.copy(ownerName = resolved)
        }
    }

    private fun resolvedActiveParticipantNames(): List<String> =
        resolvedActiveParticipantTiles().map { if (it.isLocal) "${it.name} (나)" else it.name }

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
        activeVoiceChannel = channel
        activeVoiceSpaceId = selectedSpaceId
        roomSheet?.dismiss()
        VoiceSessionService.join(this, current.token, channel.id, channel.name, joinMuted || !channel.can(21))
        activeVoicePane.open()
        renderActiveVoice()
    }

    private fun applySessionUpdate(updated: AuthSession) {
        val tokenChanged = session?.token != updated.token
        session = updated; sessionStore.save(updated); userTitleText.text = updated.displayName
        if (tokenChanged) {
            restartDmConnection()
            PushManager.syncRegistration(applicationContext, updated.token, force = true)
        }
    }
    private fun logout() {
        val previousToken = session?.token
        pendingNotificationTarget = null
        notifOpenReqId++
        PushManager.unregisterOnLogout(applicationContext, previousToken)
        if (::settingsPane.isInitialized) settingsPane.close()
        dmRequest++
        dmRetry?.cancel()
        dmConnection.stop()
        activeVoicePane.close()
        roomSheet?.dismiss(); roomSheet = null; sheetChannel = null
        dmChat.close()
        dmEntries = emptyList()
        friends = emptyList()
        voicePresence = VoicePresenceSnapshot()
        spaceMemberNamesBySpace.clear()
        activeVoiceChannel = null; activeVoiceSpaceId = null
        refreshHomeBadges()
        VoiceSessionService.leave(this)
        sessionStore.clear()
        BackspaceApi.clearAvatarCache()
        VoiceVolumeStore(this).clearAll()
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
        const val STATE_SETTINGS_MODE = "settings_mode"

        val COLOR_BG = Color.parseColor("#0B0B10")
        val COLOR_CARD = Color.parseColor("#1A1A23")
        val COLOR_SURFACE = Color.parseColor("#252530")
        val COLOR_ACCENT = Color.parseColor("#7C6CF6")
        val COLOR_ACTIVE = Color.parseColor("#302951")
        val COLOR_DANGER = Color.parseColor("#C93B4B")
        val COLOR_TEXT = Color.parseColor("#EFEFEF")
        val COLOR_MUTED = Color.parseColor("#A0A0AA")
        val COLOR_RAIL_DIVIDER = Color.parseColor("#3E3E4B")
    }
}

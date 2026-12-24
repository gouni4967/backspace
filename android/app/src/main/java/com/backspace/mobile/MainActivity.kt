package com.backspace.mobile

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.Rational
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import com.backspace.mobile.voice.AppSoundPlayer
import com.backspace.mobile.voice.ScreenSharePolicy
import com.backspace.mobile.voice.ScreenShareQualityPreset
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
    private lateinit var spaceManageButton: android.widget.Button
    private var categories: List<com.backspace.mobile.data.CategoryItem> = emptyList(); private var channels: List<ChannelItem> = emptyList()
    private var channelsLoading = false; private var channelsError: String? = null; private var spacesReqId = 0; private var detailReqId = 0; private var chatPane: TextChatPane? = null
    private var pendingJoinChannel: ChannelItem? = null
    private var pendingScreenShareSessionId: Long = 0L
    private var pendingScreenShareIncludeAudio: Boolean = false
    private var pendingScreenSharePreset: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT
    private var pendingNotificationTarget: PushNotificationTarget? = null
    private var notifOpenReqId = 0
    private var voiceState: VoiceUiState = VoiceUiState()
    private var voicePresence: VoicePresenceSnapshot = VoicePresenceSnapshot()
    private val spaceMemberNamesBySpace = LinkedHashMap<String, Map<String, String>>()
    private lateinit var activeVoicePane: ActiveVoicePane
    private var activeVoiceChannel: ChannelItem? = null
    private var activeVoiceSpaceId: String? = null
    private var isScreenShareFullscreen: Boolean = false
    private var rootView: LinearLayout? = null
    private var mainContentView: android.widget.FrameLayout? = null

    private lateinit var loginContainer: LinearLayout
    private lateinit var mainContainer: LinearLayout
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var loginButton: Button
    private lateinit var loginStatusText: TextView

    private lateinit var profileAvatarBox: android.widget.FrameLayout
    private lateinit var profileAvatarInitial: TextView
    private lateinit var profileAvatarImage: android.widget.ImageView
    private var selfProfileReqId = 0
    private var selfProfileJob: kotlinx.coroutines.Job? = null
    private var profileAvatarReqId = 0
    private var profileAvatarJob: kotlinx.coroutines.Job? = null
    private lateinit var userTitleText: TextView
    private lateinit var statusBannerText: TextView
    private lateinit var spacesRow: LinearLayout
    private lateinit var channelsList: LinearLayout

    private lateinit var voiceCard: LinearLayout
    private lateinit var voiceTitleText: TextView
    private lateinit var voiceDetailText: TextView
    private lateinit var muteButton: Button
    private lateinit var remoteMicMuteButton: android.widget.ImageButton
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
            statusBannerText.text = getString(R.string.nav_mic_permission_required)
            android.widget.Toast.makeText(this, statusBannerText.text, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private val settingsMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (::settingsPane.isInitialized) settingsPane.refreshVoiceState()
        if (!granted) {
            android.widget.Toast.makeText(this, getString(R.string.nav_mic_permission_denied), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private var pendingCallCameraSession = 0L
    private val callCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val requestedSession = pendingCallCameraSession
        pendingCallCameraSession = 0L
        val state = VoiceStateStore.state.value
        if (granted && requestedSession != 0L && state.sessionId == requestedSession &&
            state.phase == VoicePhase.CONNECTED
        ) VoiceSessionService.setCameraEnabled(this, true)
    }

    private fun toggleCallCamera() {
        val state = VoiceStateStore.state.value
        if (state.cameraChanging) return
        if (state.cameraEnabled) VoiceSessionService.setCameraEnabled(this, false)
        else if (state.phase == VoicePhase.CONNECTED) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                VoiceSessionService.setCameraEnabled(this, true)
            } else {
                pendingCallCameraSession = state.sessionId
                callCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private val settingsCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (::settingsPane.isInitialized) settingsPane.onCameraPermissionResult(granted)
    }

    private val screenCaptureConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val expectedSessionId = pendingScreenShareSessionId
        val includeDeviceAudio = pendingScreenShareIncludeAudio
        val qualityPreset = pendingScreenSharePreset
        pendingScreenShareSessionId = 0L
        pendingScreenShareIncludeAudio = false
        pendingScreenSharePreset = ScreenShareQualityPreset.DEFAULT
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            android.widget.Toast.makeText(
                this,
                getString(R.string.screen_share_consent_cancelled),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return@registerForActivityResult
        }
        val currentState = VoiceStateStore.state.value
        if (currentState.phase != VoicePhase.CONNECTED ||
            currentState.sessionId == 0L ||
            (expectedSessionId != 0L && currentState.sessionId != expectedSessionId)
        ) {
            return@registerForActivityResult
        }
        if (!currentState.localScreenShare.canShare) {
            android.widget.Toast.makeText(
                this,
                getString(R.string.voice_service_screen_share_no_permission),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return@registerForActivityResult
        }
        VoiceSessionService.startScreenShare(
            context = this,
            sessionId = currentState.sessionId,
            resultCode = result.resultCode,
            mediaProjectionData = data,
            includeDeviceAudio = includeDeviceAudio,
            qualityPreset = qualityPreset,
        )
    }

    override fun attachBaseContext(newBase: Context) {
        val wrapped = AppSettingsStore.applyAppConfig(newBase)
        AppStrings.init(wrapped)
        super.attachBaseContext(wrapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppStrings.init(this)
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
            refreshSelfProfile()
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
        rootView = root
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            if (isScreenShareFullscreen && !isInPictureInPictureMode) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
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
            text = getString(R.string.app_name)
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
        }
        val subtitle = TextView(this).apply {
            text = getString(R.string.login_subtitle)
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(4), 0, dp(16))
        }
        usernameInput = EditText(this).apply {
            hint = getString(R.string.login_username_hint)
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isSingleLine = true
        }
        passwordInput = EditText(this).apply {
            hint = getString(R.string.login_password_hint)
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            applyPasswordMask(this)
        }
        loginButton = styledButton(getString(R.string.login_button), COLOR_ACCENT) {
            performLogin()
        }
        loginStatusText = TextView(this).apply {
            textSize = 13f
            setTextColor(COLOR_DANGER)
            setPadding(0, dp(10), 0, 0)
        }

        val settingsStore = AppSettingsStore(this)
        val currentLang = settingsStore.load().language
        val langToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            listOf(AppSettingsStore.LANG_KO to "한국어", AppSettingsStore.LANG_EN to "English").forEachIndexed { idx, (code, nativeName) ->
                val selected = currentLang == code
                addView(TextView(this@MainActivity).apply {
                    text = nativeName
                    textSize = 12f
                    setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (selected) Color.WHITE else COLOR_MUTED)
                    background = roundedBg(if (selected) COLOR_ACCENT else COLOR_SURFACE, 8)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    isClickable = true
                    isFocusable = true
                    contentDescription = if (selected) getString(R.string.common_selected_a11y, nativeName) else nativeName
                    setOnClickListener {
                        if (settingsStore.load().language != code) {
                            settingsStore.update { it.copy(language = code) }
                            AppStrings.init(this@MainActivity)
                            PushManager.ensureChannel(this@MainActivity)
                            VoiceSessionService.onLanguageChanged(this@MainActivity)
                            recreate()
                        }
                    }
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply {
                    if (idx > 0) marginStart = dp(6)
                })
            }
        }
        val logo = android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_backspace)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(logo, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(langToggle, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        card.addView(topRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })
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
            onIncomingMessageSound = { ev -> runOnUiThread {
                if (session == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@runOnUiThread
                val convType = if (ev.isDm) "dm" else "channel"
                if (ActiveConversationTracker.isViewing(convType, ev.conversationId)) return@runOnUiThread
                val settings = AppSettingsStore(this).load()
                if (ev.isDm || ev.mentionsSelf || settings.messageSoundAllChannels) {
                    AppSoundPlayer.play(this, AppSoundPlayer.SoundEffect.MESSAGE)
                }
            } },
            onChatRealtimeEvent = { ev -> runOnUiThread {
                if (session == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@runOnUiThread
                dmChat.receiveRealtimeEvent(ev)
                chatPane?.receiveRealtimeEvent(ev)
            } },
            onSelfUserResolved = { uid -> runOnUiThread {
                onSelfUserIdResolved(uid)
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

    private fun currentSelfUserId(): String? =
        session?.userId?.takeIf { it.isNotBlank() } ?: dmConnection.currentSelfUserId()

    private fun onSelfUserIdResolved(userId: String) {
        val clean = userId.trim().takeIf { it.isNotEmpty() } ?: return
        val current = session ?: return
        if (current.userId != clean) {
            val updated = current.copy(userId = clean)
            session = updated
            sessionStore.save(updated)
            renderOwnProfileAvatar(updated)
        }
        chatPane?.onSelfUserResolved()
        if (::dmChat.isInitialized) dmChat.onSelfUserResolved()
    }

    private fun refreshSelfProfile() {
        val current = session ?: return
        selfProfileJob?.cancel()
        val reqId = ++selfProfileReqId
        selfProfileJob = lifecycleScope.launch {
            val me = runCatching { BackspaceApi.getMe(current.token) }.getOrNull() ?: return@launch
            val latest = session ?: return@launch
            if (reqId != selfProfileReqId || latest.token != current.token) return@launch
            val resolvedId = me.id.ifBlank { latest.userId }
            val resolvedUsername = me.username.ifBlank { latest.username }
            val resolvedName = me.displayName.ifBlank { resolvedUsername }.ifBlank { latest.displayName }
            val updated = latest.copy(
                username = resolvedUsername,
                displayName = resolvedName,
                userId = resolvedId,
                avatar = me.avatar,
                avatarColor = me.avatarColor,
            )
            val userIdChanged = latest.userId != updated.userId
            if (updated != latest) {
                session = updated
                sessionStore.save(updated)
                userTitleText.text = updated.displayName
                renderOwnProfileAvatar(updated)
            } else if (
                !updated.avatar.isNullOrBlank() &&
                profileAvatarImage.visibility != View.VISIBLE &&
                profileAvatarJob?.isActive != true
            ) {
                renderOwnProfileAvatar(updated)
            }
            if (userIdChanged && updated.userId.isNotBlank()) {
                chatPane?.onSelfUserResolved()
                if (::dmChat.isInitialized) dmChat.onSelfUserResolved()
            }
        }
    }

    private fun renderOwnProfileAvatar(current: AuthSession?) {
        if (!::profileAvatarBox.isInitialized) return
        profileAvatarJob?.cancel()
        profileAvatarJob = null
        val reqId = ++profileAvatarReqId
        profileAvatarImage.setImageDrawable(null)
        profileAvatarImage.visibility = View.GONE
        if (current == null) {
            profileAvatarInitial.text = "?"
            profileAvatarBox.background = AvatarPalette.avatarDrawable(
                AvatarPalette.resolve(),
                0f,
                dp(1).coerceAtLeast(1),
                COLOR_PROFILE_AVATAR_RING,
                oval = true,
            )
            return
        }
        val effectiveName = current.displayName.ifBlank { current.username }
        val entry = AvatarPalette.resolve(
            id = current.userId.takeIf { it.isNotBlank() },
            name = effectiveName,
            avatarColor = current.avatarColor,
        )
        profileAvatarBox.background = AvatarPalette.avatarDrawable(
            entry,
            0f,
            dp(1).coerceAtLeast(1),
            COLOR_PROFILE_AVATAR_RING,
            oval = true,
        )
        profileAvatarInitial.text = effectiveName.trim().take(2).uppercase().ifEmpty { "?" }
        val path = current.avatar?.trim()?.takeIf { it.isNotEmpty() } ?: return
        BackspaceApi.getCachedAvatar(path)?.let { cached ->
            profileAvatarImage.setImageBitmap(cached)
            profileAvatarImage.visibility = View.VISIBLE
            return
        }
        val expectedToken = current.token
        val expectedUserId = current.userId
        val expectedUsername = current.username
        profileAvatarJob = lifecycleScope.launch {
            val bitmap = runCatching { BackspaceApi.loadChatAvatar(path) }.getOrNull() ?: return@launch
            val active = session ?: return@launch
            if (
                reqId != profileAvatarReqId ||
                active.token != expectedToken ||
                active.username != expectedUsername ||
                (expectedUserId.isNotEmpty() && active.userId.isNotEmpty() && active.userId != expectedUserId) ||
                active.avatar?.trim() != path
            ) {
                return@launch
            }
            profileAvatarImage.setImageBitmap(bitmap)
            profileAvatarImage.visibility = View.VISIBLE
        }
    }

    private fun restartDmConnection() { session?.token?.let(dmConnection::start) }

    override fun onStart() {
        super.onStart()
        ActiveConversationTracker.setForeground(true)
        syncPipParams()
        session?.token?.let {
            dmConnection.start(it)
            PushManager.syncRegistration(applicationContext, it)
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        ApkInstaller.onHostResumed(this)
    }

    override fun onStop() {
        ActiveConversationTracker.setForeground(false)
        val call = VoiceStateStore.state.value
        if (call.cameraEnabled || call.cameraChanging) VoiceSessionService.setCameraEnabled(this, false)
        if (::settingsPane.isInitialized) settingsPane.onHostStop()
        if (::activeVoicePane.isInitialized) activeVoicePane.releaseRenderers()
        if (call.phase == VoicePhase.CONNECTED || call.phase == VoicePhase.RECONNECTING) {
            BackspaceApi.trimMemoryCaches(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        }
        dmRetry?.cancel()
        dmConnection.stop()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        BackspaceApi.trimMemoryCaches(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        BackspaceApi.clearAvatarCache()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && shouldAutoEnterActiveVoicePip()) {
            enterActiveVoicePip()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isScreenShareFullscreen && !isInPictureInPictureMode) {
            applySystemBarsVisibility(hide = true)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::activeVoicePane.isInitialized) {
            activeVoicePane.setPipMode(isInPictureInPictureMode)
        }
        applyVoiceContainerChrome()
        renderVoiceBar()
        renderActiveVoice()
    }

    private fun setScreenShareFullscreen(enabled: Boolean) {
        val target = enabled && !isInPictureInPictureMode
        if (isScreenShareFullscreen == target) return
        isScreenShareFullscreen = target
        applyVoiceContainerChrome()
        applySystemBarsVisibility(hide = target)
    }

    private fun applyVoiceContainerChrome() {
        val edgeToEdge = isInPictureInPictureMode || isScreenShareFullscreen
        if (::mainContainer.isInitialized) {
            val pad = if (edgeToEdge) 0 else dp(10)
            mainContainer.setPadding(pad, pad, pad, pad)
        }
        mainContentView?.let { content ->
            val lp = content.layoutParams as? LinearLayout.LayoutParams ?: return@let
            val nextTop = if (edgeToEdge) 0 else dp(6)
            if (lp.topMargin != nextTop) {
                lp.topMargin = nextTop
                content.layoutParams = lp
            }
        }
    }

    private fun applySystemBarsVisibility(hide: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        rootView?.let { ViewCompat.requestApplyInsets(it) }
    }

    private fun supportsPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun canEnterActiveVoicePip(): Boolean {
        if (!supportsPip()) return false
        if (!AppSettingsStore(this).load().pipEnabled) return false
        if (!::activeVoicePane.isInitialized || activeVoicePane.visibility != View.VISIBLE) return false
        return voiceState.phase == VoicePhase.CONNECTED || voiceState.phase == VoicePhase.RECONNECTING
    }

    private fun shouldAutoEnterActiveVoicePip(): Boolean {
        if (!canEnterActiveVoicePip()) return false
        if (voiceState.localScreenShare.isActive && !ScreenSharePolicy.hasWatchedScreenShare(voiceState.screenShareTiles)) {
            return false
        }
        return true
    }

    private fun buildPipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val hasWatchedVideo = ScreenSharePolicy.hasWatchedVideoScreenShare(voiceState.screenShareTiles)
        val ratio = if (hasWatchedVideo) Rational(16, 9) else Rational(4, 3)
        val builder = PictureInPictureParams.Builder().setAspectRatio(ratio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(shouldAutoEnterActiveVoicePip())
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun syncPipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !supportsPip()) return
        val params = buildPipParams() ?: return
        runCatching { setPictureInPictureParams(params) }
    }

    private fun enterActiveVoicePip() {
        if (!canEnterActiveVoicePip() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val params = buildPipParams() ?: return
        runCatching { enterPictureInPictureMode(params) }
    }

    override fun onDestroy() {
        selfProfileJob?.cancel()
        profileAvatarJob?.cancel()
        chatPane?.cancelDraftUploads()
        if (::dmChat.isInitialized) dmChat.cancelDraftUploads()
        if (::activeVoicePane.isInitialized) activeVoicePane.dispose()
        super.onDestroy()
    }

    private fun refreshHomeBadges() {
        val unreadPeers = dmEntries.filter { !it.isGroup && it.unreadCount > 0 }.flatMap { it.peerIds }.toSet()
        val groupDms = dmEntries.filter { it.isGroup }.map {
            HomeGroupDm(
                id = it.dmId,
                name = it.peerName.ifBlank { getString(R.string.common_group_dm) },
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
            isGroupDm = true,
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
                        android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_dm_inaccessible), android.widget.Toast.LENGTH_SHORT).show()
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
                        isGroupDm = matched.isGroup,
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
                        android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_channel_inaccessible), android.widget.Toast.LENGTH_SHORT).show()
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
                android.widget.Toast.makeText(this@MainActivity, it.message ?: getString(R.string.nav_dm_open_failed), android.widget.Toast.LENGTH_LONG).show()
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
                .onFailure { friendsError = it.message ?: getString(R.string.nav_friends_load_failed) }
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
                    .onFailure { dialog.setPendingRequests(pending, loading = false, error = it.message ?: getString(R.string.nav_friend_requests_load_failed), busyIds = busyIds) }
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
                    android.widget.Toast.makeText(this@MainActivity, getString(if (accept) R.string.nav_friend_request_accepted else R.string.nav_friend_request_declined), android.widget.Toast.LENGTH_SHORT).show()
                    loadPending()
                }.onFailure { dialog.setPendingRequests(pending, loading = false, error = it.message ?: getString(R.string.nav_friend_request_action_failed), busyIds = busyIds) }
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
                    android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_friend_request_sent), android.widget.Toast.LENGTH_SHORT).show()
                }.onFailure {
                    dialog.showError(it.message ?: getString(R.string.nav_friend_request_send_failed))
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
        profileAvatarInitial = TextView(this).apply {
            text = "?"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        profileAvatarImage = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        profileAvatarBox = android.widget.FrameLayout(this).apply {
            clipToOutline = true
            contentDescription = getString(R.string.settings_tab_account)
            isFocusable = true
            setOnClickListener { session?.let { settingsPane.open(it, "ACCOUNT") } }
            profileAvatarInitial.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            profileAvatarImage.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(profileAvatarInitial, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            addView(profileAvatarImage, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        }
        header.addView(profileAvatarBox, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        userTitleText = TextView(this).apply {
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
        }
        val settingsBtn = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings); contentDescription = getString(R.string.nav_settings)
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

        spacesHeader = android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_backspace)
            contentDescription = getString(R.string.nav_friend_home_desc)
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
            text = getString(R.string.nav_space_default)
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_TEXT)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val search = EditText(this).apply {
            hint = getString(R.string.nav_search_channels_hint)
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
            addView(styledButton(getString(R.string.nav_invite), COLOR_ACCENT, ::shareSpaceInvite), LinearLayout.LayoutParams(WRAP, WRAP).apply {
                marginStart = dp(8)
            })
        }
        spaceManageButton = styledButton(getString(R.string.space_manage_title), COLOR_SURFACE) {
            val auth = session ?: return@styledButton
            val id = selectedSpaceId ?: return@styledButton
            SpaceManagementDialog(this, auth, id,
                isCurrent = { session?.token == auth.token && selectedSpaceId == id },
                onChanged = { loadVoiceChannels(id) },
                onInvite = ::shareSpaceInvite,
            ).open()
        }
        spaceManageButton.visibility = View.GONE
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
            gravity = Gravity.CENTER_VERTICAL
        }
        muteButton = styledButton(getString(R.string.voice_mute), COLOR_SURFACE) {
            VoiceSessionService.toggleMute(this)
        }
        remoteMicMuteButton = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_headphones)
            imageTintList = android.content.res.ColorStateList.valueOf(COLOR_TEXT)
            contentDescription = getString(R.string.voice_mute_remote_mics_desc)
            background = roundedBg(COLOR_SURFACE, 10)
            scaleType = android.widget.ImageView.ScaleType.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(0, 0, 0, 0)
            setOnClickListener { VoiceSessionService.toggleRemoteMicsMuted(this@MainActivity) }
        }
        leaveButton = styledButton(getString(R.string.voice_leave), COLOR_DANGER) {
            leaveActiveVoice()
        }
        voiceButtons.addView(muteButton, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) })
        voiceButtons.addView(remoteMicMuteButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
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
            addView(spaceManageButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
            addView(channelsScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        val navigationLayer = android.widget.FrameLayout(this)
        fun updateNavigation() {
            val overlay = chatPane?.visibility == View.VISIBLE || (::dmChat.isInitialized && dmChat.visibility == View.VISIBLE) || (::settingsPane.isInitialized && settingsPane.visibility == View.VISIBLE)
            navigationLayer.visibility = if (overlay) View.GONE else View.VISIBLE
        }
        val chat = TextChatPane(
            act = this,
            listPane = channelPane,
            onSpaceJoined = ::loadSpaces,
            onNavigationChanged = ::updateNavigation,
            onEnsureNotificationPermission = { maybeRequestNotificationPermission(autoOnly = false) },
            currentUserIdProvider = ::currentSelfUserId,
            onSendReactionAdd = { msgId, emoji -> dmConnection.sendReactionAdd(msgId, emoji) },
            onSendReactionRemove = { msgId, emoji -> dmConnection.sendReactionRemove(msgId, emoji) },
        ).also { chatPane = it }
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
        dmChat = TextChatPane(
            act = this,
            listPane = friendHome,
            onSpaceJoined = ::loadSpaces,
            onNavigationChanged = ::updateNavigation,
            onEnsureNotificationPermission = { maybeRequestNotificationPermission(autoOnly = false) },
            currentUserIdProvider = ::currentSelfUserId,
            onSendReactionAdd = { msgId, emoji -> dmConnection.sendReactionAdd(msgId, emoji) },
            onSendReactionRemove = { msgId, emoji -> dmConnection.sendReactionRemove(msgId, emoji) },
        )
        body.addView(pane, LinearLayout.LayoutParams(0, MATCH, 1f))
        val content = android.widget.FrameLayout(this).also { mainContentView = it }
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
            onRequestCameraPermission = {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    settingsPane.onCameraPermissionResult(true)
                } else {
                    settingsCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            onPipSettingChanged = {
                syncPipParams()
                renderActiveVoice()
            },
        )
        content.addView(settingsPane, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        activeVoicePane = ActiveVoicePane(
            act = this,
            onToggleMute = { VoiceSessionService.toggleMute(this) },
            onToggleRemoteMicsMute = { VoiceSessionService.toggleRemoteMicsMuted(this) },
            onHangUp = { leaveActiveVoice() },
            onOpenChat = { openActiveVoiceChat() },
            onToggleCamera = ::toggleCallCamera,
            onVisibilityChanged = {
                renderVoiceBar()
                syncPipParams()
            },
            onRemoteAudioMixChanged = { volumeKey, trackType, volumePercent, muted ->
                VoiceSessionService.setRemoteAudioMix(this, volumeKey, trackType, volumePercent, muted)
            },
            onEnterPip = if (supportsPip()) ::enterActiveVoicePip else null,
            onRequestStartScreenShare = ::requestStartScreenShare,
            onStopScreenShare = { VoiceSessionService.stopScreenShare(this) },
            onToggleScreenShareAudio = { enabled -> VoiceSessionService.setScreenShareDeviceAudio(this, enabled) },
            onSetScreenShareWatch = { sessionId, shareKey, watch ->
                VoiceSessionService.setScreenShareWatch(sessionId, shareKey, watch)
            },
            onFullscreenChanged = ::setScreenShareFullscreen,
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
                    syncPipParams()
                    updateRoomSheet()
                    renderChannels()
                }
            }
        }
    }

    private fun renderAuthMode() {
        val current = session
        if (current == null) {
            renderOwnProfileAvatar(null)
            applyPasswordMask(passwordInput)
            loginContainer.visibility = View.VISIBLE
            mainContainer.visibility = View.GONE
        } else {
            loginContainer.visibility = View.GONE
            mainContainer.visibility = View.VISIBLE
            userTitleText.text = current.displayName
            renderOwnProfileAvatar(current)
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
            loginStatusText.text = getString(R.string.login_empty_error)
            return
        }
        loginButton.isEnabled = false
        loginStatusText.text = getString(R.string.login_loading)
        lifecycleScope.launch {
            runCatching { BackspaceApi.login(user, pass) }
                .onSuccess { auth ->
                    selfProfileJob?.cancel()
                    selfProfileJob = null
                    selfProfileReqId++
                    profileAvatarJob?.cancel()
                    profileAvatarJob = null
                    profileAvatarReqId++
                    sessionStore.save(auth)
                    session = auth
                    passwordInput.text.clear()
                    loginStatusText.text = ""
                    renderAuthMode()
                    maybeRequestNotificationPermission(autoOnly = true)
                    PushManager.syncRegistration(applicationContext, auth.token)
                    refreshSelfProfile()
                    loadSpaces()
                    session?.token?.let(dmConnection::start)
                    showFriendHome()
                    consumePendingNotificationTarget()
                }
                .onFailure { err ->
                    loginStatusText.text = err.message ?: getString(R.string.login_failed)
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
                        android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_space_created, created.name), android.widget.Toast.LENGTH_SHORT).show()
                    }.onFailure { dialog.showError(it.message ?: getString(R.string.nav_space_create_failed)) }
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
                                android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_space_joined, outcome.space.name), android.widget.Toast.LENGTH_SHORT).show()
                            }
                            is BackspaceApi.SpaceJoinResult.RequestRequired -> dialog.showJoinRequestForm(outcome.spaceId)
                            BackspaceApi.SpaceJoinResult.RequestPending -> dialog.showInfo(getString(R.string.nav_space_join_pending))
                        }
                    }.onFailure { dialog.showError(it.message ?: getString(R.string.nav_space_join_failed)) }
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
                        android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_space_join_request_sent), android.widget.Toast.LENGTH_SHORT).show()
                    }.onFailure { dialog.showError(it.message ?: getString(R.string.nav_space_join_request_failed)) }
                }
            },
        )
        dialog.show()
    }

    private fun loadSpaces() = loadSpaces(preferredSpaceId = null, openSelectedSpace = false)

    private fun loadSpaces(preferredSpaceId: String?, openSelectedSpace: Boolean) {
        val current = session ?: return; val reqId = ++spacesReqId
        statusBannerText.text = getString(R.string.nav_loading_spaces)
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
                        statusBannerText.text = getString(R.string.nav_no_spaces)
                    }
                }
                .onFailure { err ->
                    if (reqId == spacesReqId && session?.token == current.token) statusBannerText.text = err.message ?: getString(R.string.nav_load_spaces_failed)
                }
        }
    }

    private fun loadVoiceChannels(spaceId: String) {
        val current = session ?: return; val reqId = ++detailReqId
        spaceManageButton.visibility = View.GONE
        if (chatPane?.spaceId != null && chatPane?.spaceId != spaceId) chatPane?.close()
        channelsLoading = true; channelsError = null; statusBannerText.text = getString(R.string.nav_loading_channels); renderChannels()
        lifecycleScope.launch {
            runCatching { BackspaceApi.getSpaceDetail(current.token, spaceId) }
                .onSuccess { detail ->
                    if (reqId != detailReqId || selectedSpaceId != spaceId || session?.token != current.token) return@onSuccess
                    spaceManageButton.visibility = if (detail.isAdministrator) View.VISIBLE else View.GONE
                    channelsLoading = false; channelsError = null; categories = detail.categories; channels = detail.channels; renderChannels()
                    if (detail.members.isNotEmpty()) {
                        spaceMemberNamesBySpace[spaceId] = detail.members.associate { it.userId to it.name }
                        renderChannels(); updateRoomSheet(); renderVoiceBar(); renderActiveVoice()
                    }
                    statusBannerText.text = if (channels.isEmpty()) getString(R.string.nav_no_accessible_channels) else getString(R.string.nav_channel_counts, channels.count { it.isText }, channels.count { !it.isText })
                    chatPane?.currentId()?.let { id -> channels.firstOrNull { it.id == id }?.let { chatPane?.sync(current.token, it) } ?: run { chatPane?.close(); statusBannerText.text = getString(R.string.nav_channel_lost_access) } }
                }
                .onFailure { err ->
                    if (reqId != detailReqId || selectedSpaceId != spaceId || session?.token != current.token) return@onFailure
                    channelsLoading = false; channelsError = err.message ?: getString(R.string.nav_load_channels_failed); statusBannerText.text = channelsError; renderChannels()
                }
        }
    }

    private fun renderSpaces() {
        val ctx = this
        spacesRow.removeAllViews()
        spaceTitle.text = spaces.firstOrNull { it.id == selectedSpaceId }?.name ?: getString(R.string.nav_space_default)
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
                contentDescription = if (selected) getString(R.string.common_selected_a11y, space.name) else space.name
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
            contentDescription = getString(R.string.nav_add_space_desc)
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
            onToggleRemoteMicsMute = {
                if (voiceState.channelId == channel.id &&
                    (voiceState.phase == VoicePhase.CONNECTED || voiceState.phase == VoicePhase.RECONNECTING)
                ) {
                    VoiceSessionService.toggleRemoteMicsMuted(this)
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
            remoteMicsMuted = sameRoom && state.remoteMicsMuted,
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
                startActivity(android.content.Intent.createChooser(share, getString(R.string.nav_invite_chooser_title)))
            }.onFailure {
                android.widget.Toast.makeText(this@MainActivity, getString(R.string.nav_invite_create_failed), android.widget.Toast.LENGTH_LONG).show()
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
            channelsList.addView(sectionLabel(getString(R.string.nav_search_empty)))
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
                    item.isText -> getString(R.string.nav_text_channel_desc, item.name)
                    active -> getString(R.string.nav_voice_channel_active_desc, item.name)
                    occupants.isNotEmpty() -> getString(R.string.nav_voice_channel_occupants_desc, item.name, occupants.size, occupants.joinToString(", "))
                    else -> getString(R.string.nav_voice_channel_desc, item.name)
                }
            }
            channelsList.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(if (occupants.isEmpty()) 6 else 2)
            })
            if (occupants.isNotEmpty()) {
                val sub = TextView(this).apply {
                    text = getString(R.string.nav_voice_channel_occupants_sub, occupants.size, occupants.joinToString(", "))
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
            VoicePhase.CONNECTING -> getString(R.string.voice_badge_connecting)
            VoicePhase.CONNECTED -> getString(if (voiceState.muted) R.string.voice_bar_connected_muted else R.string.voice_bar_connected)
            VoicePhase.RECONNECTING -> getString(R.string.voice_badge_reconnecting)
            VoicePhase.ERROR -> getString(R.string.voice_bar_error)
            VoicePhase.IDLE -> ""
        }
        voiceTitleText.text = "${voiceState.channelName ?: getString(R.string.voice_channel_default)} · $statusLabel  ↗"
        val names = resolvedActiveParticipantNames().ifEmpty { voiceState.participants }
        val detail = buildString {
            if (names.isNotEmpty()) {
                append(getString(R.string.voice_bar_participants, names.joinToString(", ")))
            }
            if (voiceState.localScreenShare.isActive) {
                if (isNotEmpty()) append(" · ")
                append(getString(R.string.voice_bar_sharing_self))
            }
            if (voiceState.screenShareTiles.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(getString(R.string.voice_bar_screen_shares, voiceState.screenShareTiles.size))
            }
            voiceState.message?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append("\n")
                append(it)
            }
        }
        voiceDetailText.text = detail
        muteButton.text = getString(if (voiceState.muted) R.string.voice_unmute else R.string.voice_mute)
        leaveButton.text = getString(if (voiceState.phase == VoicePhase.ERROR) R.string.common_close else R.string.voice_leave)
        val connected = voiceState.phase == VoicePhase.CONNECTED || voiceState.phase == VoicePhase.RECONNECTING
        muteButton.isEnabled = connected
        val remoteMicsMuted = voiceState.remoteMicsMuted
        remoteMicMuteButton.setImageResource(
            if (remoteMicsMuted) R.drawable.ic_headphones_off else R.drawable.ic_headphones,
        )
        remoteMicMuteButton.imageTintList = android.content.res.ColorStateList.valueOf(
            if (remoteMicsMuted) COLOR_LAVENDER else COLOR_TEXT,
        )
        remoteMicMuteButton.background = roundedBg(
            if (remoteMicsMuted) COLOR_ACTIVE else COLOR_SURFACE,
            10,
        ).apply {
            if (remoteMicsMuted) setStroke(dp(1).coerceAtLeast(1), COLOR_ACCENT)
        }
        remoteMicMuteButton.contentDescription = getString(
            if (remoteMicsMuted) R.string.voice_unmute_remote_mics_desc else R.string.voice_mute_remote_mics_desc,
        )
        remoteMicMuteButton.isSelected = remoteMicsMuted
        remoteMicMuteButton.isEnabled = connected
        remoteMicMuteButton.alpha = if (connected) 1f else 0.45f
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
            canEnterPip = canEnterActiveVoicePip(),
        )
    }

    private fun leaveActiveVoice() {
        pendingScreenShareSessionId = 0L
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
        resolvedActiveParticipantTiles().map { if (it.isLocal) getString(R.string.common_me_suffix, it.name) else it.name }

    private fun requestJoinVoice(channel: ChannelItem) {
        if (!channel.can(ChannelItem.CONNECT)) { statusBannerText.text = getString(R.string.nav_voice_no_connect_permission); return }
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

    private fun requestStartScreenShare(
        includeDeviceAudio: Boolean = false,
        qualityPreset: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT,
    ) {
        val currentState = VoiceStateStore.state.value
        if (currentState.phase != VoicePhase.CONNECTED || currentState.sessionId == 0L) return
        if (!currentState.localScreenShare.canShare) {
            android.widget.Toast.makeText(
                this,
                getString(R.string.voice_service_screen_share_no_permission),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        if (projectionManager == null) {
            android.widget.Toast.makeText(
                this,
                getString(R.string.screen_share_unavailable_device),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }
        AppSettingsStore(this).saveScreenShareQualityPreset(qualityPreset)
        pendingScreenShareSessionId = currentState.sessionId
        pendingScreenShareIncludeAudio = includeDeviceAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        pendingScreenSharePreset = qualityPreset
        val launched = runCatching {
            screenCaptureConsentLauncher.launch(projectionManager.createScreenCaptureIntent())
        }.isSuccess
        if (!launched) {
            pendingScreenShareSessionId = 0L
            pendingScreenShareIncludeAudio = false
            pendingScreenSharePreset = ScreenShareQualityPreset.DEFAULT
            android.widget.Toast.makeText(
                this,
                getString(R.string.screen_share_unavailable_device),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun startVoiceJoin(channel: ChannelItem) {
        val current = session ?: return
        activeVoiceChannel = channel
        activeVoiceSpaceId = selectedSpaceId
        roomSheet?.dismiss()
        VoiceSessionService.join(
            context = this,
            token = current.token,
            channelId = channel.id,
            channelName = channel.name,
            startMuted = joinMuted || !channel.can(ChannelItem.SPEAK),
            canStream = channel.can(ChannelItem.STREAM),
        )
        activeVoicePane.open()
        renderActiveVoice()
    }

    private fun applySessionUpdate(updated: AuthSession) {
        selfProfileJob?.cancel()
        selfProfileJob = null
        selfProfileReqId++
        val merged = if (updated.userId.isBlank()) updated.copy(userId = session?.userId.orEmpty()) else updated
        val tokenChanged = session?.token != merged.token
        session = merged; sessionStore.save(merged); userTitleText.text = merged.displayName
        renderOwnProfileAvatar(merged)
        if (tokenChanged) {
            chatPane?.onSessionTokenChanged(merged.token)
            if (::dmChat.isInitialized) dmChat.onSessionTokenChanged(merged.token)
            restartDmConnection()
            PushManager.syncRegistration(applicationContext, merged.token, force = true)
        }
    }
    private fun logout() {
        val previousToken = session?.token
        selfProfileJob?.cancel()
        selfProfileJob = null
        selfProfileReqId++
        profileAvatarJob?.cancel()
        profileAvatarJob = null
        profileAvatarReqId++
        pendingScreenShareSessionId = 0L
        pendingScreenShareIncludeAudio = false
        pendingScreenSharePreset = ScreenShareQualityPreset.DEFAULT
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
        VoiceStateStore.reset()
        voiceState = VoiceUiState()
        syncPipParams()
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
        val COLOR_LAVENDER = Color.parseColor("#C4B5FD")
        val COLOR_ACTIVE = Color.parseColor("#302951")
        val COLOR_DANGER = Color.parseColor("#C93B4B")
        val COLOR_TEXT = Color.parseColor("#EFEFEF")
        val COLOR_MUTED = Color.parseColor("#A0A0AA")
        val COLOR_RAIL_DIVIDER = Color.parseColor("#3E3E4B")
        val COLOR_PROFILE_AVATAR_RING = Color.parseColor("#484354")
    }
}

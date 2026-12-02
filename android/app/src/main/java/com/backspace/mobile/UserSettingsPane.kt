package com.backspace.mobile

import android.content.Intent
import android.net.Uri
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.*
import android.view.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.data.AuthSession
import com.backspace.mobile.net.BackspaceApi
import kotlinx.coroutines.launch
import org.json.JSONObject

data class UserProfile(
    val username: String, val displayName: String, val bio: String, val status: String,
    val customStatus: String, val discoverable: Boolean, val showActivity: Boolean, val managedByHome: Boolean,
    val avatar: String? = null, val isAdmin: Boolean = false,
    val banner: String? = null, val avatarColor: String? = null,
)

data class InstanceInfo(
    val name: String, val version: String, val commit: String?, val sourceCodeUrl: String?,
    val registrationOpen: Boolean, val federatedRegistrationOpen: Boolean,
    val directoryConfigured: Boolean, val directoryEnabled: Boolean,
)

data class LinkedInstanceItem(val origin: String, val label: String?, val username: String?, val status: String)

data class InstanceAdminSettings(
    val instanceName: String, val registrationOpen: Boolean, val federatedRegistrationOpen: Boolean,
    val discoveryEnabled: Boolean, val directoryEnabled: Boolean, val directoryBrowseEnabled: Boolean,
    val supportCardEnabled: Boolean, val maxUploadSizeMb: Int, val federationRelayEnabled: Boolean,
    val federationRelayTtlDays: Int, val defaultAutoRotateIntervalDays: Int, val autoAcceptPeering: Boolean,
)

data class AdminStorageStats(
    val totalFiles: Int, val totalSize: Long, val orphanedFiles: Int, val orphanedSize: Long,
    val unlinkedAttachments: Int, val danglingAttachments: Int, val staleTusSessions: Int,
)

data class AdminUpdateStatus(
    val currentVersion: String, val currentCommit: String?, val latestVersion: String?,
    val state: String, val checkEnabled: Boolean, val reason: String?,
)

data class AdminTelemetryStatus(val enabled: Boolean, val lastDay: String?)

internal class UserSettingsPane(
    private val act: AppCompatActivity, private val onSessionUpdated: (AuthSession) -> Unit,
    private val onLogout: () -> Unit, private val onNavigationChanged: () -> Unit,
    private val onDisplayScaleChanged: () -> Unit = {},
    private val onRequestMicPermission: () -> Unit = {},
) : LinearLayout(act) {
    private enum class Mode { MENU, ACCOUNT, APPEARANCE, VOICE, PRIVACY, CONNECTIONS, INSTANCE }
    private var mode = Mode.MENU; private var session: AuthSession? = null; private var profile: UserProfile? = null
    private var selectedStatus = "online"; private var statusDirty = false
    private var saving = false; private var changingPw = false; private var deletingAccount = false; private var privacyBusy = false; private var syncingPrivacy = false
    private var loadReq = 0; private var saveReq = 0; private var pwReq = 0; private var deleteReq = 0; private var privacyReq = 0; private var connReq = 0
    private var avatarJob: kotlinx.coroutines.Job? = null
    private val backCb = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = goBack() }
    private val titleView = txt("설정", 19f, C_TEXT, true); private val bannerText = txt("", 13f, C_MUTED)
    private val retryBtn = btn("다시 시도", C_SURF, C_TEXT) { loadProfile() }.apply { visibility = GONE }
    private val bannerBox = card().apply { visibility = GONE; addView(bannerText); addView(retryBtn, lpTop(8)) }
    private val avatarView = txt("?", 16f, C_SOFT, true).apply { gravity = Gravity.CENTER }
    private val avatarImage = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private val avatarBox = FrameLayout(act).apply { background = box(C_ACTIVE, 23, C_SOFT); clipToOutline = true; addView(avatarView, FrameLayout.LayoutParams(-1, -1)); addView(avatarImage, FrameLayout.LayoutParams(-1, -1)) }
    private val cardName = txt("", 16f, C_TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val cardHandle = txt("", 13f, C_MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val statusChip = txt("온라인", 11f, C_SOFT, true).apply { background = box(C_ACTIVE, 99, C_ACCENT); setPadding(dp(9), dp(4), dp(9), dp(4)) }
    private val adminBadge = txt("관리자", 11f, C_SOFT, true).apply { background = box(C_ACTIVE, 99, C_SOFT); setPadding(dp(8), dp(3), dp(8), dp(3)); visibility = GONE }
    private val homeNotice = txt("연동된 홈 서버에서 프로필이 관리됩니다. 상태와 상태 메시지만 변경할 수 있어요.", 12f, C_SOFT).apply { background = box(C_ACTIVE, 12, C_ACCENT); setPadding(dp(12), dp(10), dp(12), dp(10)); visibility = GONE }
    private val displayNameInput = field("표시 이름 (최대 32자)", 32); private val bioInput = field("자신을 소개해 보세요...", 190, multiLine = true); private val customStatusInput = field("지금 무엇을 하고 있나요?", 128)
    private val statusButtons = LinkedHashMap<String, TextView>(); private val profileMsg = txt("", 12f, C_ERR).apply { visibility = GONE }
    private var avatarChange: android.net.Uri? = null
    private var bannerChange: android.net.Uri? = null
    private var removeAvatar = false
    private var removeBanner = false
    private var colorChange: String? = null
    private val profileImages = LinearLayout(act).apply { orientation = VERTICAL; visibility = GONE }
    private val avatarPicker = act.registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && profile?.managedByHome == false && mode == Mode.ACCOUNT && !saving) {
            avatarChange = uri
            removeAvatar = false
            showProfileEditPending()
        }
    }
    private val bannerPicker = act.registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && profile?.managedByHome == false && mode == Mode.ACCOUNT && !saving) {
            bannerChange = uri
            removeBanner = false
            showProfileEditPending()
        }
    }

    private val saveProfileBtn = btn("변경 사항 저장", C_ACCENT, C_TEXT) { saveProfile() }
    private val curPwInput = field("현재 비밀번호", 128, pw = true); private val newPwInput = field("새 비밀번호 (최소 8자)", 128, pw = true); private val confirmPwInput = field("새 비밀번호 확인", 128, pw = true)
    private val pwMsg = txt("", 12f, C_ERR).apply { visibility = GONE }; private val changePwBtn = btn("비밀번호 변경", C_ACTIVE, C_TEXT, C_ACCENT) { submitPassword() }
    private val deleteAccountBtn = btn("계정 삭제", C_DANGER, C_TEXT) { promptDeleteAccount() }
    private val discoverSwitch = purpleSwitch { togglePrivacy("discoverable", it) }; private val activitySwitch = purpleSwitch { togglePrivacy("showActivity", it) }
    private lateinit var passwordCard: LinearLayout
    private lateinit var adminSection: LinearLayout
    private val footerVersion = txt("", 11f, C_MUTED).apply { gravity = Gravity.CENTER }
    private val connCurrentBox = LinearLayout(act).apply { orientation = VERTICAL }
    private val connRegistryBox = LinearLayout(act).apply { orientation = VERTICAL }
    private val appearanceView = AppearanceSettingsView(act, onDisplayScaleChanged)
    private val voiceView = VoiceSettingsView(act, onRequestMicPermission)
    private val instanceView = AdminInstanceSettingsView(act)
    private val menuView: LinearLayout; private val accountView: LinearLayout; private val privacyView: LinearLayout; private val connectionsView: LinearLayout; private val scroll: ScrollView

    init {
        orientation = VERTICAL; background = box(C_CARD, 22); setPadding(dp(14), dp(14), dp(14), dp(10)); visibility = GONE
        act.onBackPressedDispatcher.addCallback(act, backCb)
        menuView = buildMenuView(); accountView = buildAccountView(); privacyView = buildPrivacyView(); connectionsView = buildConnectionsView()
        val top = LinearLayout(act).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(btn("←", C_SURF, C_TEXT) { goBack() }.apply { contentDescription = "뒤로"; minWidth = dp(48) }, LayoutParams(-2, -2))
            addView(titleView, LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        }
        val body = LinearLayout(act).apply {
            orientation = VERTICAL; addView(bannerBox, lpTop(0, 10))
            addView(menuView, LayoutParams(-1, -2)); addView(accountView, LayoutParams(-1, -2))
            addView(appearanceView, LayoutParams(-1, -2)); addView(voiceView, LayoutParams(-1, -2))
            addView(privacyView, LayoutParams(-1, -2))
            addView(connectionsView, LayoutParams(-1, -2)); addView(instanceView, LayoutParams(-1, -2))
        }
        scroll = ScrollView(act).apply { addView(body, ViewGroup.LayoutParams(-1, -2)) }
        addView(top, LayoutParams(-1, -2).apply { bottomMargin = dp(10) }); addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun open(current: AuthSession, initialModeName: String? = null) {
        val restored = initialModeName?.let { runCatching { Mode.valueOf(it) }.getOrNull() }
            ?.takeIf { it != Mode.INSTANCE } ?: Mode.MENU
        resetProfileImages()
        session = current; profile = null; mode = restored; statusDirty = false; saving = false; changingPw = false; deletingAccount = false; privacyBusy = false
        adminSection.visibility = GONE; adminBadge.visibility = GONE; instanceView.reset()
        curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear(); profileMsg.visibility = GONE; pwMsg.visibility = GONE
        renderHeader(current.displayName, current.username, "online", null)
        updateFooter(null)
        visibility = VISIBLE; backCb.isEnabled = true; onNavigationChanged(); renderMode(); syncEnabled(); loadProfile(); loadFooterInfo()
    }
    fun currentModeName(): String = mode.name
    fun refreshVoiceState() = voiceView.refresh()
    fun close() {
        avatarJob?.cancel(); loadReq++; saveReq++; pwReq++; deleteReq++; privacyReq++; connReq++; voiceView.stopObserving(); instanceView.reset()
        curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear()
        session = null; profile = null; visibility = GONE; backCb.isEnabled = false; onNavigationChanged()
    }
    private fun goBack() = if (mode != Mode.MENU) { mode = Mode.MENU; renderMode() } else close()
    private fun renderMode() {
        if (mode == Mode.INSTANCE && profile?.isAdmin != true) mode = Mode.MENU
        titleView.text = when (mode) { Mode.MENU -> "설정"; Mode.ACCOUNT -> "계정"; Mode.APPEARANCE -> "화면 표시"; Mode.VOICE -> "음성 및 영상"; Mode.PRIVACY -> "개인정보 보호"; Mode.CONNECTIONS -> "연결"; Mode.INSTANCE -> "서버" }
        menuView.visibility = if (mode == Mode.MENU) VISIBLE else GONE; accountView.visibility = if (mode == Mode.ACCOUNT) VISIBLE else GONE
        appearanceView.visibility = if (mode == Mode.APPEARANCE) VISIBLE else GONE
        voiceView.visibility = if (mode == Mode.VOICE) VISIBLE else GONE
        privacyView.visibility = if (mode == Mode.PRIVACY) VISIBLE else GONE
        connectionsView.visibility = if (mode == Mode.CONNECTIONS) VISIBLE else GONE
        instanceView.visibility = if (mode == Mode.INSTANCE) VISIBLE else GONE
        if (mode == Mode.APPEARANCE) appearanceView.refresh()
        if (mode == Mode.VOICE) { voiceView.refresh(); voiceView.startObserving() } else voiceView.stopObserving()
        scroll.scrollTo(0, 0)
    }
    private fun loadProfile() {
        val current = session ?: return; val req = ++loadReq
        bannerText.text = "프로필 정보를 불러오는 중..."; retryBtn.visibility = GONE; bannerBox.visibility = VISIBLE
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.getMe(current.token) }
            if (req != loadReq || session?.token != current.token) return@launch
            res.onSuccess { bannerBox.visibility = GONE; bindProfile(it) }.onFailure { err ->
                bannerText.text = err.message ?: "프로필 정보를 불러오지 못했습니다"; retryBtn.visibility = VISIBLE; bannerBox.visibility = VISIBLE
            }
            syncEnabled()
        }
    }
    private fun bindProfile(p: UserProfile) {
        profile = p; statusDirty = false; renderHeader(p.displayName.ifBlank { p.username }, p.username, p.status, p.avatar)
        adminSection.visibility = if (p.isAdmin) VISIBLE else GONE
        adminBadge.visibility = if (p.isAdmin) VISIBLE else GONE
        if (!p.isAdmin && mode == Mode.INSTANCE) { mode = Mode.MENU; renderMode() }
        displayNameInput.setText(p.displayName); bioInput.setText(p.bio); customStatusInput.setText(p.customStatus)
        selectedStatus = p.status.takeIf { it in STATUS_LABELS } ?: "online"; renderStatusPills()
        homeNotice.visibility = if (p.managedByHome) VISIBLE else GONE; passwordCard.visibility = if (p.managedByHome) GONE else VISIBLE
        syncingPrivacy = true; discoverSwitch.isChecked = p.discoverable; activitySwitch.isChecked = p.showActivity; syncingPrivacy = false; syncEnabled()
    }
    private fun renderHeader(displayName: String, username: String, status: String, avatar: String?) {
        avatarJob?.cancel(); avatarImage.setImageDrawable(null); avatarImage.visibility = GONE
        avatarView.text = displayName.trim().ifEmpty { username }.take(2).uppercase().ifEmpty { "?" }
        cardName.text = displayName.ifBlank { username }; cardHandle.text = "@$username"; statusChip.text = STATUS_LABELS[status] ?: "오프라인"
        val path = avatar?.trim()?.takeIf { it.isNotEmpty() } ?: return
        BackspaceApi.getCachedAvatar(path)?.let { avatarImage.setImageBitmap(it); avatarImage.visibility = VISIBLE; return }
        avatarJob = act.lifecycleScope.launch {
            val bmp = runCatching { BackspaceApi.loadChatAvatar(path) }.getOrNull() ?: return@launch
            if (profile?.avatar?.trim() == path) { avatarImage.setImageBitmap(bmp); avatarImage.visibility = VISIBLE }
        }
    }
    private fun loadFooterInfo() {
        val req = loadReq
        act.lifecycleScope.launch {
            val info = runCatching { BackspaceApi.getInstanceInfo() }.getOrNull() ?: return@launch
            if (req == loadReq && session != null) updateFooter(info)
        }
    }
    private fun updateFooter(info: InstanceInfo?) {
        val host = BuildConfig.BASE_URL.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val serverPart = info?.version?.takeIf { it.isNotBlank() }?.let { " · 서버 v$it" }.orEmpty()
        footerVersion.text = "Backspace Android v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · $host$serverPart"
    }
    private fun showProfileEditPending() {
        profileMsg.text = "변경 사항 저장을 누르면 프로필에 반영돼요."
        profileMsg.visibility = VISIBLE
    }

    private fun resetProfileImages() {
        avatarChange = null
        bannerChange = null
        removeAvatar = false
        removeBanner = false
        colorChange = null
    }

    private fun chooseAvatarColor() {
        val colors = listOf("", "mint", "sky", "lavender", "coral", "rose", "teal", "amber")
        val labels = arrayOf("기본", "민트", "하늘색", "라벤더", "코랄", "장미색", "청록", "호박색")
        val selected = colorChange ?: profile?.avatarColor.orEmpty()
        AlertDialog.Builder(act)
            .setTitle("아바타 색상")
            .setSingleChoiceItems(labels, colors.indexOf(selected)) { dialog, index ->
                colorChange = colors[index]
                showProfileEditPending()
                dialog.dismiss()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun saveProfile() {
        val current = session ?: return; val base = profile ?: return; val payload = JSONObject()
        val nextName = displayNameInput.text.toString().trim(); val nextBio = bioInput.text.toString().trim(); val nextCustom = customStatusInput.text.toString().trim()
        if (!base.managedByHome) { if (nextName != base.displayName) payload.put("displayName", nextName); if (nextBio != base.bio) payload.put("bio", nextBio) }
        if (nextCustom != base.customStatus) payload.put("customStatus", nextCustom)
        val baseStatus = base.status.takeIf { it in STATUS_LABELS } ?: "online"
        if (statusDirty && (selectedStatus != baseStatus || base.status !in STATUS_LABELS)) payload.put("status", selectedStatus)
        val avatar = avatarChange.takeUnless { base.managedByHome }
        val banner = bannerChange.takeUnless { base.managedByHome }
        if (!base.managedByHome) {
            if (removeAvatar) payload.put("avatar", "")
            if (removeBanner) payload.put("banner", "")
            colorChange?.takeIf { it != base.avatarColor.orEmpty() }?.let { payload.put("avatarColor", it) }
        }
        if (payload.length() == 0 && avatar == null && banner == null) { profileMsg.text = "변경된 내용이 없습니다"; profileMsg.visibility = VISIBLE; return }
        profileMsg.visibility = GONE; saving = true; syncEnabled(); val req = ++saveReq
        act.lifecycleScope.launch {
            val res = runCatching {
                if (avatar != null) payload.put("avatar", BackspaceApi.uploadProfileImage(current.token, act.contentResolver, avatar))
                if (banner != null) payload.put("banner", BackspaceApi.uploadProfileImage(current.token, act.contentResolver, banner))
                BackspaceApi.updateMe(current.token, payload)
            }
            if (req != saveReq || session?.token != current.token) return@launch
            saving = false
            res.onSuccess { updated ->
                resetProfileImages()
                bindProfile(updated); val next = current.copy(displayName = updated.displayName.ifBlank { updated.username })
                session = next; onSessionUpdated(next); Toast.makeText(act, "프로필을 업데이트했어요.", Toast.LENGTH_SHORT).show()
            }.onFailure { err -> profileMsg.text = err.message ?: "프로필을 업데이트하지 못했습니다"; profileMsg.visibility = VISIBLE }
            syncEnabled()
        }
    }
    private fun submitPassword() {
        val current = session ?: return
        val cur = curPwInput.text.toString(); val next = newPwInput.text.toString(); val confirm = confirmPwInput.text.toString()
        val err = when { cur.isEmpty() -> "현재 비밀번호를 입력하세요."; next.length < 8 -> "새 비밀번호는 8자 이상이어야 해요."; next != confirm -> "비밀번호가 일치하지 않아요."; else -> null }
        if (err != null) { pwMsg.text = err; pwMsg.visibility = VISIBLE; return }
        pwMsg.visibility = GONE; changingPw = true; syncEnabled(); val req = ++pwReq
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.changePassword(current.token, cur, next) }
            if (req != pwReq || session?.token != current.token) return@launch
            changingPw = false
            res.onSuccess { newToken ->
                curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear()
                val updated = current.copy(token = newToken); session = updated; onSessionUpdated(updated)
                Toast.makeText(act, "비밀번호를 변경했어요.", Toast.LENGTH_SHORT).show()
            }.onFailure { e -> pwMsg.text = e.message ?: "비밀번호를 변경하지 못했어요."; pwMsg.visibility = VISIBLE }
            syncEnabled()
        }
    }
    private fun togglePrivacy(key: String, enabled: Boolean) {
        val current = session ?: return; val base = profile ?: return; privacyBusy = true; syncEnabled(); val req = ++privacyReq
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.updateMe(current.token, JSONObject().put(key, enabled)) }
            if (req != privacyReq || session?.token != current.token) return@launch
            privacyBusy = false
            res.onSuccess { bindProfile(it) }.onFailure { err ->
                syncingPrivacy = true; discoverSwitch.isChecked = base.discoverable; activitySwitch.isChecked = base.showActivity; syncingPrivacy = false
                Toast.makeText(act, err.message ?: "설정을 저장하지 못했습니다", Toast.LENGTH_SHORT).show()
            }
            syncEnabled()
        }
    }
    private fun promptDeleteAccount() {
        val current = session ?: return; val p = profile ?: return
        if (deletingAccount) return
        val wrap = LinearLayout(act).apply { orientation = VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)) }
        val confirmUser = field("확인용 아이디 입력 (@ 없이 ${p.username})", 64)
        val confirmPw = field("비밀번호 입력", 128, pw = true)
        wrap.addView(txt("계정을 삭제하면 되돌릴 수 없습니다. 계속하려면 아이디(${p.username})를 입력하세요.", 13f, C_MUTED))
        wrap.addView(confirmUser, lpTop(10))
        if (!p.managedByHome) wrap.addView(confirmPw, lpTop(8))
        val errView = txt("", 12f, C_ERR).apply { visibility = GONE }
        wrap.addView(errView, lpTop(8))
        val dlg = AlertDialog.Builder(act)
            .setTitle("계정 삭제")
            .setView(wrap)
            .setNegativeButton("취소", null)
            .setPositiveButton("삭제", null)
            .show()
        val pos = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        pos.setOnClickListener {
            val typedUser = confirmUser.text.toString().trim()
            val typedPw = confirmPw.text.toString()
            if (typedUser != p.username) { errView.text = "아이디가 일치하지 않습니다."; errView.visibility = VISIBLE; return@setOnClickListener }
            if (!p.managedByHome && typedPw.isEmpty()) { errView.text = "비밀번호를 입력해 주세요."; errView.visibility = VISIBLE; return@setOnClickListener }
            errView.visibility = GONE; pos.isEnabled = false; deletingAccount = true; syncEnabled(); val req = ++deleteReq
            act.lifecycleScope.launch {
                val res = runCatching { BackspaceApi.deleteAccount(current.token, typedUser, if (p.managedByHome) null else typedPw) }
                if (req != deleteReq || session?.token != current.token) return@launch
                deletingAccount = false; syncEnabled()
                res.onSuccess {
                    dlg.dismiss()
                    Toast.makeText(act, "계정이 삭제되었습니다.", Toast.LENGTH_SHORT).show()
                    onLogout()
                }.onFailure { err ->
                    pos.isEnabled = true; errView.text = err.message ?: "계정을 삭제하지 못했습니다."; errView.visibility = VISIBLE
                }
            }
        }
    }
    private fun openConnections() {
        mode = Mode.CONNECTIONS; renderMode(); loadConnections()
    }
    private fun loadConnections() {
        val current = session ?: return; val req = ++connReq
        connCurrentBox.removeAllViews(); connCurrentBox.addView(txt("서버 정보를 불러오는 중...", 13f, C_MUTED))
        connRegistryBox.removeAllViews(); connRegistryBox.addView(txt("연동 서버 목록을 불러오는 중...", 13f, C_MUTED))
        act.lifecycleScope.launch {
            val infoRes = runCatching { BackspaceApi.getInstanceInfo() }
            val regRes = runCatching { BackspaceApi.getFederationRegistry(current.token) }
            if (req != connReq || session?.token != current.token) return@launch
            connCurrentBox.removeAllViews()
            infoRes.onSuccess { info ->
                val host = BuildConfig.BASE_URL.removePrefix("https://").removePrefix("http://").trimEnd('/')
                connCurrentBox.addView(txt(info.name, 15f, C_TEXT, true))
                connCurrentBox.addView(txt("$host · v${info.version.ifBlank { "?" }}${info.commit?.take(7)?.let { " ($it)" }.orEmpty()}", 12f, C_MUTED), lpTop(3))
                val flags = listOf(
                    "신규 가입: ${if (info.registrationOpen) "열림" else "닫힘"}",
                    "연합 가입: ${if (info.federatedRegistrationOpen) "열림" else "닫힘"}",
                    "디렉터리: ${if (info.directoryEnabled) "활성" else "비활성"}",
                ).joinToString(" · ")
                connCurrentBox.addView(txt(flags, 12f, C_SOFT), lpTop(6))
                info.sourceCodeUrl?.takeIf { it.startsWith("https://") }?.let { url ->
                    connCurrentBox.addView(btn("소스 코드 보기", C_ACTIVE, C_TEXT, C_ACCENT) {
                        runCatching { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }, lpTop(10))
                }
            }.onFailure { connCurrentBox.addView(txt(it.message ?: "서버 정보를 불러오지 못했습니다.", 13f, C_ERR)) }
            connRegistryBox.removeAllViews()
            regRes.onSuccess { items ->
                if (items.isEmpty()) {
                    connRegistryBox.addView(txt("연동된 원격 서버가 없습니다.", 13f, C_MUTED))
                } else {
                    items.forEachIndexed { idx, item ->
                        if (idx > 0) connRegistryBox.addView(View(act).apply { setBackgroundColor(C_BORDER) }, LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(10); bottomMargin = dp(10) })
                        connRegistryBox.addView(txt(item.label?.ifBlank { null } ?: item.origin, 14f, C_TEXT, true))
                        val detail = listOfNotNull(item.origin, item.username?.let { "@$it" }, item.status).joinToString(" · ")
                        connRegistryBox.addView(txt(detail, 12f, C_MUTED), lpTop(2))
                    }
                }
            }.onFailure { connRegistryBox.addView(txt(it.message ?: "연동 서버 목록을 불러오지 못했습니다.", 13f, C_ERR)) }
        }
    }
    private fun syncEnabled() {
        val loaded = profile != null; val editable = loaded && profile?.managedByHome != true
        profileImages.visibility = if (editable) VISIBLE else GONE
        for (index in 0 until profileImages.childCount) {
            profileImages.getChildAt(index).isEnabled = editable && !saving
        }
        displayNameInput.isEnabled = editable && !saving; bioInput.isEnabled = editable && !saving; customStatusInput.isEnabled = loaded && !saving
        saveProfileBtn.isEnabled = loaded && !saving; saveProfileBtn.alpha = if (saveProfileBtn.isEnabled) 1f else 0.5f
        statusButtons.values.forEach { it.isEnabled = loaded && !saving }
        changePwBtn.isEnabled = editable && !changingPw; changePwBtn.alpha = if (changePwBtn.isEnabled) 1f else 0.5f
        deleteAccountBtn.isEnabled = loaded && !deletingAccount; deleteAccountBtn.alpha = if (deleteAccountBtn.isEnabled) 1f else 0.5f
        discoverSwitch.isEnabled = loaded && !privacyBusy; activitySwitch.isEnabled = loaded && !privacyBusy
    }
    private fun buildMenuView() = LinearLayout(act).apply {
        orientation = VERTICAL
        addView(LinearLayout(act).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = box(C_SURF, 16, C_BORDER); setPadding(dp(14), dp(14), dp(14), dp(14))
            addView(avatarBox, LayoutParams(dp(46), dp(46)))
            addView(LinearLayout(act).apply { orientation = VERTICAL; addView(cardName); addView(cardHandle, lpTop(2)) }, LayoutParams(0, -2, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
            addView(adminBadge, LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            addView(statusChip, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2))
        addView(txt("사용자 설정", 12f, C_MUTED, true), lpTop(16, 6))
        addView(navRow("계정", "프로필, 상태, 비밀번호, 계정 삭제") { mode = Mode.ACCOUNT; renderMode() }, lpTop(0, 8))
        addView(navRow("화면 표시", "화면 배율") { mode = Mode.APPEARANCE; renderMode() }, lpTop(0, 8))
        addView(navRow("음성 및 영상", "마이크 · 출력 음량, 출력 경로, 음성 처리") { mode = Mode.VOICE; renderMode() }, lpTop(0, 8))
        addView(navRow("개인정보 보호", "프로필 검색, 활동 상태 공유") { mode = Mode.PRIVACY; renderMode() }, lpTop(0, 8))
        addView(txt("앱 설정", 12f, C_MUTED, true), lpTop(10, 6))
        addView(navRow("연결", "현재 서버 정보 및 연동된 서버 목록") { openConnections() }, lpTop(0, 8))
        adminSection = LinearLayout(act).apply {
            orientation = VERTICAL; visibility = GONE
            addView(txt("관리", 12f, C_MUTED, true), lpTop(10, 6))
            addView(navRow("서버", "일반, 가입, 연합, 저장 공간, 업데이트, 사용 통계") {
                val current = session ?: return@navRow
                if (profile?.isAdmin != true) return@navRow
                mode = Mode.INSTANCE; renderMode(); instanceView.load(current.token)
            }, lpTop(0, 8))
        }
        addView(adminSection, LayoutParams(-1, -2))
        addView(btn("로그아웃", C_DANGER, C_TEXT) { onLogout() }, lpTop(4, 14))
        addView(footerVersion, lpTop(2, 8))
    }
    private fun buildAccountView() = LinearLayout(act).apply {
        orientation = VERTICAL; addView(homeNotice, lpTop(0, 10)); addView(txt("프로필 및 상태", 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
            addView(profileImages.apply {
                addView(btn("프로필 사진 선택", C_ACTIVE, C_TEXT) { avatarPicker.launch("image/*") })
                addView(btn("프로필 사진 삭제", C_ACTIVE, C_TEXT) {
                    avatarChange = null; removeAvatar = true; showProfileEditPending()
                }, lpTop(6))
                addView(btn("프로필 배너 선택", C_ACTIVE, C_TEXT) { bannerPicker.launch("image/*") }, lpTop(6))
                addView(btn("프로필 배너 삭제", C_ACTIVE, C_TEXT) {
                    bannerChange = null; removeBanner = true; showProfileEditPending()
                }, lpTop(6))
                addView(btn("아바타 색상", C_ACTIVE, C_TEXT) { chooseAvatarColor() }, lpTop(6))
            }, lpTop(0, 12))
            addView(txt("표시 이름", 12f, C_MUTED, true)); addView(displayNameInput, lpTop(6, 10))
            addView(txt("자기소개", 12f, C_MUTED, true)); addView(bioInput, lpTop(6, 10)); addView(txt("상태", 12f, C_MUTED, true))
            val pillRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            STATUS_LABELS.forEach { (key, label) ->
                val pill = txt(label, 13f, C_TEXT, true).apply { gravity = Gravity.CENTER; minHeight = dp(42); isClickable = true; isFocusable = true; setOnClickListener { selectedStatus = key; statusDirty = true; renderStatusPills() } }
                statusButtons[key] = pill; pillRow.addView(pill, LayoutParams(0, -2, 1f).apply { if (pillRow.childCount > 0) marginStart = dp(6) })
            }
            addView(pillRow, lpTop(6, 10)); addView(txt("상태 메시지", 12f, C_MUTED, true)); addView(customStatusInput, lpTop(6, 10))
            addView(profileMsg, lpTop(0, 8)); addView(saveProfileBtn, lpTop(2))
        }, lpTop(0, 16))
        passwordCard = card().apply {
            addView(txt("비밀번호 변경", 14f, C_TEXT, true), lpTop(0, 10)); addView(curPwInput, lpTop(0, 8))
            addView(newPwInput, lpTop(0, 8)); addView(confirmPwInput, lpTop(0, 8)); addView(pwMsg, lpTop(0, 8)); addView(changePwBtn, lpTop(2))
        }
        addView(passwordCard, lpTop(0, 12))
        addView(card().apply {
            addView(txt("계정 삭제", 14f, C_ERR, true))
            addView(txt("계정을 영구적으로 삭제합니다. 소유 중인 스페이스가 있으면 먼저 이전하거나 삭제해야 해요.", 12f, C_MUTED), lpTop(4, 10))
            addView(deleteAccountBtn, lpTop(2))
        }, lpTop(0, 12))
    }
    private fun buildPrivacyView() = card().apply {
        addView(toggleRow("다른 사람이 내 프로필을 찾을 수 있도록 허용", "켜면 '사용자 찾기'에 내 프로필이 표시돼요.", discoverSwitch))
        addView(View(act).apply { setBackgroundColor(C_BORDER) }, LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(12); bottomMargin = dp(12) })
        addView(toggleRow("활동 상태 공유", "현재 활동 상태를 다른 사람에게 표시해요.", activitySwitch))
    }
    private fun buildConnectionsView() = LinearLayout(act).apply {
        orientation = VERTICAL
        addView(txt("현재 서버", 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply { addView(connCurrentBox, LayoutParams(-1, -2)) }, lpTop(0, 12))
        addView(txt("연동된 서버", 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply { addView(connRegistryBox, LayoutParams(-1, -2)) }, lpTop(0, 12))
    }
    private fun renderStatusPills() = statusButtons.forEach { (key, v) ->
        val on = key == selectedStatus; v.isSelected = on; v.contentDescription = if (on) "${STATUS_LABELS[key]}, 선택됨" else STATUS_LABELS[key]
        v.background = box(if (on) C_ACTIVE else C_CARD, 12, if (on) C_SOFT else C_BORDER); v.setTextColor(if (on) C_TEXT else C_MUTED)
    }
    private fun navRow(title: String, sub: String, onClick: () -> Unit) = LinearLayout(act).apply {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(58); background = box(C_SURF, 14, C_BORDER); setPadding(dp(14), dp(12), dp(14), dp(12)); isClickable = true; isFocusable = true; setOnClickListener { onClick() }
        addView(LinearLayout(act).apply { orientation = VERTICAL; addView(txt(title, 15f, C_TEXT, true)); addView(txt(sub, 12f, C_MUTED), lpTop(2)) }, LayoutParams(0, -2, 1f)); addView(txt("›", 20f, C_MUTED, true))
    }
    private fun toggleRow(title: String, desc: String, sw: SwitchCompat) = LinearLayout(act).apply {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(LinearLayout(act).apply { orientation = VERTICAL; addView(txt(title, 14f, C_TEXT, true)); addView(txt(desc, 12f, C_MUTED), lpTop(3)) }, LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) }); addView(sw, LayoutParams(-2, -2))
    }
    private fun purpleSwitch(onToggle: (Boolean) -> Unit) = SwitchCompat(act).apply {
        val s = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()); thumbTintList = ColorStateList(s, intArrayOf(C_SOFT, C_MUTED)); trackTintList = ColorStateList(s, intArrayOf(C_ACCENT, C_BORDER))
        setOnCheckedChangeListener { _, checked -> if (!syncingPrivacy) onToggle(checked) }
    }
    private fun card() = LinearLayout(act).apply { orientation = VERTICAL; background = box(C_SURF, 16, C_BORDER); setPadding(dp(14), dp(14), dp(14), dp(14)) }
    private fun field(hintText: String, maxLen: Int, multiLine: Boolean = false, pw: Boolean = false) = EditText(act).apply {
        hint = hintText; setTextColor(C_TEXT); setHintTextColor(C_MUTED); textSize = 14f; background = box(C_CARD, 10, C_BORDER); setPadding(dp(12), dp(10), dp(12), dp(10)); filters = arrayOf(InputFilter.LengthFilter(maxLen))
        if (multiLine) { minLines = 2; maxLines = 4; gravity = Gravity.TOP } else isSingleLine = true; if (pw) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private fun txt(s: String, sp: Float, c: Int, bold: Boolean = false) = TextView(act).apply { text = s; textSize = sp; setTextColor(c); if (bold) setTypeface(null, Typeface.BOLD) }
    private fun btn(label: String, fill: Int, fg: Int, stroke: Int = 0, onClick: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; minHeight = dp(48); setTextColor(fg); background = box(fill, 12, stroke); setPadding(dp(14), dp(10), dp(14), dp(10)); setOnClickListener { onClick() }
    }
    private fun box(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke) }
    private fun lpTop(top: Int, bottom: Int = 0) = LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()
    private companion object {
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_DANGER = 0xFFC93B4B.toInt(); val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt(); val C_ERR = 0xFFFDA4AF.toInt()
        val STATUS_LABELS = linkedMapOf("online" to "온라인", "idle" to "자리 비움", "dnd" to "방해 금지")
    }
}

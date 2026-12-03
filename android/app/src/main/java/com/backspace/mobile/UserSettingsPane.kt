package com.backspace.mobile

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.*
import android.view.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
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
    val id: String = "", val banner: String? = null, val avatarColor: String? = null,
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

data class InstanceStreamingLimits(
    val maxBitrateKbps: Int,
    val minBitrateKbps: Int,
    val bitrateStepKbps: Int,
    val allowedResolutions: List<String>,
    val allowedFramerates: List<Int>,
    val maxResolution: Int,
    val maxFramerate: Int,
    val allowCustomBitrate: Boolean,
    val bitrateMatrixOverrides: Map<String, Int>?,
)

data class AdminUser(
    val id: String,
    val username: String,
    val displayName: String,
    val avatar: String?,
    val avatarColor: String?,
    val status: String,
    val isAdmin: Boolean,
    val isDeleted: Boolean,
    val homeInstance: String?,
    val createdAt: Long,
)

data class AdminUserListResponse(
    val users: List<AdminUser>,
    val total: Int,
    val page: Int,
    val pageSize: Int,
)

internal object StreamingConstants {
    val STANDARD_RESOLUTIONS = listOf(540, 720, 1080, 1440, 2160)
    val ALL_RESOLUTIONS = listOf("540", "720", "1080", "1440", "2160", "native")
    val STANDARD_FRAMERATES = listOf(30, 45, 60, 75, 90, 120)
    val STEP_PRESETS = listOf(100, 250, 500, 1000, 2500, 5000)

    const val HIGH_END_RESOLUTION_THRESHOLD = 1440
    const val HIGH_END_FRAMERATE_THRESHOLD = 75
    const val MIN_BITRATE_FLOOR = 100
    const val MAX_BITRATE_FLOOR = 500
    const val BITRATE_CEILING = 1_000_000
    const val MIN_STEP_KBPS = 50
    const val MAX_STEP_KBPS = 5000

    val BITRATE_MATRIX_KBPS: Map<Int, Map<Int, Int>> = mapOf(
        540 to mapOf(30 to 1500, 45 to 2000, 60 to 2500, 75 to 2800, 90 to 3200, 120 to 4000),
        720 to mapOf(30 to 3000, 45 to 3500, 60 to 4000, 75 to 4500, 90 to 5000, 120 to 6000),
        1080 to mapOf(30 to 6000, 45 to 7000, 60 to 8000, 75 to 9000, 90 to 10000, 120 to 12000),
        1440 to mapOf(30 to 10000, 45 to 12000, 60 to 14000, 75 to 16000, 90 to 18000, 120 to 22000),
        2160 to mapOf(30 to 20000, 45 to 24000, 60 to 28000, 75 to 32000, 90 to 38000, 120 to 45000),
    )

    fun defaultMatrixKbps(res: Int, fps: Int): Int =
        BITRATE_MATRIX_KBPS[res]?.get(fps) ?: 6000
}

internal class UserSettingsPane(
    private val act: AppCompatActivity, private val onSessionUpdated: (AuthSession) -> Unit,
    private val onLogout: () -> Unit, private val onNavigationChanged: () -> Unit,
    private val onDisplayScaleChanged: () -> Unit = {},
    private val onRequestMicPermission: () -> Unit = {},
    private val onRequestCameraPermission: () -> Unit = {},
    private val onPipSettingChanged: () -> Unit = {},
) : LinearLayout(act) {
    private enum class Mode { MENU, ACCOUNT, APPEARANCE, VOICE, PRIVACY, CONNECTIONS, INSTANCE }
    private var mode = Mode.MENU; private var session: AuthSession? = null; private var profile: UserProfile? = null
    private var selectedStatus = "online"; private var statusDirty = false
    private var saving = false; private var changingPw = false; private var deletingAccount = false; private var privacyBusy = false; private var syncingPrivacy = false
    private var loadReq = 0; private var saveReq = 0; private var pwReq = 0; private var deleteReq = 0; private var privacyReq = 0; private var connReq = 0
    private var avatarJob: kotlinx.coroutines.Job? = null
    private var bannerJob: kotlinx.coroutines.Job? = null
    private var avatarPreviewJob: kotlinx.coroutines.Job? = null
    private var bannerPreviewJob: kotlinx.coroutines.Job? = null
    private var stagedAvatarUri: Uri? = null
    private var stagedBannerUri: Uri? = null
    private var stagedAvatarBitmap: Bitmap? = null
    private var stagedBannerBitmap: Bitmap? = null
    private var removeAvatar = false
    private var removeBanner = false
    private var stagedAvatarColor: String? = null
    private var avatarColorDirty = false
    private var loadedServerAvatarBitmap: Bitmap? = null
    private var loadedServerBannerBitmap: Bitmap? = null
    private val avatarPicker = act.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && profile?.managedByHome == false && mode == Mode.ACCOUNT && !saving) {
            stageAvatarUri(uri)
        }
    }
    private val bannerPicker = act.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && profile?.managedByHome == false && mode == Mode.ACCOUNT && !saving) {
            stageBannerUri(uri)
        }
    }
    private val backCb = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = goBack() }
    private val titleView = txt(act.getString(R.string.settings_title), 19f, C_TEXT, true); private val bannerText = txt("", 13f, C_MUTED)
    private val retryBtn = btn(act.getString(R.string.common_retry), C_SURF, C_TEXT) { loadProfile() }.apply { visibility = GONE }
    private val bannerBox = card().apply { visibility = GONE; addView(bannerText); addView(retryBtn, lpTop(8)) }
    private val avatarView = txt("?", 16f, C_TEXT, true).apply { gravity = Gravity.CENTER }
    private val avatarImage = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private val avatarBox = FrameLayout(act).apply { background = box(C_ACTIVE, 23, C_SOFT); clipToOutline = true; addView(avatarView, FrameLayout.LayoutParams(-1, -1)); addView(avatarImage, FrameLayout.LayoutParams(-1, -1)) }
    private val cardName = txt("", 16f, C_TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val cardHandle = txt("", 13f, C_MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val statusChip = txt(act.getString(R.string.status_online), 11f, C_SOFT, true).apply { background = box(C_ACTIVE, 99, C_ACCENT); setPadding(dp(9), dp(4), dp(9), dp(4)) }
    private val adminBadge = txt(act.getString(R.string.settings_admin_badge), 11f, C_SOFT, true).apply { background = box(C_ACTIVE, 99, C_SOFT); setPadding(dp(8), dp(3), dp(8), dp(3)); visibility = GONE }
    private val homeNotice = txt(act.getString(R.string.account_home_managed_notice), 12f, C_SOFT).apply { background = box(C_ACTIVE, 12, C_ACCENT); setPadding(dp(12), dp(10), dp(12), dp(10)); visibility = GONE }
    private val previewBannerImage = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private val previewBannerBox = FrameLayout(act).apply {
        clipToOutline = true
        addView(previewBannerImage, FrameLayout.LayoutParams(-1, -1))
    }
    private val previewAvatarInitial = txt("?", 19f, C_TEXT, true).apply { gravity = Gravity.CENTER }
    private val previewAvatarImage = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private val previewAvatarCircle = FrameLayout(act).apply {
        clipToOutline = true
        addView(previewAvatarInitial, FrameLayout.LayoutParams(-1, -1))
        addView(previewAvatarImage, FrameLayout.LayoutParams(-1, -1))
    }
    private val previewName = txt("", 16f, C_TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val previewHandle = txt("", 12f, C_MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val previewBio = txt("", 12f, C_MUTED).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END; visibility = GONE }
    private val profileMediaBox = LinearLayout(act).apply { orientation = VERTICAL; visibility = GONE }
    private val changeAvatarBtn = btn(act.getString(R.string.account_avatar_change), C_ACTIVE, C_TEXT, C_ACCENT) { avatarPicker.launch("image/*") }
    private val removeAvatarBtn = btn(act.getString(R.string.common_remove), C_CARD, C_ERR, C_BORDER) { stageRemoveAvatar() }
    private val changeBannerBtn = btn(act.getString(R.string.account_banner_change), C_ACTIVE, C_TEXT, C_ACCENT) { bannerPicker.launch("image/*") }
    private val removeBannerBtn = btn(act.getString(R.string.common_remove), C_CARD, C_ERR, C_BORDER) { stageRemoveBanner() }
    private val colorSwatches = LinkedHashMap<String, View>()
    private val defaultColorChip = txt(act.getString(R.string.common_default), 12f, C_TEXT, true).apply {
        gravity = Gravity.CENTER; minHeight = dp(34); setPadding(dp(12), dp(6), dp(12), dp(6))
        isClickable = true; isFocusable = true; setOnClickListener { stageAvatarColor(null) }
    }
    private val displayNameInput = field(act.getString(R.string.account_display_name_hint), 32); private val bioInput = field(act.getString(R.string.account_bio_hint), 190, multiLine = true); private val customStatusInput = field(act.getString(R.string.account_custom_status_hint), 128)
    private val statusButtons = LinkedHashMap<String, TextView>()
    private val profileInfo = txt("", 12f, C_SOFT).apply { visibility = GONE }
    private val profileMsg = txt("", 12f, C_ERR).apply { visibility = GONE }
    private val resetProfileBtn = btn(act.getString(R.string.common_reset), C_CARD, C_MUTED, C_BORDER) { resetProfileDraft() }
    private val saveProfileBtn = btn(act.getString(R.string.account_save_changes), C_ACCENT, C_TEXT) { saveProfile() }
    private val curPwInput = field(act.getString(R.string.account_password_current_hint), 128, pw = true); private val newPwInput = field(act.getString(R.string.account_password_new_hint), 128, pw = true); private val confirmPwInput = field(act.getString(R.string.account_password_confirm_hint), 128, pw = true)
    private val pwMsg = txt("", 12f, C_ERR).apply { visibility = GONE }; private val changePwBtn = btn(act.getString(R.string.account_password_title), C_ACTIVE, C_TEXT, C_ACCENT) { submitPassword() }
    private val deleteAccountBtn = btn(act.getString(R.string.account_delete_title), C_DANGER, C_TEXT) { promptDeleteAccount() }
    private val discoverSwitch = purpleSwitch { togglePrivacy("discoverable", it) }; private val activitySwitch = purpleSwitch { togglePrivacy("showActivity", it) }
    private lateinit var passwordCard: LinearLayout
    private lateinit var adminSection: LinearLayout
    private val footerVersion = txt("", 11f, C_MUTED).apply { gravity = Gravity.CENTER }
    private val connCurrentBox = LinearLayout(act).apply { orientation = VERTICAL }
    private val connRegistryBox = LinearLayout(act).apply { orientation = VERTICAL }
    private val appearanceView = AppearanceSettingsView(act, onDisplayScaleChanged)
    private val voiceView = VoiceSettingsView(
        act = act,
        onRequestMicPermission = onRequestMicPermission,
        onRequestCameraPermission = onRequestCameraPermission,
        onPipSettingChanged = onPipSettingChanged,
    )
    private val instanceView = AdminInstanceSettingsView(act)
    private val menuView: LinearLayout; private val accountView: LinearLayout; private val privacyView: LinearLayout; private val connectionsView: LinearLayout; private val scroll: ScrollView

    init {
        orientation = VERTICAL; background = box(C_CARD, 22); setPadding(dp(14), dp(14), dp(14), dp(10)); visibility = GONE
        act.onBackPressedDispatcher.addCallback(act, backCb)
        menuView = buildMenuView(); accountView = buildAccountView(); privacyView = buildPrivacyView(); connectionsView = buildConnectionsView()
        val top = LinearLayout(act).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(btn("←", C_SURF, C_TEXT) { goBack() }.apply { contentDescription = act.getString(R.string.common_back); minWidth = dp(48) }, LayoutParams(-2, -2))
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
        clearStagedMedia()
        loadedServerAvatarBitmap = null; loadedServerBannerBitmap = null
        session = current; profile = null; mode = restored; statusDirty = false; saving = false; changingPw = false; deletingAccount = false; privacyBusy = false
        adminSection.visibility = GONE; adminBadge.visibility = GONE; instanceView.reset()
        curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear(); profileInfo.visibility = GONE; profileMsg.visibility = GONE; pwMsg.visibility = GONE
        renderHeader(current.displayName, current.username, "online", null, null, null)
        renderProfilePreview()
        updateFooter(null)
        visibility = VISIBLE; backCb.isEnabled = true; onNavigationChanged(); renderMode(); syncEnabled(); loadProfile(); loadFooterInfo()
    }
    fun currentModeName(): String = mode.name
    fun refreshVoiceState() = voiceView.refresh()
    fun onCameraPermissionResult(granted: Boolean) = voiceView.onCameraPermissionResult(granted)
    fun onHostStop() = voiceView.onHostStop()
    fun close() {
        avatarJob?.cancel(); bannerJob?.cancel(); avatarPreviewJob?.cancel(); bannerPreviewJob?.cancel()
        clearStagedMedia()
        loadedServerAvatarBitmap = null; loadedServerBannerBitmap = null
        loadReq++; saveReq++; pwReq++; deleteReq++; privacyReq++; connReq++; voiceView.stopObserving(); instanceView.reset()
        curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear()
        session = null; profile = null; visibility = GONE; backCb.isEnabled = false; onNavigationChanged()
    }
    override fun onDetachedFromWindow() {
        avatarJob?.cancel(); bannerJob?.cancel(); avatarPreviewJob?.cancel(); bannerPreviewJob?.cancel()
        super.onDetachedFromWindow()
    }
    private fun goBack() = if (mode != Mode.MENU) { mode = Mode.MENU; renderMode() } else close()
    private fun renderMode() {
        if (mode == Mode.INSTANCE && profile?.isAdmin != true) mode = Mode.MENU
        titleView.text = when (mode) {
            Mode.MENU -> act.getString(R.string.settings_title)
            Mode.ACCOUNT -> act.getString(R.string.settings_tab_account)
            Mode.APPEARANCE -> act.getString(R.string.settings_tab_appearance)
            Mode.VOICE -> act.getString(R.string.settings_tab_voice)
            Mode.PRIVACY -> act.getString(R.string.settings_tab_privacy)
            Mode.CONNECTIONS -> act.getString(R.string.settings_tab_connections)
            Mode.INSTANCE -> act.getString(R.string.settings_tab_instance)
        }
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
        bannerText.text = act.getString(R.string.settings_loading_profile); retryBtn.visibility = GONE; bannerBox.visibility = VISIBLE
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.getMe(current.token) }
            if (req != loadReq || session?.token != current.token) return@launch
            res.onSuccess { loaded ->
                bannerBox.visibility = GONE
                bindProfile(loaded)
                val next = current.copy(
                    username = loaded.username.ifBlank { current.username },
                    displayName = loaded.displayName.ifBlank { loaded.username }.ifBlank { current.displayName },
                    userId = loaded.id.ifBlank { current.userId },
                    avatar = loaded.avatar,
                    avatarColor = loaded.avatarColor,
                )
                if (next != current) {
                    session = next
                    onSessionUpdated(next)
                }
            }.onFailure { err ->
                bannerText.text = err.message ?: act.getString(R.string.settings_load_profile_failed); retryBtn.visibility = VISIBLE; bannerBox.visibility = VISIBLE
            }
            syncEnabled()
        }
    }
    private fun bindProfile(p: UserProfile) {
        profile = p; statusDirty = false
        clearStagedMedia()
        stagedAvatarColor = p.avatarColor
        avatarColorDirty = false
        profileInfo.visibility = GONE
        renderHeader(p.displayName.ifBlank { p.username }, p.username, p.status, p.avatar, p.id, p.avatarColor)
        loadServerBanner(p.banner)
        adminSection.visibility = if (p.isAdmin) VISIBLE else GONE
        adminBadge.visibility = if (p.isAdmin) VISIBLE else GONE
        if (!p.isAdmin) {
            instanceView.reset()
            if (mode == Mode.INSTANCE) { mode = Mode.MENU; renderMode() }
        }
        displayNameInput.setText(p.displayName); bioInput.setText(p.bio); customStatusInput.setText(p.customStatus)
        selectedStatus = p.status.takeIf { it in STATUS_KEYS } ?: "online"; renderStatusPills()
        homeNotice.visibility = if (p.managedByHome) VISIBLE else GONE; passwordCard.visibility = if (p.managedByHome) GONE else VISIBLE
        syncingPrivacy = true; discoverSwitch.isChecked = p.discoverable; activitySwitch.isChecked = p.showActivity; syncingPrivacy = false
        renderColorSwatches(); renderProfilePreview(); syncEnabled()
    }
    private fun renderHeader(displayName: String, username: String, status: String, avatar: String?, userId: String?, avatarColor: String?) {
        avatarJob?.cancel(); loadedServerAvatarBitmap = null
        avatarImage.setImageDrawable(null); avatarImage.visibility = GONE
        val effectiveName = displayName.ifBlank { username }
        val entry = AvatarPalette.resolve(id = userId, name = effectiveName, avatarColor = avatarColor)
        avatarBox.background = AvatarPalette.avatarDrawable(entry, dp(23).toFloat(), dp(1).coerceAtLeast(1), C_SOFT)
        avatarView.text = effectiveName.trim().take(2).uppercase().ifEmpty { "?" }
        cardName.text = effectiveName; cardHandle.text = "@$username"; statusChip.text = statusLabel(status)
        val path = avatar?.trim()?.takeIf { it.isNotEmpty() } ?: run { renderProfilePreview(); return }
        BackspaceApi.getCachedAvatar(path)?.let {
            loadedServerAvatarBitmap = it
            avatarImage.setImageBitmap(it); avatarImage.visibility = VISIBLE
            renderProfilePreview()
            return
        }
        avatarJob = act.lifecycleScope.launch {
            val bmp = runCatching { BackspaceApi.loadChatAvatar(path) }.getOrNull() ?: return@launch
            if (profile?.avatar?.trim() == path) {
                loadedServerAvatarBitmap = bmp
                avatarImage.setImageBitmap(bmp); avatarImage.visibility = VISIBLE
                renderProfilePreview()
            }
        }
    }
    private fun loadServerBanner(banner: String?) {
        bannerJob?.cancel(); loadedServerBannerBitmap = null
        val path = banner?.trim()?.takeIf { it.isNotEmpty() } ?: run { renderProfilePreview(); return }
        BackspaceApi.getCachedBanner(path)?.let {
            loadedServerBannerBitmap = it
            renderProfilePreview()
            return
        }
        bannerJob = act.lifecycleScope.launch {
            val bmp = runCatching { BackspaceApi.loadProfileBanner(path) }.getOrNull() ?: return@launch
            if (profile?.banner?.trim() == path) {
                loadedServerBannerBitmap = bmp
                renderProfilePreview()
            }
        }
    }
    private fun clearStagedMedia() {
        avatarPreviewJob?.cancel(); bannerPreviewJob?.cancel()
        stagedAvatarUri = null; stagedBannerUri = null
        stagedAvatarBitmap = null; stagedBannerBitmap = null
        removeAvatar = false; removeBanner = false
        avatarColorDirty = false; stagedAvatarColor = profile?.avatarColor
    }
    private fun effectiveAvatarColor(): String? = if (avatarColorDirty) stagedAvatarColor else profile?.avatarColor
    private fun hasEffectiveAvatar(): Boolean = when {
        stagedAvatarUri != null -> true
        removeAvatar -> false
        else -> !profile?.avatar.isNullOrBlank()
    }
    private fun hasEffectiveBanner(): Boolean = when {
        stagedBannerUri != null -> true
        removeBanner -> false
        else -> !profile?.banner.isNullOrBlank()
    }
    private fun hasProfileDraftChanges(): Boolean {
        val base = profile ?: return false
        val nextName = displayNameInput.text.toString().trim()
        val nextBio = bioInput.text.toString().trim()
        val nextCustom = customStatusInput.text.toString().trim()
        val baseStatus = base.status.takeIf { it in STATUS_KEYS } ?: "online"
        if (nextCustom != base.customStatus) return true
        if (statusDirty && (selectedStatus != baseStatus || base.status !in STATUS_KEYS)) return true
        if (base.managedByHome) return false
        if (nextName != base.displayName || nextBio != base.bio) return true
        if (stagedAvatarUri != null || stagedBannerUri != null) return true
        if (removeAvatar && !base.avatar.isNullOrBlank()) return true
        if (removeBanner && !base.banner.isNullOrBlank()) return true
        if (avatarColorDirty && stagedAvatarColor != base.avatarColor) return true
        return false
    }
    private fun stageAvatarUri(uri: Uri) {
        avatarPreviewJob?.cancel()
        stagedAvatarUri = uri; removeAvatar = false
        stagedAvatarBitmap = null
        profileMsg.visibility = GONE
        showPendingProfileHint()
        renderProfilePreview(); syncEnabled()
        avatarPreviewJob = act.lifecycleScope.launch {
            val bmp = BackspaceApi.decodeLocalProfilePreview(act.contentResolver, uri, 256)
            if (stagedAvatarUri == uri && bmp != null) {
                stagedAvatarBitmap = bmp
                renderProfilePreview()
            }
        }
    }
    private fun stageBannerUri(uri: Uri) {
        bannerPreviewJob?.cancel()
        stagedBannerUri = uri; removeBanner = false
        stagedBannerBitmap = null
        profileMsg.visibility = GONE
        showPendingProfileHint()
        renderProfilePreview(); syncEnabled()
        bannerPreviewJob = act.lifecycleScope.launch {
            val bmp = BackspaceApi.decodeLocalProfilePreview(act.contentResolver, uri, 960)
            if (stagedBannerUri == uri && bmp != null) {
                stagedBannerBitmap = bmp
                renderProfilePreview()
            }
        }
    }
    private fun stageRemoveAvatar() {
        if (!hasEffectiveAvatar() || saving || profile?.managedByHome != false) return
        avatarPreviewJob?.cancel()
        val hadServerAvatar = !profile?.avatar.isNullOrBlank()
        stagedAvatarUri = null; stagedAvatarBitmap = null
        removeAvatar = hadServerAvatar
        profileMsg.visibility = GONE
        if (hasProfileDraftChanges()) showPendingProfileHint() else profileInfo.visibility = GONE
        renderProfilePreview(); syncEnabled()
    }
    private fun stageRemoveBanner() {
        if (!hasEffectiveBanner() || saving || profile?.managedByHome != false) return
        bannerPreviewJob?.cancel()
        val hadServerBanner = !profile?.banner.isNullOrBlank()
        stagedBannerUri = null; stagedBannerBitmap = null
        removeBanner = hadServerBanner
        profileMsg.visibility = GONE
        if (hasProfileDraftChanges()) showPendingProfileHint() else profileInfo.visibility = GONE
        renderProfilePreview(); syncEnabled()
    }
    private fun stageAvatarColor(colorKey: String?) {
        if (saving || profile?.managedByHome != false) return
        stagedAvatarColor = AvatarPalette.normalize(colorKey)
        avatarColorDirty = stagedAvatarColor != profile?.avatarColor
        profileMsg.visibility = GONE
        if (hasProfileDraftChanges()) showPendingProfileHint() else profileInfo.visibility = GONE
        renderColorSwatches(); renderProfilePreview(); syncEnabled()
    }
    private fun resetProfileDraft() {
        val base = profile ?: return
        if (saving) return
        clearStagedMedia()
        statusDirty = false
        displayNameInput.setText(base.displayName)
        bioInput.setText(base.bio)
        customStatusInput.setText(base.customStatus)
        selectedStatus = base.status.takeIf { it in STATUS_KEYS } ?: "online"
        profileMsg.visibility = GONE
        profileInfo.visibility = GONE
        renderStatusPills(); renderColorSwatches(); renderProfilePreview(); syncEnabled()
    }
    private fun showPendingProfileHint() {
        profileInfo.text = act.getString(R.string.account_pending_save_hint)
        profileInfo.visibility = VISIBLE
    }
    private fun renderColorSwatches() {
        val current = effectiveAvatarColor()
        colorSwatches.forEach { (key, view) ->
            val entry = AvatarPalette.resolve(avatarColor = key)
            val selected = current == key
            view.isSelected = selected
            view.background = AvatarPalette.avatarDrawable(
                entry,
                0f,
                strokePx = dp(if (selected) 3 else 1).coerceAtLeast(1),
                strokeColor = if (selected) Color.WHITE else C_BORDER,
                oval = true,
            )
            val label = avatarColorLabel(key)
            view.contentDescription = if (selected) act.getString(R.string.common_selected_a11y, label) else label
        }
        val isDefault = current == null
        val defaultLabel = act.getString(R.string.common_default)
        defaultColorChip.isSelected = isDefault
        defaultColorChip.background = box(if (isDefault) C_ACTIVE else C_CARD, 99, if (isDefault) C_SOFT else C_BORDER)
        defaultColorChip.setTextColor(if (isDefault) C_TEXT else C_MUTED)
        defaultColorChip.contentDescription = if (isDefault) act.getString(R.string.common_selected_a11y, defaultLabel) else defaultLabel
    }
    private fun renderProfilePreview() {
        val p = profile
        val username = p?.username ?: session?.username.orEmpty()
        val typedName = displayNameInput.text?.toString()?.trim().orEmpty()
        val effectiveName = typedName.ifEmpty { p?.displayName?.ifBlank { username } ?: session?.displayName?.ifBlank { username } ?: "" }
        val typedBio = bioInput.text?.toString()?.trim().orEmpty()
        val entry = AvatarPalette.resolve(id = p?.id, name = effectiveName, avatarColor = effectiveAvatarColor())

        previewBannerBox.background = AvatarPalette.bannerFallbackDrawable(entry, dp(14).toFloat())
        val bannerBmp = when {
            stagedBannerBitmap != null -> stagedBannerBitmap
            stagedBannerUri != null -> null
            removeBanner -> null
            else -> loadedServerBannerBitmap
        }
        if (bannerBmp != null) {
            previewBannerImage.setImageBitmap(bannerBmp)
            previewBannerImage.visibility = VISIBLE
        } else {
            previewBannerImage.setImageDrawable(null)
            previewBannerImage.visibility = GONE
        }

        previewAvatarCircle.background = AvatarPalette.avatarDrawable(entry, 0f, oval = true)
        previewAvatarInitial.text = effectiveName.trim().take(2).uppercase().ifEmpty { "?" }
        val avatarBmp = when {
            stagedAvatarBitmap != null -> stagedAvatarBitmap
            stagedAvatarUri != null -> null
            removeAvatar -> null
            else -> loadedServerAvatarBitmap
        }
        if (avatarBmp != null) {
            previewAvatarImage.setImageBitmap(avatarBmp)
            previewAvatarImage.visibility = VISIBLE
        } else {
            previewAvatarImage.setImageDrawable(null)
            previewAvatarImage.visibility = GONE
        }

        previewName.text = effectiveName.ifBlank { username }
        previewHandle.text = if (username.isNotBlank()) "@$username" else ""
        previewBio.text = typedBio
        previewBio.visibility = if (typedBio.isNotEmpty()) VISIBLE else GONE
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
        val serverPart = info?.version?.takeIf { it.isNotBlank() }?.let { act.getString(R.string.settings_footer_server_part, it) }.orEmpty()
        footerVersion.text = act.getString(R.string.settings_footer_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, host, serverPart)
    }
    private fun saveProfile() {
        val current = session ?: return; val base = profile ?: return; val payload = JSONObject()
        val nextName = displayNameInput.text.toString().trim(); val nextBio = bioInput.text.toString().trim(); val nextCustom = customStatusInput.text.toString().trim()
        if (!base.managedByHome) { if (nextName != base.displayName) payload.put("displayName", nextName); if (nextBio != base.bio) payload.put("bio", nextBio) }
        if (nextCustom != base.customStatus) payload.put("customStatus", nextCustom)
        val baseStatus = base.status.takeIf { it in STATUS_KEYS } ?: "online"
        if (statusDirty && (selectedStatus != baseStatus || base.status !in STATUS_KEYS)) payload.put("status", selectedStatus)
        val avatarUri = stagedAvatarUri.takeUnless { base.managedByHome }
        val bannerUri = stagedBannerUri.takeUnless { base.managedByHome }
        if (!base.managedByHome) {
            if (avatarUri == null && removeAvatar && !base.avatar.isNullOrBlank()) payload.put("avatar", JSONObject.NULL)
            if (bannerUri == null && removeBanner && !base.banner.isNullOrBlank()) payload.put("banner", JSONObject.NULL)
            if (avatarColorDirty && stagedAvatarColor != base.avatarColor) {
                payload.put("avatarColor", stagedAvatarColor ?: JSONObject.NULL)
            }
        }
        if (payload.length() == 0 && avatarUri == null && bannerUri == null) { profileMsg.text = act.getString(R.string.account_no_changes); profileMsg.visibility = VISIBLE; return }
        profileMsg.visibility = GONE; profileInfo.visibility = GONE; saving = true; syncEnabled(); val req = ++saveReq
        act.lifecycleScope.launch {
            val res = runCatching {
                if (avatarUri != null) {
                    payload.put("avatar", BackspaceApi.uploadProfileImage(current.token, act.contentResolver, avatarUri, BackspaceApi.ProfileImageKind.AVATAR))
                }
                if (bannerUri != null) {
                    payload.put("banner", BackspaceApi.uploadProfileImage(current.token, act.contentResolver, bannerUri, BackspaceApi.ProfileImageKind.BANNER))
                }
                BackspaceApi.updateMe(current.token, payload)
            }
            if (req != saveReq || session?.token != current.token) return@launch
            saving = false
            res.onSuccess { updated ->
                if (base.avatar != updated.avatar) BackspaceApi.evictProfileImageCache(base.avatar)
                if (avatarUri != null) BackspaceApi.evictProfileImageCache(updated.avatar)
                if (base.banner != updated.banner) BackspaceApi.evictProfileImageCache(base.banner)
                if (bannerUri != null) BackspaceApi.evictProfileImageCache(updated.banner)
                bindProfile(updated)
                val next = current.copy(
                    username = updated.username.ifBlank { current.username },
                    displayName = updated.displayName.ifBlank { updated.username }.ifBlank { current.displayName },
                    userId = updated.id.ifBlank { current.userId },
                    avatar = updated.avatar,
                    avatarColor = updated.avatarColor,
                )
                session = next; onSessionUpdated(next); Toast.makeText(act, act.getString(R.string.account_updated), Toast.LENGTH_SHORT).show()
            }.onFailure { err -> profileMsg.text = err.message ?: act.getString(R.string.account_update_failed); profileMsg.visibility = VISIBLE }
            syncEnabled()
        }
    }
    private fun submitPassword() {
        val current = session ?: return
        val cur = curPwInput.text.toString(); val next = newPwInput.text.toString(); val confirm = confirmPwInput.text.toString()
        val err = when {
            cur.isEmpty() -> act.getString(R.string.account_password_current_required)
            next.length < 8 -> act.getString(R.string.account_password_too_short)
            next != confirm -> act.getString(R.string.account_password_mismatch)
            else -> null
        }
        if (err != null) { pwMsg.text = err; pwMsg.visibility = VISIBLE; return }
        pwMsg.visibility = GONE; changingPw = true; syncEnabled(); val req = ++pwReq
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.changePassword(current.token, cur, next) }
            if (req != pwReq || session?.token != current.token) return@launch
            changingPw = false
            res.onSuccess { newToken ->
                curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear()
                val updated = current.copy(token = newToken); session = updated; onSessionUpdated(updated)
                Toast.makeText(act, act.getString(R.string.account_password_changed), Toast.LENGTH_SHORT).show()
            }.onFailure { e -> pwMsg.text = e.message ?: act.getString(R.string.account_password_change_failed); pwMsg.visibility = VISIBLE }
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
                Toast.makeText(act, err.message ?: act.getString(R.string.privacy_save_failed), Toast.LENGTH_SHORT).show()
            }
            syncEnabled()
        }
    }
    private fun promptDeleteAccount() {
        val current = session ?: return; val p = profile ?: return
        if (deletingAccount) return
        val wrap = LinearLayout(act).apply { orientation = VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)) }
        val confirmUser = field(act.getString(R.string.account_delete_confirm_user_hint, p.username), 64)
        val confirmPw = field(act.getString(R.string.account_delete_confirm_pw_hint), 128, pw = true)
        wrap.addView(txt(act.getString(R.string.account_delete_confirm_msg, p.username), 13f, C_MUTED))
        wrap.addView(confirmUser, lpTop(10))
        if (!p.managedByHome) wrap.addView(confirmPw, lpTop(8))
        val errView = txt("", 12f, C_ERR).apply { visibility = GONE }
        wrap.addView(errView, lpTop(8))
        val dlg = AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.account_delete_title))
            .setView(wrap)
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .setPositiveButton(act.getString(R.string.common_delete), null)
            .show()
        val pos = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        pos.setOnClickListener {
            val typedUser = confirmUser.text.toString().trim()
            val typedPw = confirmPw.text.toString()
            if (typedUser != p.username) { errView.text = act.getString(R.string.account_delete_user_mismatch); errView.visibility = VISIBLE; return@setOnClickListener }
            if (!p.managedByHome && typedPw.isEmpty()) { errView.text = act.getString(R.string.account_delete_pw_required); errView.visibility = VISIBLE; return@setOnClickListener }
            errView.visibility = GONE; pos.isEnabled = false; deletingAccount = true; syncEnabled(); val req = ++deleteReq
            act.lifecycleScope.launch {
                val res = runCatching { BackspaceApi.deleteAccount(current.token, typedUser, if (p.managedByHome) null else typedPw) }
                if (req != deleteReq || session?.token != current.token) return@launch
                deletingAccount = false; syncEnabled()
                res.onSuccess {
                    dlg.dismiss()
                    Toast.makeText(act, act.getString(R.string.account_deleted), Toast.LENGTH_SHORT).show()
                    onLogout()
                }.onFailure { err ->
                    pos.isEnabled = true; errView.text = err.message ?: act.getString(R.string.account_delete_failed); errView.visibility = VISIBLE
                }
            }
        }
    }
    private fun openConnections() {
        mode = Mode.CONNECTIONS; renderMode(); loadConnections()
    }
    private fun loadConnections() {
        val current = session ?: return; val req = ++connReq
        connCurrentBox.removeAllViews(); connCurrentBox.addView(txt(act.getString(R.string.connections_loading_server), 13f, C_MUTED))
        connRegistryBox.removeAllViews(); connRegistryBox.addView(txt(act.getString(R.string.connections_loading_linked), 13f, C_MUTED))
        act.lifecycleScope.launch {
            val infoRes = runCatching { BackspaceApi.getInstanceInfo() }
            val regRes = runCatching { BackspaceApi.getFederationRegistry(current.token) }
            if (req != connReq || session?.token != current.token) return@launch
            connCurrentBox.removeAllViews()
            infoRes.onSuccess { info ->
                val host = BuildConfig.BASE_URL.removePrefix("https://").removePrefix("http://").trimEnd('/')
                connCurrentBox.addView(txt(info.name, 15f, C_TEXT, true))
                connCurrentBox.addView(txt("$host · v${info.version.ifBlank { "?" }}${info.commit?.take(7)?.let { " ($it)" }.orEmpty()}", 12f, C_MUTED), lpTop(3))
                val openLabel = act.getString(R.string.connections_open)
                val closedLabel = act.getString(R.string.connections_closed)
                val activeLabel = act.getString(R.string.connections_active)
                val inactiveLabel = act.getString(R.string.connections_inactive)
                val flags = listOf(
                    act.getString(R.string.connections_flag_registration, if (info.registrationOpen) openLabel else closedLabel),
                    act.getString(R.string.connections_flag_federated, if (info.federatedRegistrationOpen) openLabel else closedLabel),
                    act.getString(R.string.connections_flag_directory, if (info.directoryEnabled) activeLabel else inactiveLabel),
                ).joinToString(" · ")
                connCurrentBox.addView(txt(flags, 12f, C_SOFT), lpTop(6))
                info.sourceCodeUrl?.takeIf { it.startsWith("https://") }?.let { url ->
                    connCurrentBox.addView(btn(act.getString(R.string.connections_view_source), C_ACTIVE, C_TEXT, C_ACCENT) {
                        runCatching { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }, lpTop(10))
                }
            }.onFailure { connCurrentBox.addView(txt(it.message ?: act.getString(R.string.connections_load_server_failed), 13f, C_ERR)) }
            connRegistryBox.removeAllViews()
            regRes.onSuccess { items ->
                if (items.isEmpty()) {
                    connRegistryBox.addView(txt(act.getString(R.string.connections_linked_empty), 13f, C_MUTED))
                } else {
                    items.forEachIndexed { idx, item ->
                        if (idx > 0) connRegistryBox.addView(View(act).apply { setBackgroundColor(C_BORDER) }, LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(10); bottomMargin = dp(10) })
                        connRegistryBox.addView(txt(item.label?.ifBlank { null } ?: item.origin, 14f, C_TEXT, true))
                        val detail = listOfNotNull(item.origin, item.username?.let { "@$it" }, item.status).joinToString(" · ")
                        connRegistryBox.addView(txt(detail, 12f, C_MUTED), lpTop(2))
                    }
                }
            }.onFailure { connRegistryBox.addView(txt(it.message ?: act.getString(R.string.connections_load_linked_failed), 13f, C_ERR)) }
        }
    }
    private fun syncEnabled() {
        val loaded = profile != null; val editable = loaded && profile?.managedByHome != true
        profileMediaBox.visibility = if (editable) VISIBLE else GONE
        changeAvatarBtn.isEnabled = editable && !saving; changeAvatarBtn.alpha = if (changeAvatarBtn.isEnabled) 1f else 0.5f
        removeAvatarBtn.isEnabled = editable && !saving && hasEffectiveAvatar(); removeAvatarBtn.alpha = if (removeAvatarBtn.isEnabled) 1f else 0.45f
        changeBannerBtn.isEnabled = editable && !saving; changeBannerBtn.alpha = if (changeBannerBtn.isEnabled) 1f else 0.5f
        removeBannerBtn.isEnabled = editable && !saving && hasEffectiveBanner(); removeBannerBtn.alpha = if (removeBannerBtn.isEnabled) 1f else 0.45f
        colorSwatches.values.forEach { it.isEnabled = editable && !saving; it.alpha = if (editable && !saving) 1f else 0.5f }
        defaultColorChip.isEnabled = editable && !saving; defaultColorChip.alpha = if (editable && !saving) 1f else 0.5f
        displayNameInput.isEnabled = editable && !saving; bioInput.isEnabled = editable && !saving; customStatusInput.isEnabled = loaded && !saving
        val dirty = loaded && hasProfileDraftChanges()
        resetProfileBtn.isEnabled = dirty && !saving; resetProfileBtn.alpha = if (resetProfileBtn.isEnabled) 1f else 0.45f
        saveProfileBtn.isEnabled = loaded && !saving; saveProfileBtn.alpha = if (saveProfileBtn.isEnabled) 1f else 0.5f
        saveProfileBtn.text = if (saving) act.getString(R.string.common_saving) else act.getString(R.string.account_save_changes)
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
        addView(txt(act.getString(R.string.settings_group_user), 12f, C_MUTED, true), lpTop(16, 6))
        addView(navRow(act.getString(R.string.settings_tab_account), act.getString(R.string.settings_sub_account)) { mode = Mode.ACCOUNT; renderMode() }, lpTop(0, 8))
        addView(navRow(act.getString(R.string.settings_tab_appearance), act.getString(R.string.settings_sub_appearance)) { mode = Mode.APPEARANCE; renderMode() }, lpTop(0, 8))
        addView(navRow(act.getString(R.string.settings_tab_voice), act.getString(R.string.settings_sub_voice)) { mode = Mode.VOICE; renderMode() }, lpTop(0, 8))
        addView(navRow(act.getString(R.string.settings_tab_privacy), act.getString(R.string.settings_sub_privacy)) { mode = Mode.PRIVACY; renderMode() }, lpTop(0, 8))
        addView(txt(act.getString(R.string.settings_group_app), 12f, C_MUTED, true), lpTop(10, 6))
        addView(navRow(act.getString(R.string.settings_tab_connections), act.getString(R.string.settings_sub_connections)) { openConnections() }, lpTop(0, 8))
        adminSection = LinearLayout(act).apply {
            orientation = VERTICAL; visibility = GONE
            addView(txt(act.getString(R.string.settings_group_admin), 12f, C_MUTED, true), lpTop(10, 6))
            addView(navRow(act.getString(R.string.settings_tab_instance), act.getString(R.string.settings_sub_instance)) {
                val current = session ?: return@navRow
                val currentProfile = profile ?: return@navRow
                if (!currentProfile.isAdmin) return@navRow
                mode = Mode.INSTANCE; renderMode(); instanceView.load(current.token, currentProfile.id)
            }, lpTop(0, 8))
        }
        addView(adminSection, LayoutParams(-1, -2))
        addView(btn(act.getString(R.string.settings_logout), C_DANGER, C_TEXT) { onLogout() }, lpTop(4, 14))
        addView(footerVersion, lpTop(2, 8))
    }
    private fun buildAccountView() = LinearLayout(act).apply {
        orientation = VERTICAL; addView(homeNotice, lpTop(0, 10)); addView(txt(act.getString(R.string.account_section_customize), 12f, C_MUTED, true), lpTop(2, 6))
        val previewAvatarFrame = FrameLayout(act).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(C_SURF)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            elevation = dp(2).toFloat()
            addView(previewAvatarCircle, FrameLayout.LayoutParams(-1, -1))
        }
        val previewHeader = FrameLayout(act).apply {
            clipChildren = false
            clipToPadding = false
            addView(previewBannerBox, FrameLayout.LayoutParams(-1, dp(88), Gravity.TOP))
            addView(previewAvatarFrame, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.TOP or Gravity.START).apply {
                marginStart = dp(14)
                topMargin = dp(55)
            })
        }
        val previewCard = LinearLayout(act).apply {
            orientation = VERTICAL; background = box(C_SURF, 16, C_BORDER); clipToOutline = true; clipChildren = false
            addView(previewHeader, LayoutParams(-1, -2))
            addView(LinearLayout(act).apply {
                orientation = VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(14))
                addView(previewName); addView(previewHandle, lpTop(2)); addView(previewBio, lpTop(6))
            }, LayoutParams(-1, -2))
        }
        addView(previewCard, lpTop(0, 12))
        val previewWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { renderProfilePreview(); syncEnabled() }
        }
        displayNameInput.addTextChangedListener(previewWatcher)
        bioInput.addTextChangedListener(previewWatcher)
        customStatusInput.addTextChangedListener(previewWatcher)
        addView(txt(act.getString(R.string.account_section_profile_status), 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
            addView(profileMediaBox.apply {
                addView(txt(act.getString(R.string.account_avatar_label), 12f, C_MUTED, true))
                addView(LinearLayout(act).apply {
                    orientation = HORIZONTAL
                    addView(changeAvatarBtn, LayoutParams(0, -2, 1f))
                    addView(removeAvatarBtn, LayoutParams(-2, -2).apply { marginStart = dp(8) })
                }, lpTop(6, 12))
                addView(txt(act.getString(R.string.account_banner_label), 12f, C_MUTED, true))
                addView(LinearLayout(act).apply {
                    orientation = HORIZONTAL
                    addView(changeBannerBtn, LayoutParams(0, -2, 1f))
                    addView(removeBannerBtn, LayoutParams(-2, -2).apply { marginStart = dp(8) })
                }, lpTop(6, 12))
                addView(txt(act.getString(R.string.account_avatar_color_label), 12f, C_MUTED, true))
                val swatchRow = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                AvatarPalette.ENTRIES.forEachIndexed { idx, entry ->
                    val swatch = View(act).apply {
                        isClickable = true; isFocusable = true
                        setOnClickListener { stageAvatarColor(entry.key) }
                    }
                    colorSwatches[entry.key] = swatch
                    swatchRow.addView(swatch, LayoutParams(dp(34), dp(34)).apply {
                        if (idx > 0) marginStart = dp(8)
                    })
                }
                addView(HorizontalScrollView(act).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(swatchRow, ViewGroup.LayoutParams(-2, -2))
                }, lpTop(8, 8))
                addView(defaultColorChip, LayoutParams(-2, -2).apply { bottomMargin = dp(12) })
                addView(View(act).apply { setBackgroundColor(C_BORDER) }, LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(12) })
            }, lpTop(0, 0))
            addView(txt(act.getString(R.string.account_display_name_label), 12f, C_MUTED, true)); addView(displayNameInput, lpTop(6, 10))
            addView(txt(act.getString(R.string.account_bio_label), 12f, C_MUTED, true)); addView(bioInput, lpTop(6, 10)); addView(txt(act.getString(R.string.account_status_label), 12f, C_MUTED, true))
            val pillRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            STATUS_KEYS.forEach { key ->
                val pill = txt(statusLabel(key), 13f, C_TEXT, true).apply { gravity = Gravity.CENTER; minHeight = dp(42); isClickable = true; isFocusable = true; setOnClickListener { selectedStatus = key; statusDirty = true; renderStatusPills(); syncEnabled() } }
                statusButtons[key] = pill; pillRow.addView(pill, LayoutParams(0, -2, 1f).apply { if (pillRow.childCount > 0) marginStart = dp(6) })
            }
            addView(pillRow, lpTop(6, 10)); addView(txt(act.getString(R.string.account_custom_status_label), 12f, C_MUTED, true)); addView(customStatusInput, lpTop(6, 10))
            addView(profileInfo, lpTop(0, 8)); addView(profileMsg, lpTop(0, 8))
            addView(LinearLayout(act).apply {
                orientation = HORIZONTAL
                addView(resetProfileBtn, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                addView(saveProfileBtn, LayoutParams(0, -2, 1f))
            }, lpTop(2))
        }, lpTop(0, 16))
        passwordCard = card().apply {
            addView(txt(act.getString(R.string.account_password_title), 14f, C_TEXT, true), lpTop(0, 10)); addView(curPwInput, lpTop(0, 8))
            addView(newPwInput, lpTop(0, 8)); addView(confirmPwInput, lpTop(0, 8)); addView(pwMsg, lpTop(0, 8)); addView(changePwBtn, lpTop(2))
        }
        addView(passwordCard, lpTop(0, 12))
        addView(card().apply {
            addView(txt(act.getString(R.string.account_delete_title), 14f, C_ERR, true))
            addView(txt(act.getString(R.string.account_delete_desc), 12f, C_MUTED), lpTop(4, 10))
            addView(deleteAccountBtn, lpTop(2))
        }, lpTop(0, 12))
    }
    private fun buildPrivacyView() = card().apply {
        addView(toggleRow(act.getString(R.string.privacy_discoverable_title), act.getString(R.string.privacy_discoverable_desc), discoverSwitch))
        addView(View(act).apply { setBackgroundColor(C_BORDER) }, LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(12); bottomMargin = dp(12) })
        addView(toggleRow(act.getString(R.string.privacy_activity_title), act.getString(R.string.privacy_activity_desc), activitySwitch))
    }
    private fun buildConnectionsView() = LinearLayout(act).apply {
        orientation = VERTICAL
        addView(txt(act.getString(R.string.connections_current_title), 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply { addView(connCurrentBox, LayoutParams(-1, -2)) }, lpTop(0, 12))
        addView(txt(act.getString(R.string.connections_linked_title), 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply { addView(connRegistryBox, LayoutParams(-1, -2)) }, lpTop(0, 12))
    }
    private fun renderStatusPills() = statusButtons.forEach { (key, v) ->
        val on = key == selectedStatus; val label = statusLabel(key); v.isSelected = on
        v.contentDescription = if (on) act.getString(R.string.common_selected_a11y, label) else label
        v.background = box(if (on) C_ACTIVE else C_CARD, 12, if (on) C_SOFT else C_BORDER); v.setTextColor(if (on) C_TEXT else C_MUTED)
    }
    private fun statusLabel(key: String): String = when (key) {
        "online" -> act.getString(R.string.status_online)
        "idle" -> act.getString(R.string.status_idle)
        "dnd" -> act.getString(R.string.status_dnd)
        else -> act.getString(R.string.status_offline)
    }
    private fun avatarColorLabel(key: String): String = when (key) {
        "mint" -> act.getString(R.string.color_mint)
        "sky" -> act.getString(R.string.color_sky)
        "lavender" -> act.getString(R.string.color_lavender)
        "coral" -> act.getString(R.string.color_coral)
        "rose" -> act.getString(R.string.color_rose)
        "teal" -> act.getString(R.string.color_teal)
        "amber" -> act.getString(R.string.color_amber)
        else -> key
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
        val STATUS_KEYS = listOf("online", "idle", "dnd")
    }
}

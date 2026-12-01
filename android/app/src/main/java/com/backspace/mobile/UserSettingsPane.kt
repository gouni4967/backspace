package com.backspace.mobile

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.*
import android.view.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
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
)

internal class UserSettingsPane(
    private val act: AppCompatActivity, private val onSessionUpdated: (AuthSession) -> Unit,
    private val onLogout: () -> Unit, private val onNavigationChanged: () -> Unit,
) : LinearLayout(act) {
    private enum class Mode { MENU, ACCOUNT, PRIVACY }
    private var mode = Mode.MENU; private var session: AuthSession? = null; private var profile: UserProfile? = null
    private var selectedStatus = "online"; private var statusDirty = false
    private var saving = false; private var changingPw = false; private var privacyBusy = false; private var syncingPrivacy = false
    private var loadReq = 0; private var saveReq = 0; private var pwReq = 0; private var privacyReq = 0
    private val backCb = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = goBack() }
    private val titleView = txt("설정", 19f, C_TEXT, true); private val bannerText = txt("", 13f, C_MUTED)
    private val retryBtn = btn("다시 시도", C_SURF, C_TEXT) { loadProfile() }.apply { visibility = GONE }
    private val bannerBox = card().apply { visibility = GONE; addView(bannerText); addView(retryBtn, lpTop(8)) }
    private val avatarView = txt("?", 16f, C_SOFT, true).apply { gravity = Gravity.CENTER; background = box(C_ACTIVE, 23, C_SOFT) }
    private val cardName = txt("", 16f, C_TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val cardHandle = txt("", 13f, C_MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val statusChip = txt("온라인", 11f, C_SOFT, true).apply { background = box(C_ACTIVE, 99, C_ACCENT); setPadding(dp(9), dp(4), dp(9), dp(4)) }
    private val homeNotice = txt("연동된 홈 서버에서 프로필이 관리됩니다. 상태와 상태 메시지만 변경할 수 있어요.", 12f, C_SOFT).apply { background = box(C_ACTIVE, 12, C_ACCENT); setPadding(dp(12), dp(10), dp(12), dp(10)); visibility = GONE }
    private val displayNameInput = field("표시 이름 (최대 32자)", 32); private val bioInput = field("자신을 소개해 보세요...", 190, multiLine = true); private val customStatusInput = field("지금 무엇을 하고 있나요?", 128)
    private val statusButtons = LinkedHashMap<String, TextView>(); private val profileMsg = txt("", 12f, C_ERR).apply { visibility = GONE }
    private val saveProfileBtn = btn("변경 사항 저장", C_ACCENT, C_TEXT) { saveProfile() }
    private val curPwInput = field("현재 비밀번호", 128, pw = true); private val newPwInput = field("새 비밀번호 (최소 8자)", 128, pw = true); private val confirmPwInput = field("새 비밀번호 확인", 128, pw = true)
    private val pwMsg = txt("", 12f, C_ERR).apply { visibility = GONE }; private val changePwBtn = btn("비밀번호 변경", C_ACTIVE, C_TEXT, C_ACCENT) { submitPassword() }
    private val discoverSwitch = purpleSwitch { togglePrivacy("discoverable", it) }; private val activitySwitch = purpleSwitch { togglePrivacy("showActivity", it) }
    private lateinit var passwordCard: LinearLayout
    private val menuView: LinearLayout; private val accountView: LinearLayout; private val privacyView: LinearLayout; private val scroll: ScrollView

    init {
        orientation = VERTICAL; background = box(C_CARD, 22); setPadding(dp(14), dp(14), dp(14), dp(10)); visibility = GONE
        act.onBackPressedDispatcher.addCallback(act, backCb)
        menuView = buildMenuView(); accountView = buildAccountView(); privacyView = buildPrivacyView()
        val top = LinearLayout(act).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(btn("←", C_SURF, C_TEXT) { goBack() }.apply { contentDescription = "뒤로"; minWidth = dp(48) }, LayoutParams(-2, -2))
            addView(titleView, LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        }
        val body = LinearLayout(act).apply {
            orientation = VERTICAL; addView(bannerBox, lpTop(0, 10))
            addView(menuView, LayoutParams(-1, -2)); addView(accountView, LayoutParams(-1, -2)); addView(privacyView, LayoutParams(-1, -2))
        }
        scroll = ScrollView(act).apply { addView(body, ViewGroup.LayoutParams(-1, -2)) }
        addView(top, LayoutParams(-1, -2).apply { bottomMargin = dp(10) }); addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun open(current: AuthSession) {
        session = current; profile = null; mode = Mode.MENU; statusDirty = false; saving = false; changingPw = false; privacyBusy = false
        curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear(); profileMsg.visibility = GONE; pwMsg.visibility = GONE
        renderHeader(current.displayName, current.username, "online")
        visibility = VISIBLE; backCb.isEnabled = true; onNavigationChanged(); renderMode(); syncEnabled(); loadProfile()
    }
    fun close() {
        loadReq++; saveReq++; pwReq++; privacyReq++; curPwInput.text.clear(); newPwInput.text.clear(); confirmPwInput.text.clear()
        session = null; profile = null; visibility = GONE; backCb.isEnabled = false; onNavigationChanged()
    }
    private fun goBack() = if (mode != Mode.MENU) { mode = Mode.MENU; renderMode() } else close()
    private fun renderMode() {
        titleView.text = when (mode) { Mode.MENU -> "설정"; Mode.ACCOUNT -> "내 계정"; Mode.PRIVACY -> "개인정보 보호" }
        menuView.visibility = if (mode == Mode.MENU) VISIBLE else GONE; accountView.visibility = if (mode == Mode.ACCOUNT) VISIBLE else GONE
        privacyView.visibility = if (mode == Mode.PRIVACY) VISIBLE else GONE; scroll.scrollTo(0, 0)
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
        profile = p; statusDirty = false; renderHeader(p.displayName.ifBlank { p.username }, p.username, p.status)
        displayNameInput.setText(p.displayName); bioInput.setText(p.bio); customStatusInput.setText(p.customStatus)
        selectedStatus = p.status.takeIf { it in STATUS_LABELS } ?: "online"; renderStatusPills()
        homeNotice.visibility = if (p.managedByHome) VISIBLE else GONE; passwordCard.visibility = if (p.managedByHome) GONE else VISIBLE
        syncingPrivacy = true; discoverSwitch.isChecked = p.discoverable; activitySwitch.isChecked = p.showActivity; syncingPrivacy = false; syncEnabled()
    }
    private fun renderHeader(displayName: String, username: String, status: String) {
        avatarView.text = displayName.trim().ifEmpty { username }.take(2).uppercase().ifEmpty { "?" }
        cardName.text = displayName.ifBlank { username }; cardHandle.text = "@$username"; statusChip.text = STATUS_LABELS[status] ?: "오프라인"
    }
    private fun saveProfile() {
        val current = session ?: return; val base = profile ?: return; val payload = JSONObject()
        val nextName = displayNameInput.text.toString().trim(); val nextBio = bioInput.text.toString().trim(); val nextCustom = customStatusInput.text.toString().trim()
        if (!base.managedByHome) { if (nextName != base.displayName) payload.put("displayName", nextName); if (nextBio != base.bio) payload.put("bio", nextBio) }
        if (nextCustom != base.customStatus) payload.put("customStatus", nextCustom)
        val baseStatus = base.status.takeIf { it in STATUS_LABELS } ?: "online"
        if (statusDirty && (selectedStatus != baseStatus || base.status !in STATUS_LABELS)) payload.put("status", selectedStatus)
        if (payload.length() == 0) { profileMsg.text = "변경된 내용이 없습니다"; profileMsg.visibility = VISIBLE; return }
        profileMsg.visibility = GONE; saving = true; syncEnabled(); val req = ++saveReq
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.updateMe(current.token, payload) }
            if (req != saveReq || session?.token != current.token) return@launch
            saving = false
            res.onSuccess { updated ->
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
    private fun syncEnabled() {
        val loaded = profile != null; val editable = loaded && profile?.managedByHome != true
        displayNameInput.isEnabled = editable && !saving; bioInput.isEnabled = editable && !saving; customStatusInput.isEnabled = loaded && !saving
        saveProfileBtn.isEnabled = loaded && !saving; saveProfileBtn.alpha = if (saveProfileBtn.isEnabled) 1f else 0.5f
        statusButtons.values.forEach { it.isEnabled = loaded && !saving }
        changePwBtn.isEnabled = editable && !changingPw; changePwBtn.alpha = if (changePwBtn.isEnabled) 1f else 0.5f
        discoverSwitch.isEnabled = loaded && !privacyBusy; activitySwitch.isEnabled = loaded && !privacyBusy
    }
    private fun buildMenuView() = LinearLayout(act).apply {
        orientation = VERTICAL
        addView(LinearLayout(act).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = box(C_SURF, 16, C_BORDER); setPadding(dp(14), dp(14), dp(14), dp(14))
            addView(avatarView, LayoutParams(dp(46), dp(46)))
            addView(LinearLayout(act).apply { orientation = VERTICAL; addView(cardName); addView(cardHandle, lpTop(2)) }, LayoutParams(0, -2, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
            addView(statusChip, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2))
        addView(txt("사용자 설정", 12f, C_MUTED, true), lpTop(16, 6))
        addView(navRow("내 계정", "프로필, 상태, 비밀번호 관리") { mode = Mode.ACCOUNT; renderMode() }, lpTop(0, 8))
        addView(navRow("개인정보 보호", "프로필 검색, 활동 상태 공유") { mode = Mode.PRIVACY; renderMode() }, lpTop(0, 14))
        addView(btn("로그아웃", C_DANGER, C_TEXT) { onLogout() }, lpTop(4, 14))
        val host = BuildConfig.BASE_URL.removePrefix("https://").removePrefix("http://").trimEnd('/')
        addView(txt("Backspace Android v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · $host", 11f, C_MUTED).apply { gravity = Gravity.CENTER }, lpTop(2, 8))
    }
    private fun buildAccountView() = LinearLayout(act).apply {
        orientation = VERTICAL; addView(homeNotice, lpTop(0, 10)); addView(txt("프로필 및 상태", 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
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
    }
    private fun buildPrivacyView() = card().apply {
        addView(toggleRow("다른 사람이 내 프로필을 찾을 수 있도록 허용", "켜면 '사용자 찾기'에 내 프로필이 표시돼요.", discoverSwitch))
        addView(View(act).apply { setBackgroundColor(C_BORDER) }, LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(12); bottomMargin = dp(12) })
        addView(toggleRow("활동 상태 공유", "현재 활동 상태를 다른 사람에게 표시해요.", activitySwitch))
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

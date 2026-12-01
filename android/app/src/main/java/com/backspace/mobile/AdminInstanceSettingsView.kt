package com.backspace.mobile

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.net.BackspaceApi
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

internal class AdminInstanceSettingsView(private val act: AppCompatActivity) : LinearLayout(act) {
    private var token: String? = null
    private var settings: InstanceAdminSettings? = null
    private var syncing = false
    private var busy = false
    private var reqId = 0

    private val statusText = txt("", 12f, C_MUTED).apply { visibility = GONE }
    private val instanceNameInput = field("서버 이름 (1~32자)", 32)
    private val saveNameBtn = btn("서버 이름 저장", C_ACCENT) { saveInstanceName() }
    private val discoverySwitch = toggle { onDiscoveryToggled(it) }
    private val directorySwitch = toggle { patchToggle("directoryEnabled", it) }
    private val browseSwitch = toggle { patchToggle("directoryBrowseEnabled", it) }
    private val supportCardSwitch = toggle { patchToggle("supportCardEnabled", it) }

    private val regOpenSwitch = toggle { patchToggle("registrationOpen", it) }
    private val fedRegOpenSwitch = toggle { patchToggle("federatedRegistrationOpen", it) }

    private val relaySwitch = toggle { patchToggle("federationRelayEnabled", it) }
    private val autoPeerSwitch = toggle { patchToggle("autoAcceptPeering", it) }
    private val relayTtlInput = numberField("1~365")
    private val keyRotateInput = numberField("1~365")
    private val saveFedNumbersBtn = btn("연합 기간 저장", C_ACTIVE, C_ACCENT) { saveFederationNumbers() }

    private val storageSummary = txt("불러오는 중...", 13f, C_MUTED)
    private val maxUploadInput = numberField("MB (최소 1)")
    private val saveUploadBtn = btn("업로드 제한 저장", C_ACTIVE, C_ACCENT) { saveMaxUpload() }

    private val updateSummary = txt("불러오는 중...", 13f, C_MUTED)
    private val checkUpdateBtn = btn("업데이트 다시 확인", C_SURF) { refreshUpdates(force = true) }

    private val telemetrySwitch = toggle { toggleTelemetry(it) }
    private val telemetryNote = txt("", 12f, C_MUTED)

    init {
        orientation = VERTICAL
        visibility = GONE
        addView(statusText, lp(0, 8))

        addView(sectionTitle("일반"), lp(2, 6))
        addView(card().apply {
            addView(txt("서버 이름", 12f, C_MUTED, true))
            addView(instanceNameInput, lp(6, 8))
            addView(saveNameBtn, lp(0, 12))
            addView(divider(), lp(0, 12))
            addView(toggleRow("공간 탐색 허용", "이 서버의 공개 공간을 탐색할 수 있어요.", discoverySwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow("디렉터리 등록", "공간 탐색이 켜져 있을 때만 활성화할 수 있어요.", directorySwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow("디렉터리 둘러보기", "디렉터리에서 외부 공간을 찾아볼 수 있어요.", browseSwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow("지원 카드 표시", "웹 클라이언트에서 지원 카드를 표시해요.", supportCardSwitch))
        }, lp(0, 14))

        addView(sectionTitle("가입"), lp(2, 6))
        addView(card().apply {
            addView(toggleRow("신규 가입 허용", "새 계정이 이 서버에 직접 가입할 수 있어요.", regOpenSwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow("연합 가입 허용", "다른 서버의 계정이 연합으로 참가할 수 있어요.", fedRegOpenSwitch))
        }, lp(0, 14))

        addView(sectionTitle("연합"), lp(2, 6))
        addView(card().apply {
            addView(toggleRow("연합 릴레이 허용", "피어 서버와 이벤트를 중계해요.", relaySwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow("피어링 자동 수락", "새 피어링 요청을 자동으로 승인해요.", autoPeerSwitch))
            addView(divider(), lp(10, 10))
            addView(txt("릴레이 보관 기간 (일, 1~365)", 12f, C_MUTED, true))
            addView(relayTtlInput, lp(6, 10))
            addView(txt("키 자동 순환 주기 (일, 1~365)", 12f, C_MUTED, true))
            addView(keyRotateInput, lp(6, 10))
            addView(saveFedNumbersBtn, lp(0, 0))
        }, lp(0, 14))

        addView(sectionTitle("저장 공간"), lp(2, 6))
        addView(card().apply {
            addView(storageSummary)
            addView(divider(), lp(10, 10))
            addView(txt("최대 업로드 용량 (MB)", 12f, C_MUTED, true))
            addView(maxUploadInput, lp(6, 8))
            addView(saveUploadBtn, lp(0, 0))
        }, lp(0, 14))

        addView(sectionTitle("업데이트"), lp(2, 6))
        addView(card().apply {
            addView(updateSummary)
            addView(checkUpdateBtn, lp(10, 0))
        }, lp(0, 14))

        addView(sectionTitle("사용 통계"), lp(2, 6))
        addView(card().apply {
            addView(toggleRow("익명 사용 통계 전송", "운영 중인 인스턴스의 익명 집계 핑을 전송해요.", telemetrySwitch))
            addView(telemetryNote, lp(6, 0))
        }, lp(0, 14))
    }

    fun reset() {
        reqId++; token = null; settings = null; busy = false
        statusText.visibility = GONE
    }

    fun load(authToken: String) {
        token = authToken; val req = ++reqId; busy = false
        showStatus("서버 관리 설정을 불러오는 중...", isError = false)
        syncEnabled()
        act.lifecycleScope.launch {
            val sRes = runCatching { BackspaceApi.getInstanceAdminSettings(authToken) }
            val stRes = runCatching { BackspaceApi.getAdminStorageStats(authToken) }
            val upRes = runCatching { BackspaceApi.getAdminUpdateStatus(authToken, refresh = false) }
            val telRes = runCatching { BackspaceApi.getAdminTelemetry(authToken) }
            if (req != reqId || token != authToken) return@launch
            sRes.onSuccess { statusText.visibility = GONE; bindSettings(it) }
                .onFailure { showStatus(it.message ?: "서버 설정을 불러오지 못했습니다.", isError = true) }
            stRes.onSuccess { bindStorage(it) }
                .onFailure { storageSummary.text = it.message ?: "저장 공간 통계를 불러오지 못했습니다." }
            upRes.onSuccess { bindUpdate(it) }
                .onFailure { updateSummary.text = it.message ?: "업데이트 상태를 확인하지 못했습니다." }
            telRes.onSuccess { bindTelemetry(it) }
                .onFailure { telemetryNote.text = it.message ?: "사용 통계 상태를 불러오지 못했습니다." }
            syncEnabled()
        }
    }

    private fun bindSettings(s: InstanceAdminSettings) {
        settings = s; syncing = true
        instanceNameInput.setText(s.instanceName)
        discoverySwitch.isChecked = s.discoveryEnabled
        directorySwitch.isChecked = s.directoryEnabled
        browseSwitch.isChecked = s.directoryBrowseEnabled
        supportCardSwitch.isChecked = s.supportCardEnabled
        regOpenSwitch.isChecked = s.registrationOpen
        fedRegOpenSwitch.isChecked = s.federatedRegistrationOpen
        relaySwitch.isChecked = s.federationRelayEnabled
        autoPeerSwitch.isChecked = s.autoAcceptPeering
        relayTtlInput.setText(s.federationRelayTtlDays.toString())
        keyRotateInput.setText(s.defaultAutoRotateIntervalDays.toString())
        maxUploadInput.setText(s.maxUploadSizeMb.toString())
        syncing = false; syncEnabled()
    }

    private fun bindStorage(s: AdminStorageStats) {
        storageSummary.text = "전체 파일 ${s.totalFiles}개 (${formatBytes(s.totalSize)})\n고아 파일 ${s.orphanedFiles}개 (${formatBytes(s.orphanedSize)}) · 미연결 ${s.unlinkedAttachments} · 잔여 ${s.danglingAttachments} · 중단 업로드 ${s.staleTusSessions}"
    }

    private fun bindUpdate(u: AdminUpdateStatus) {
        val stateLabel = when (u.state) {
            "up-to-date" -> "최신 버전입니다"
            "update-available" -> "업데이트 가능 (${u.latestVersion ?: "?"})"
            else -> if (!u.checkEnabled) "업데이트 확인 비활성화됨" else "상태 확인 불가"
        }
        val commit = u.currentCommit?.take(7)?.let { " ($it)" }.orEmpty()
        updateSummary.text = "현재 서버: v${u.currentVersion.ifBlank { "?" }}$commit\n$stateLabel"
    }

    private fun bindTelemetry(t: AdminTelemetryStatus) {
        syncing = true; telemetrySwitch.isChecked = t.enabled; syncing = false
        telemetryNote.text = if (t.enabled) "활성화됨${t.lastDay?.let { " · 마지막 보고: $it" }.orEmpty()}" else "비활성화됨"
    }

    private fun onDiscoveryToggled(enabled: Boolean) {
        val payload = JSONObject().put("discoveryEnabled", enabled)
        if (!enabled) payload.put("directoryEnabled", false)
        patchSettings(payload)
    }
    private fun patchToggle(key: String, enabled: Boolean) = patchSettings(JSONObject().put(key, enabled))

    private fun saveInstanceName() {
        val name = instanceNameInput.text.toString().trim()
        if (name.length !in 1..32) { showStatus("서버 이름은 1~32자여야 합니다.", isError = true); return }
        patchSettings(JSONObject().put("instanceName", name))
    }
    private fun saveFederationNumbers() {
        val ttl = relayTtlInput.text.toString().trim().toIntOrNull()
        val rot = keyRotateInput.text.toString().trim().toIntOrNull()
        if (ttl == null || ttl !in 1..365 || rot == null || rot !in 1..365) { showStatus("기간 값은 1~365 사이의 정수여야 합니다.", isError = true); return }
        patchSettings(JSONObject().put("federationRelayTtlDays", ttl).put("defaultAutoRotateIntervalDays", rot))
    }
    private fun saveMaxUpload() {
        val mb = maxUploadInput.text.toString().trim().toIntOrNull()
        if (mb == null || mb < 1) { showStatus("최대 업로드 용량은 1MB 이상이어야 합니다.", isError = true); return }
        patchSettings(JSONObject().put("maxUploadSizeMb", mb))
    }

    private fun patchSettings(payload: JSONObject) {
        val auth = token ?: return; val prev = settings; busy = true; syncEnabled(); val req = ++reqId
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.updateInstanceAdminSettings(auth, payload) }
            if (req != reqId || token != auth) return@launch
            busy = false
            res.onSuccess { statusText.visibility = GONE; bindSettings(it); Toast.makeText(act, "서버 설정을 저장했습니다.", Toast.LENGTH_SHORT).show() }
                .onFailure { err -> prev?.let(::bindSettings); showStatus(err.message ?: "서버 설정을 저장하지 못했습니다.", isError = true) }
            syncEnabled()
        }
    }

    private fun refreshUpdates(force: Boolean) {
        val auth = token ?: return; val req = ++reqId; checkUpdateBtn.isEnabled = false
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.getAdminUpdateStatus(auth, refresh = force) }
            if (req != reqId || token != auth) return@launch
            checkUpdateBtn.isEnabled = true
            res.onSuccess { bindUpdate(it) }.onFailure { showStatus(it.message ?: "업데이트 확인에 실패했습니다.", isError = true) }
        }
    }

    private fun toggleTelemetry(enabled: Boolean) {
        val auth = token ?: return; busy = true; syncEnabled(); val req = ++reqId
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.setAdminTelemetry(auth, enabled) }
            if (req != reqId || token != auth) return@launch
            busy = false
            res.onSuccess { bindTelemetry(it) }.onFailure { err ->
                syncing = true; telemetrySwitch.isChecked = !enabled; syncing = false
                showStatus(err.message ?: "사용 통계 설정을 저장하지 못했습니다.", isError = true)
            }
            syncEnabled()
        }
    }

    private fun syncEnabled() {
        val ready = settings != null && !busy
        listOf(instanceNameInput, saveNameBtn, discoverySwitch, browseSwitch, supportCardSwitch, regOpenSwitch, fedRegOpenSwitch, relaySwitch, autoPeerSwitch, relayTtlInput, keyRotateInput, saveFedNumbersBtn, maxUploadInput, saveUploadBtn, telemetrySwitch)
            .forEach { it.isEnabled = ready }
        directorySwitch.isEnabled = ready && settings?.discoveryEnabled == true
    }
    private fun showStatus(msg: String, isError: Boolean) { statusText.text = msg; statusText.setTextColor(if (isError) C_ERR else C_MUTED); statusText.visibility = VISIBLE }
    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
    private fun sectionTitle(s: String) = txt(s, 12f, C_MUTED, true)
    private fun toggle(onChange: (Boolean) -> Unit) = SwitchCompat(act).apply {
        val s = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(s, intArrayOf(C_SOFT, C_MUTED)); trackTintList = ColorStateList(s, intArrayOf(C_ACCENT, C_BORDER))
        setOnCheckedChangeListener { _, checked -> if (!syncing) onChange(checked) }
    }
    private fun toggleRow(title: String, desc: String, sw: SwitchCompat) = LinearLayout(act).apply {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(LinearLayout(act).apply { orientation = VERTICAL; addView(txt(title, 14f, C_TEXT, true)); addView(txt(desc, 12f, C_MUTED), lp(2, 0)) }, LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        addView(sw, LayoutParams(-2, -2))
    }
    private fun card() = LinearLayout(act).apply { orientation = VERTICAL; background = box(C_SURF, 16, C_BORDER); setPadding(dp(14), dp(14), dp(14), dp(14)) }
    private fun field(hintText: String, maxLen: Int) = EditText(act).apply {
        hint = hintText; setTextColor(C_TEXT); setHintTextColor(C_MUTED); textSize = 14f; isSingleLine = true
        background = box(C_CARD, 10, C_BORDER); setPadding(dp(12), dp(10), dp(12), dp(10)); filters = arrayOf(InputFilter.LengthFilter(maxLen))
    }
    private fun numberField(hintText: String) = field(hintText, 6).apply { inputType = InputType.TYPE_CLASS_NUMBER }
    private fun btn(label: String, fill: Int, stroke: Int = 0, click: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; minHeight = dp(44); setTextColor(C_TEXT); background = box(fill, 12, stroke); setPadding(dp(12), dp(8), dp(12), dp(8)); setOnClickListener { click() }
    }
    private fun divider() = View(act).apply { setBackgroundColor(C_BORDER); layoutParams = LayoutParams(-1, dp(1).coerceAtLeast(1)) }
    private fun txt(s: String, sp: Float, c: Int, bold: Boolean = false) = TextView(act).apply { text = s; textSize = sp; setTextColor(c); if (bold) setTypeface(null, Typeface.BOLD) }
    private fun box(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke) }
    private fun lp(top: Int, bottom: Int) = LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private companion object {
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt(); val C_ERR = 0xFFFDA4AF.toInt()
    }
}

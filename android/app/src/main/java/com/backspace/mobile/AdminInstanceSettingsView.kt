package com.backspace.mobile

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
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
    private enum class Tab(val labelRes: Int) {
        GENERAL(R.string.admin_section_general),
        REGISTRATION(R.string.admin_section_registration),
        FEDERATION(R.string.admin_section_federation),
        STREAMING(R.string.admin_section_streaming),
        STORAGE(R.string.admin_section_storage),
        USERS(R.string.admin_section_users),
        UPDATES(R.string.admin_section_updates),
        TELEMETRY(R.string.admin_section_telemetry),
    }

    private var token: String? = null
    private var currentUserId: String = ""
    private var settings: InstanceAdminSettings? = null
    private var activeTab: Tab = Tab.GENERAL
    private var syncing = false
    private var busy = false
    private var reqId = 0

    private val tabPills = LinkedHashMap<Tab, TextView>()
    private val tabPanels = LinkedHashMap<Tab, View>()

    private val statusText = txt("", 12f, C_MUTED).apply { visibility = GONE }
    private val instanceNameInput = field(act.getString(R.string.admin_instance_name_hint), 32)
    private val saveNameBtn = btn(act.getString(R.string.admin_save_name), C_ACCENT) { saveInstanceName() }
    private val discoverySwitch = toggle { onDiscoveryToggled(it) }
    private val directorySwitch = toggle { patchToggle("directoryEnabled", it) }
    private val browseSwitch = toggle { patchToggle("directoryBrowseEnabled", it) }
    private val supportCardSwitch = toggle { patchToggle("supportCardEnabled", it) }

    private val regOpenSwitch = toggle { patchToggle("registrationOpen", it) }
    private val fedRegOpenSwitch = toggle { patchToggle("federatedRegistrationOpen", it) }

    private val relaySwitch = toggle { patchToggle("federationRelayEnabled", it) }
    private val autoPeerSwitch = toggle { patchToggle("autoAcceptPeering", it) }
    private val relayTtlInput = numberField(act.getString(R.string.admin_days_hint))
    private val keyRotateInput = numberField(act.getString(R.string.admin_days_hint))
    private val saveFedNumbersBtn = btn(act.getString(R.string.admin_save_fed_numbers), C_ACTIVE, C_ACCENT) { saveFederationNumbers() }

    private val streamingView = AdminStreamingView(act)

    private val storageSummary = txt(act.getString(R.string.common_loading), 13f, C_MUTED)
    private val maxUploadInput = numberField(act.getString(R.string.admin_max_upload_hint))
    private val saveUploadBtn = btn(act.getString(R.string.admin_save_upload), C_ACTIVE, C_ACCENT) { saveMaxUpload() }

    private val usersView = AdminUsersView(act)

    private val updateSummary = txt(act.getString(R.string.common_loading), 13f, C_MUTED)
    private val checkUpdateBtn = btn(act.getString(R.string.admin_check_updates), C_SURF) { refreshUpdates(force = true) }

    private val telemetrySwitch = toggle { toggleTelemetry(it) }
    private val telemetryNote = txt("", 12f, C_MUTED)

    init {
        orientation = VERTICAL
        visibility = GONE

        val tabBarRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        Tab.values().forEachIndexed { idx, tab ->
            val label = act.getString(tab.labelRes)
            val pill = txt(label, 12.5f, C_TEXT, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(38)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectTab(tab) }
            }
            tabPills[tab] = pill
            tabBarRow.addView(pill, LayoutParams(-2, -2).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
        val tabBarScroll = HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabBarRow, ViewGroup.LayoutParams(-2, -2))
        }
        addView(tabBarScroll, lp(0, 12))
        addView(statusText, lp(0, 8))

        val generalPanel = card().apply {
            addView(txt(act.getString(R.string.admin_instance_name_label), 12f, C_MUTED, true))
            addView(instanceNameInput, lp(6, 8))
            addView(saveNameBtn, lp(0, 12))
            addView(divider(), lp(0, 12))
            addView(toggleRow(act.getString(R.string.admin_discovery_title), act.getString(R.string.admin_discovery_desc), discoverySwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow(act.getString(R.string.admin_directory_title), act.getString(R.string.admin_directory_desc), directorySwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow(act.getString(R.string.admin_browse_title), act.getString(R.string.admin_browse_desc), browseSwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow(act.getString(R.string.admin_support_card_title), act.getString(R.string.admin_support_card_desc), supportCardSwitch))
        }

        val registrationPanel = card().apply {
            addView(toggleRow(act.getString(R.string.admin_reg_open_title), act.getString(R.string.admin_reg_open_desc), regOpenSwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow(act.getString(R.string.admin_fed_reg_open_title), act.getString(R.string.admin_fed_reg_open_desc), fedRegOpenSwitch))
        }

        val federationPanel = card().apply {
            addView(toggleRow(act.getString(R.string.admin_relay_title), act.getString(R.string.admin_relay_desc), relaySwitch))
            addView(divider(), lp(10, 10))
            addView(toggleRow(act.getString(R.string.admin_auto_peer_title), act.getString(R.string.admin_auto_peer_desc), autoPeerSwitch))
            addView(divider(), lp(10, 10))
            addView(txt(act.getString(R.string.admin_relay_ttl_label), 12f, C_MUTED, true))
            addView(relayTtlInput, lp(6, 10))
            addView(txt(act.getString(R.string.admin_key_rotate_label), 12f, C_MUTED, true))
            addView(keyRotateInput, lp(6, 10))
            addView(saveFedNumbersBtn, lp(0, 0))
        }

        val storagePanel = card().apply {
            addView(storageSummary)
            addView(divider(), lp(10, 10))
            addView(txt(act.getString(R.string.admin_max_upload_label), 12f, C_MUTED, true))
            addView(maxUploadInput, lp(6, 8))
            addView(saveUploadBtn, lp(0, 0))
        }

        val updatesPanel = card().apply {
            addView(updateSummary)
            addView(checkUpdateBtn, lp(10, 0))
        }

        val telemetryPanel = card().apply {
            addView(toggleRow(act.getString(R.string.admin_telemetry_title), act.getString(R.string.admin_telemetry_desc), telemetrySwitch))
            addView(telemetryNote, lp(6, 0))
        }

        tabPanels[Tab.GENERAL] = generalPanel
        tabPanels[Tab.REGISTRATION] = registrationPanel
        tabPanels[Tab.FEDERATION] = federationPanel
        tabPanels[Tab.STREAMING] = streamingView
        tabPanels[Tab.STORAGE] = storagePanel
        tabPanels[Tab.USERS] = usersView
        tabPanels[Tab.UPDATES] = updatesPanel
        tabPanels[Tab.TELEMETRY] = telemetryPanel

        tabPanels.values.forEach { panel ->
            addView(panel, lp(0, 14))
        }
        renderTabs()
    }

    fun reset() {
        reqId++
        token = null
        currentUserId = ""
        settings = null
        busy = false
        activeTab = Tab.GENERAL
        statusText.visibility = GONE
        streamingView.reset()
        usersView.reset()
        renderTabs()
    }

    fun load(authToken: String, selfUserId: String = "") {
        token = authToken
        currentUserId = selfUserId
        val req = ++reqId
        busy = false
        showStatus(act.getString(R.string.admin_loading), isError = false)
        syncEnabled()
        renderTabs()
        when (activeTab) {
            Tab.STREAMING -> streamingView.load(authToken, force = true)
            Tab.USERS -> usersView.load(authToken, currentUserId, force = true)
            else -> Unit
        }
        act.lifecycleScope.launch {
            val sRes = runCatching { BackspaceApi.getInstanceAdminSettings(authToken) }
            val stRes = runCatching { BackspaceApi.getAdminStorageStats(authToken) }
            val upRes = runCatching { BackspaceApi.getAdminUpdateStatus(authToken, refresh = false) }
            val telRes = runCatching { BackspaceApi.getAdminTelemetry(authToken) }
            if (req != reqId || token != authToken) return@launch
            sRes.onSuccess { statusText.visibility = GONE; bindSettings(it) }
                .onFailure { showStatus(it.message ?: act.getString(R.string.admin_load_settings_failed), isError = true) }
            stRes.onSuccess { bindStorage(it) }
                .onFailure { storageSummary.text = it.message ?: act.getString(R.string.admin_load_storage_failed) }
            upRes.onSuccess { bindUpdate(it) }
                .onFailure { updateSummary.text = it.message ?: act.getString(R.string.admin_load_updates_failed) }
            telRes.onSuccess { bindTelemetry(it) }
                .onFailure { telemetryNote.text = it.message ?: act.getString(R.string.admin_load_telemetry_failed) }
            syncEnabled()
        }
    }

    private fun selectTab(tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        renderTabs()
        val auth = token ?: return
        when (tab) {
            Tab.STREAMING -> streamingView.load(auth)
            Tab.USERS -> usersView.load(auth, currentUserId)
            else -> Unit
        }
    }

    private fun renderTabs() {
        tabPills.forEach { (tab, pill) ->
            val on = tab == activeTab
            val label = act.getString(tab.labelRes)
            pill.isSelected = on
            pill.contentDescription = if (on) act.getString(R.string.common_selected_a11y, label) else label
            pill.background = box(if (on) C_ACTIVE else C_SURF, 12, if (on) C_SOFT else C_BORDER)
            pill.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        tabPanels.forEach { (tab, panel) ->
            panel.visibility = if (tab == activeTab) VISIBLE else GONE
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
        storageSummary.text = act.getString(
            R.string.admin_storage_summary,
            s.totalFiles,
            formatBytes(s.totalSize),
            s.orphanedFiles,
            formatBytes(s.orphanedSize),
            s.unlinkedAttachments,
            s.danglingAttachments,
            s.staleTusSessions,
        )
    }

    private fun bindUpdate(u: AdminUpdateStatus) {
        val stateLabel = when (u.state) {
            "up-to-date" -> act.getString(R.string.admin_update_up_to_date)
            "update-available" -> act.getString(R.string.admin_update_available, u.latestVersion ?: "?")
            else -> if (!u.checkEnabled) act.getString(R.string.admin_update_disabled) else act.getString(R.string.admin_update_unknown)
        }
        val commit = u.currentCommit?.take(7)?.let { " ($it)" }.orEmpty()
        updateSummary.text = act.getString(R.string.admin_update_summary, u.currentVersion.ifBlank { "?" }, commit, stateLabel)
    }

    private fun bindTelemetry(t: AdminTelemetryStatus) {
        syncing = true; telemetrySwitch.isChecked = t.enabled; syncing = false
        telemetryNote.text = if (t.enabled) {
            val suffix = t.lastDay?.let { act.getString(R.string.admin_telemetry_last_day, it) }.orEmpty()
            act.getString(R.string.admin_telemetry_enabled, suffix)
        } else {
            act.getString(R.string.admin_telemetry_disabled)
        }
    }

    private fun onDiscoveryToggled(enabled: Boolean) {
        val payload = JSONObject().put("discoveryEnabled", enabled)
        if (!enabled) payload.put("directoryEnabled", false)
        patchSettings(payload)
    }
    private fun patchToggle(key: String, enabled: Boolean) = patchSettings(JSONObject().put(key, enabled))

    private fun saveInstanceName() {
        val name = instanceNameInput.text.toString().trim()
        if (name.length !in 1..32) { showStatus(act.getString(R.string.admin_name_length_error), isError = true); return }
        patchSettings(JSONObject().put("instanceName", name))
    }
    private fun saveFederationNumbers() {
        val ttl = relayTtlInput.text.toString().trim().toIntOrNull()
        val rot = keyRotateInput.text.toString().trim().toIntOrNull()
        if (ttl == null || ttl !in 1..365 || rot == null || rot !in 1..365) { showStatus(act.getString(R.string.admin_days_range_error), isError = true); return }
        patchSettings(JSONObject().put("federationRelayTtlDays", ttl).put("defaultAutoRotateIntervalDays", rot))
    }
    private fun saveMaxUpload() {
        val mb = maxUploadInput.text.toString().trim().toIntOrNull()
        if (mb == null || mb < 1) { showStatus(act.getString(R.string.admin_upload_min_error), isError = true); return }
        patchSettings(JSONObject().put("maxUploadSizeMb", mb))
    }

    private fun patchSettings(payload: JSONObject) {
        val auth = token ?: return; val prev = settings; busy = true; syncEnabled(); val req = ++reqId
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.updateInstanceAdminSettings(auth, payload) }
            if (req != reqId || token != auth) return@launch
            busy = false
            res.onSuccess { statusText.visibility = GONE; bindSettings(it); Toast.makeText(act, act.getString(R.string.admin_settings_saved), Toast.LENGTH_SHORT).show() }
                .onFailure { err -> prev?.let(::bindSettings); showStatus(err.message ?: act.getString(R.string.admin_settings_save_failed), isError = true) }
            syncEnabled()
        }
    }

    private fun refreshUpdates(force: Boolean) {
        val auth = token ?: return; val req = ++reqId; checkUpdateBtn.isEnabled = false
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.getAdminUpdateStatus(auth, refresh = force) }
            if (req != reqId || token != auth) return@launch
            checkUpdateBtn.isEnabled = true
            res.onSuccess { bindUpdate(it) }.onFailure { showStatus(it.message ?: act.getString(R.string.admin_update_check_failed), isError = true) }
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
                showStatus(err.message ?: act.getString(R.string.admin_telemetry_save_failed), isError = true)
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

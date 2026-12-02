package com.backspace.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.net.BackspaceApi
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date

internal class AdminUsersView(private val act: AppCompatActivity) : LinearLayout(act) {
    private var token: String? = null
    private var currentUserId: String = ""
    private var reqId = 0
    private var instReqId = 0
    private var syncing = false

    private var query = ""
    private var roleFilter = ""
    private var sortOrder = "newest"
    private var instanceFilter = ""
    private var showDeleted = false
    private var currentPage = 1
    private var totalUsers = 0
    private var users: List<AdminUser> = emptyList()
    private var remoteInstances: List<String> = emptyList()
    private val busyUserIds = HashSet<String>()

    private val rolePills = LinkedHashMap<String, TextView>()
    private val sortPills = LinkedHashMap<String, TextView>()

    private val searchInput = EditText(act).apply {
        hint = act.getString(R.string.admin_users_search_hint)
        setTextColor(C_TEXT)
        setHintTextColor(C_MUTED)
        textSize = 14f
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        background = box(C_CARD, 10, C_BORDER)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                applySearch()
                true
            } else {
                false
            }
        }
    }
    private val searchBtn = btn(act.getString(R.string.admin_users_search_btn), C_ACCENT) { applySearch() }
    private val instanceFilterBtn = btn("", C_CARD, C_BORDER) { openInstancePicker() }
    private val showDeletedSwitch = toggle { checked ->
        showDeleted = checked
        currentPage = 1
        renderFilterState()
        fetchUsers()
    }
    private val clearFiltersBtn = btn(act.getString(R.string.admin_users_clear_filters), C_CARD, C_BORDER) {
        clearFilters()
    }.apply { visibility = GONE }

    private val tempPwTitle = txt("", 12.5f, C_SOFT, true)
    private val tempPwValue = txt("", 16f, Color.WHITE, true).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        background = box(C_CARD, 10, C_ACCENT)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    private val tempPwBanner = card().apply {
        background = box(C_ACTIVE, 14, C_ACCENT)
        visibility = GONE
        addView(tempPwTitle)
        addView(tempPwValue, lp(8, 10))
        val actions = LinearLayout(act).apply {
            orientation = HORIZONTAL
            addView(
                btn(act.getString(R.string.admin_users_copy), C_ACCENT) {
                    val pw = tempPwValue.text.toString()
                    if (pw.isNotBlank()) {
                        val cm = act.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("temporary_password", pw))
                        Toast.makeText(act, act.getString(R.string.admin_users_copied), Toast.LENGTH_SHORT).show()
                    }
                },
                LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) },
            )
            addView(
                btn(act.getString(R.string.common_close), C_CARD, C_BORDER) {
                    dismissTempPassword()
                },
                LayoutParams(0, -2, 1f),
            )
        }
        addView(actions)
    }

    private val statusText = txt("", 12.5f, C_MUTED).apply { visibility = GONE }
    private val retryBtn = btn(act.getString(R.string.common_retry), C_ACTIVE, C_ACCENT) { fetchUsers() }.apply {
        visibility = GONE
    }
    private val summaryRow = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val totalLabel = txt("", 12.5f, C_MUTED, true)
    private val refreshBtn = btn(act.getString(R.string.common_refresh), C_CARD, C_BORDER) { fetchUsers() }

    private val listContainer = LinearLayout(act).apply { orientation = VERTICAL }

    private val prevBtn = btn(act.getString(R.string.admin_users_prev), C_CARD, C_BORDER) {
        if (currentPage > 1) {
            currentPage--
            fetchUsers()
        }
    }
    private val pageLabel = txt("", 12.5f, C_MUTED, true).apply { gravity = Gravity.CENTER }
    private val nextBtn = btn(act.getString(R.string.admin_users_next), C_CARD, C_BORDER) {
        if (currentPage < totalPages()) {
            currentPage++
            fetchUsers()
        }
    }
    private val paginationRow = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        addView(prevBtn, LayoutParams(-2, -2))
        addView(pageLabel, LayoutParams(0, -2, 1f))
        addView(nextBtn, LayoutParams(-2, -2))
    }

    init {
        orientation = VERTICAL

        addView(tempPwBanner, lp(0, 12))

        addView(card().apply {
            val searchRow = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(searchInput, LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
                addView(searchBtn, LayoutParams(-2, -2))
            }
            addView(searchRow, lp(0, 10))

            addView(txt(act.getString(R.string.admin_users_filter_role), 12f, C_MUTED, true), lp(0, 6))
            val roleRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            ROLE_OPTIONS.forEachIndexed { idx, (key, labelRes) ->
                val pill = txt(act.getString(labelRes), 12f, C_TEXT, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(38)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (roleFilter != key) {
                            roleFilter = key
                            currentPage = 1
                            renderFilterState()
                            fetchUsers()
                        }
                    }
                }
                rolePills[key] = pill
                roleRow.addView(pill, LayoutParams(0, -2, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                })
            }
            addView(roleRow, lp(0, 10))

            addView(txt(act.getString(R.string.admin_users_filter_sort), 12f, C_MUTED, true), lp(0, 6))
            val sortRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            SORT_OPTIONS.forEachIndexed { idx, (key, labelRes) ->
                val pill = txt(act.getString(labelRes), 11.5f, C_TEXT, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(36)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (sortOrder != key) {
                            sortOrder = key
                            currentPage = 1
                            renderFilterState()
                            fetchUsers()
                        }
                    }
                }
                sortPills[key] = pill
                sortRow.addView(pill, LayoutParams(0, -2, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                })
            }
            addView(sortRow, lp(0, 10))

            addView(instanceFilterBtn, lp(0, 10))
            addView(
                toggleRow(
                    act.getString(R.string.admin_users_show_deleted_title),
                    act.getString(R.string.admin_users_show_deleted_desc),
                    showDeletedSwitch,
                ),
            )
            addView(clearFiltersBtn, lp(10, 0))
        }, lp(0, 10))

        summaryRow.addView(totalLabel, LayoutParams(0, -2, 1f))
        summaryRow.addView(refreshBtn, LayoutParams(-2, -2))
        addView(summaryRow, lp(0, 8))

        addView(statusText, lp(0, 6))
        addView(retryBtn, lp(0, 10))
        addView(listContainer, lp(0, 8))
        addView(paginationRow, lp(4, 14))

        renderFilterState()
    }

    fun reset() {
        reqId++
        instReqId++
        token = null
        currentUserId = ""
        query = ""
        roleFilter = ""
        sortOrder = "newest"
        instanceFilter = ""
        showDeleted = false
        currentPage = 1
        totalUsers = 0
        users = emptyList()
        remoteInstances = emptyList()
        busyUserIds.clear()
        syncing = true
        searchInput.setText("")
        showDeletedSwitch.isChecked = false
        syncing = false
        dismissTempPassword()
        listContainer.removeAllViews()
        statusText.visibility = GONE
        retryBtn.visibility = GONE
        paginationRow.visibility = GONE
        totalLabel.text = ""
        renderFilterState()
    }

    fun load(authToken: String, selfUserId: String, force: Boolean = false) {
        val changed = token != authToken || currentUserId != selfUserId
        token = authToken
        currentUserId = selfUserId
        if (!force && !changed && users.isNotEmpty()) return
        loadInstances(authToken)
        fetchUsers()
    }

    private fun loadInstances(authToken: String) {
        val req = ++instReqId
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.getAdminUserInstances(authToken) }
            if (req != instReqId || token != authToken) return@launch
            res.onSuccess { list ->
                remoteInstances = list
                renderFilterState()
            }
        }
    }

    private fun applySearch() {
        query = searchInput.text.toString().trim()
        currentPage = 1
        renderFilterState()
        fetchUsers()
    }

    private fun clearFilters() {
        syncing = true
        query = ""
        roleFilter = ""
        sortOrder = "newest"
        instanceFilter = ""
        showDeleted = false
        currentPage = 1
        searchInput.setText("")
        showDeletedSwitch.isChecked = false
        syncing = false
        renderFilterState()
        fetchUsers()
    }

    private fun openInstancePicker() {
        val options = mutableListOf(
            "" to act.getString(R.string.admin_users_instance_all),
            "local" to act.getString(R.string.admin_users_instance_local),
        )
        remoteInstances.forEach { domain -> options.add(domain to domain) }
        val labels = options.map { it.second }.toTypedArray()
        val checkedIdx = options.indexOfFirst { it.first == instanceFilter }.coerceAtLeast(0)
        AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.admin_users_instance_picker_title))
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = options.getOrNull(which)?.first.orEmpty()
                dialog.dismiss()
                if (instanceFilter != chosen) {
                    instanceFilter = chosen
                    currentPage = 1
                    renderFilterState()
                    fetchUsers()
                }
            }
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .show()
    }

    private fun renderFilterState() {
        rolePills.forEach { (key, pill) ->
            val on = key == roleFilter
            pill.isSelected = on
            pill.background = box(if (on) C_ACTIVE else C_CARD, 9, if (on) C_SOFT else C_BORDER)
            pill.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        sortPills.forEach { (key, pill) ->
            val on = key == sortOrder
            pill.isSelected = on
            pill.background = box(if (on) C_ACTIVE else C_CARD, 9, if (on) C_SOFT else C_BORDER)
            pill.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        val instLabel = when (instanceFilter) {
            "" -> act.getString(R.string.admin_users_instance_all)
            "local" -> act.getString(R.string.admin_users_instance_local)
            else -> instanceFilter
        }
        instanceFilterBtn.text = act.getString(R.string.admin_users_filter_instance, instLabel)
        val hasFilters = query.isNotBlank() || roleFilter.isNotBlank() || instanceFilter.isNotBlank() || showDeleted || sortOrder != "newest"
        clearFiltersBtn.visibility = if (hasFilters) VISIBLE else GONE
    }

    private fun fetchUsers() {
        val auth = token ?: return
        val req = ++reqId
        statusText.text = act.getString(R.string.admin_users_loading)
        statusText.setTextColor(C_MUTED)
        statusText.visibility = VISIBLE
        retryBtn.visibility = GONE
        act.lifecycleScope.launch {
            val res = runCatching {
                BackspaceApi.getAdminUsers(
                    token = auth,
                    query = query,
                    page = currentPage,
                    pageSize = PAGE_SIZE,
                    showDeleted = showDeleted,
                    homeInstance = instanceFilter,
                    role = roleFilter,
                    sort = sortOrder,
                )
            }
            if (req != reqId || token != auth) return@launch
            res.onSuccess { resp ->
                users = resp.users
                totalUsers = resp.total
                currentPage = resp.page
                statusText.visibility = GONE
                retryBtn.visibility = GONE
                renderUsers()
            }.onFailure { err ->
                statusText.text = err.message ?: act.getString(R.string.admin_users_load_failed)
                statusText.setTextColor(C_ERR)
                statusText.visibility = VISIBLE
                retryBtn.visibility = VISIBLE
            }
        }
    }

    private fun renderUsers() {
        totalLabel.text = act.getString(R.string.admin_users_total, totalUsers)
        listContainer.removeAllViews()
        if (users.isEmpty()) {
            listContainer.addView(
                card().apply {
                    addView(txt(act.getString(R.string.admin_users_empty), 13f, C_MUTED))
                },
                lp(0, 8),
            )
        } else {
            val dateFmt = SimpleDateFormat(act.getString(R.string.chat_date_format), AppSettingsStore.currentLocale(act))
            users.forEach { user ->
                listContainer.addView(buildUserCard(user, dateFmt), lp(0, 10))
            }
        }

        val pages = totalPages()
        if (pages > 1) {
            paginationRow.visibility = VISIBLE
            pageLabel.text = act.getString(R.string.admin_users_page, currentPage, pages)
            prevBtn.isEnabled = currentPage > 1
            prevBtn.alpha = if (prevBtn.isEnabled) 1f else 0.45f
            nextBtn.isEnabled = currentPage < pages
            nextBtn.alpha = if (nextBtn.isEnabled) 1f else 0.45f
        } else {
            paginationRow.visibility = GONE
        }
    }

    private fun buildUserCard(user: AdminUser, dateFmt: SimpleDateFormat): View {
        val isSelf = currentUserId.isNotBlank() && user.id == currentUserId
        val isFederated = !user.homeInstance.isNullOrBlank()
        val isBusy = user.id in busyUserIds

        val avatarInitial = txt(user.displayName.ifBlank { user.username }.trim().take(2).uppercase().ifEmpty { "?" }, 15f, C_TEXT, true).apply {
            gravity = Gravity.CENTER
        }
        val avatarImg = ImageView(act).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = GONE
        }
        val paletteEntry = AvatarPalette.resolve(id = user.id, name = user.displayName.ifBlank { user.username }, avatarColor = user.avatarColor)
        val avatarBox = FrameLayout(act).apply {
            background = AvatarPalette.avatarDrawable(paletteEntry, dp(20).toFloat())
            clipToOutline = true
            addView(avatarInitial, FrameLayout.LayoutParams(-1, -1))
            addView(avatarImg, FrameLayout.LayoutParams(-1, -1))
        }
        user.avatar?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            BackspaceApi.getCachedAvatar(path)?.let { bmp ->
                avatarImg.setImageBitmap(bmp)
                avatarImg.visibility = VISIBLE
            } ?: act.lifecycleScope.launch {
                val bmp = runCatching { BackspaceApi.loadChatAvatar(path) }.getOrNull() ?: return@launch
                avatarImg.setImageBitmap(bmp)
                avatarImg.visibility = VISIBLE
            }
        }

        val badgesRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (user.isAdmin) {
                addView(badge(act.getString(R.string.settings_admin_badge), C_ACTIVE, C_SOFT, C_ACCENT), badgeLp(0))
            }
            if (isSelf) {
                addView(badge(act.getString(R.string.common_me), C_CARD, C_SOFT, C_BORDER), badgeLp(if (childCount > 0) 6 else 0))
            }
            if (user.isDeleted) {
                addView(badge(act.getString(R.string.admin_users_badge_deleted), C_ERR_BG, C_ERR, C_ERR_BORDER), badgeLp(if (childCount > 0) 6 else 0))
            }
            if (isFederated) {
                addView(badge(act.getString(R.string.admin_users_badge_federated, user.homeInstance), C_CARD, C_MUTED, C_BORDER), badgeLp(if (childCount > 0) 6 else 0))
            }
        }

        val infoCol = LinearLayout(act).apply {
            orientation = VERTICAL
            addView(txt(user.displayName.ifBlank { user.username }, 15f, C_TEXT, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(txt("@${user.username}", 12.5f, C_MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, lp(1, 0))
            if (user.createdAt > 0L) {
                addView(txt(act.getString(R.string.admin_users_joined_on, dateFmt.format(Date(user.createdAt))), 11.5f, C_MUTED), lp(2, 0))
            }
        }

        val topRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(avatarBox, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })
            addView(infoCol, LayoutParams(0, -2, 1f))
        }

        return card().apply {
            alpha = if (user.isDeleted) 0.7f else 1f
            addView(topRow)
            if (badgesRow.childCount > 0) addView(badgesRow, lp(8, 0))

            if (!user.isDeleted) {
                val actions = LinearLayout(act).apply {
                    orientation = HORIZONTAL
                    // Promote/Demote (federated users cannot be promoted per server policy)
                    if (user.isAdmin || !isFederated) {
                        val roleLabel = act.getString(if (user.isAdmin) R.string.admin_users_demote else R.string.admin_users_promote)
                        val roleBtn = smallBtn(roleLabel, if (user.isAdmin) C_CARD else C_ACTIVE, if (user.isAdmin) C_TEXT else C_SOFT, C_BORDER) {
                            confirmRoleChange(user, makeAdmin = !user.isAdmin)
                        }.apply {
                            isEnabled = !isBusy
                            alpha = if (isEnabled) 1f else 0.5f
                        }
                        addView(roleBtn, LayoutParams(0, -2, 1f))
                    }
                    // Password reset (local accounts only; server blocks federated accounts)
                    if (!isFederated) {
                        val pwBtn = smallBtn(act.getString(R.string.admin_users_reset_pw), C_CARD, C_TEXT, C_BORDER) {
                            confirmResetPassword(user)
                        }.apply {
                            isEnabled = !isBusy
                            alpha = if (isEnabled) 1f else 0.5f
                        }
                        addView(pwBtn, LayoutParams(0, -2, 1f).apply {
                            if (childCount > 0) marginStart = dp(6)
                        })
                    }
                    // Delete account (cannot delete self)
                    if (!isSelf) {
                        val delBtn = smallBtn(act.getString(R.string.admin_users_delete), C_ERR_BG, C_ERR, C_ERR_BORDER) {
                            confirmDeleteUser(user)
                        }.apply {
                            isEnabled = !isBusy
                            alpha = if (isEnabled) 1f else 0.5f
                        }
                        addView(delBtn, LayoutParams(0, -2, 1f).apply {
                            if (childCount > 0) marginStart = dp(6)
                        })
                    }
                }
                if (actions.childCount > 0) addView(actions, lp(10, 0))
            }
        }
    }

    private fun confirmRoleChange(user: AdminUser, makeAdmin: Boolean) {
        val label = "${user.displayName} (@${user.username})"
        AlertDialog.Builder(act)
            .setTitle(act.getString(if (makeAdmin) R.string.admin_users_promote_confirm_title else R.string.admin_users_demote_confirm_title))
            .setMessage(act.getString(if (makeAdmin) R.string.admin_users_promote_confirm_msg else R.string.admin_users_demote_confirm_msg, label))
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .setPositiveButton(act.getString(if (makeAdmin) R.string.admin_users_promote else R.string.admin_users_demote)) { _, _ ->
                executeRoleChange(user, makeAdmin)
            }
            .show()
    }

    private fun executeRoleChange(user: AdminUser, makeAdmin: Boolean) {
        val auth = token ?: return
        if (!busyUserIds.add(user.id)) return
        renderUsers()
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.setAdminUserRole(auth, user.id, makeAdmin) }
            busyUserIds.remove(user.id)
            if (token != auth) return@launch
            res.onSuccess {
                Toast.makeText(act, act.getString(R.string.admin_users_role_updated), Toast.LENGTH_SHORT).show()
                fetchUsers()
            }.onFailure { err ->
                Toast.makeText(act, err.message ?: act.getString(R.string.admin_users_role_failed), Toast.LENGTH_LONG).show()
                renderUsers()
            }
        }
    }

    private fun confirmResetPassword(user: AdminUser) {
        val label = "${user.displayName} (@${user.username})"
        AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.admin_users_reset_pw_confirm_title))
            .setMessage(act.getString(R.string.admin_users_reset_pw_confirm_msg, label))
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .setPositiveButton(act.getString(R.string.admin_users_reset_pw)) { _, _ ->
                executeResetPassword(user)
            }
            .show()
    }

    private fun executeResetPassword(user: AdminUser) {
        val auth = token ?: return
        if (!busyUserIds.add(user.id)) return
        renderUsers()
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.resetAdminUserPassword(auth, user.id) }
            busyUserIds.remove(user.id)
            if (token != auth) return@launch
            res.onSuccess { tempPw ->
                tempPwTitle.text = act.getString(R.string.admin_users_temp_pw_title, "${user.displayName} (@${user.username})")
                tempPwValue.text = tempPw
                tempPwBanner.visibility = VISIBLE
                renderUsers()
            }.onFailure { err ->
                Toast.makeText(act, err.message ?: act.getString(R.string.admin_users_reset_pw_failed), Toast.LENGTH_LONG).show()
                renderUsers()
            }
        }
    }

    private fun confirmDeleteUser(user: AdminUser) {
        val label = "${user.displayName} (@${user.username})"
        AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.admin_users_delete_confirm_title))
            .setMessage(act.getString(R.string.admin_users_delete_confirm_msg, label))
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .setPositiveButton(act.getString(R.string.common_delete)) { _, _ ->
                executeDeleteUser(user)
            }
            .show()
    }

    private fun executeDeleteUser(user: AdminUser) {
        val auth = token ?: return
        if (!busyUserIds.add(user.id)) return
        renderUsers()
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.deleteAdminUser(auth, user.id) }
            busyUserIds.remove(user.id)
            if (token != auth) return@launch
            res.onSuccess {
                Toast.makeText(act, act.getString(R.string.admin_users_deleted), Toast.LENGTH_SHORT).show()
                fetchUsers()
            }.onFailure { err ->
                Toast.makeText(act, err.message ?: act.getString(R.string.admin_users_delete_failed), Toast.LENGTH_LONG).show()
                renderUsers()
            }
        }
    }

    private fun dismissTempPassword() {
        tempPwValue.text = ""
        tempPwTitle.text = ""
        tempPwBanner.visibility = GONE
    }

    private fun totalPages(): Int = ((totalUsers + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)

    private fun badge(label: String, fill: Int, fg: Int, stroke: Int) = txt(label, 11f, fg, true).apply {
        background = box(fill, 99, stroke)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun badgeLp(startMarginDp: Int) = LayoutParams(-2, -2).apply {
        if (startMarginDp > 0) marginStart = dp(startMarginDp)
    }

    private fun smallBtn(label: String, fill: Int, fg: Int, stroke: Int, click: () -> Unit) = TextView(act).apply {
        text = label
        textSize = 11.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(fg)
        gravity = Gravity.CENTER
        minHeight = dp(38)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = box(fill, 10, stroke)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        isClickable = true
        isFocusable = true
        setOnClickListener { if (isEnabled) click() }
    }

    private fun toggle(onChange: (Boolean) -> Unit) = SwitchCompat(act).apply {
        val s = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(s, intArrayOf(C_SOFT, C_MUTED))
        trackTintList = ColorStateList(s, intArrayOf(C_ACCENT, C_BORDER))
        setOnCheckedChangeListener { _, checked -> if (!syncing) onChange(checked) }
    }

    private fun toggleRow(title: String, desc: String, sw: SwitchCompat) = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            LinearLayout(act).apply {
                orientation = VERTICAL
                addView(txt(title, 13.5f, C_TEXT, true))
                addView(txt(desc, 11.5f, C_MUTED), lp(2, 0))
            },
            LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) },
        )
        addView(sw, LayoutParams(-2, -2))
    }

    private fun card() = LinearLayout(act).apply {
        orientation = VERTICAL
        background = box(C_SURF, 16, C_BORDER)
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun btn(label: String, fill: Int, stroke: Int = 0, click: () -> Unit) = Button(act).apply {
        text = label
        isAllCaps = false
        minHeight = dp(42)
        setTextColor(C_TEXT)
        background = box(fill, 12, stroke)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { click() }
    }

    private fun txt(s: String, sp: Float, c: Int, bold: Boolean = false) = TextView(act).apply {
        text = s; textSize = sp; setTextColor(c); if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun box(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    private fun lp(top: Int, bottom: Int) = LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private companion object {
        const val PAGE_SIZE = 25
        val ROLE_OPTIONS = listOf(
            "" to R.string.admin_users_role_all,
            "admin" to R.string.admin_users_role_admin,
            "non-admin" to R.string.admin_users_role_non_admin,
        )
        val SORT_OPTIONS = listOf(
            "newest" to R.string.admin_users_sort_newest,
            "oldest" to R.string.admin_users_sort_oldest,
            "az" to R.string.admin_users_sort_az,
            "za" to R.string.admin_users_sort_za,
        )
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt()
        val C_ERR = 0xFFFDA4AF.toInt(); val C_ERR_BG = 0xFF2B1A22.toInt(); val C_ERR_BORDER = 0xFF66303E.toInt()
    }
}

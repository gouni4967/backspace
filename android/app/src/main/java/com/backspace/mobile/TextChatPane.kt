package com.backspace.mobile

import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.async
import com.backspace.mobile.data.*
import com.backspace.mobile.net.BackspaceApi
import com.backspace.mobile.push.ActiveConversationTracker
import com.backspace.mobile.push.PushManager
import kotlinx.coroutines.launch
import java.util.*

private val C_SURF = 0xFF252530.toInt(); private val C_TEXT = 0xFFEFEFEF.toInt(); private val C_MUTED = 0xFFA0A0AA.toInt()
private fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()
private fun Context.box(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
private fun Context.label(t: String, sp: Float, c: Int, bold: Boolean = false) = TextView(this).apply { text = t; textSize = sp; setTextColor(c); if (bold) setTypeface(null, Typeface.BOLD) }
private fun Context.actionBtn(l: String, c: Int, fn: () -> Unit) = Button(this).apply { text = l; isAllCaps = false; minWidth = 0; minimumWidth = dp(40); setTextColor(C_TEXT); background = box(c, 10); setPadding(dp(10), dp(8), dp(10), dp(8)); setOnClickListener { fn() } }

internal fun groupChannels(cats: List<CategoryItem>, chs: List<ChannelItem>) = buildList<Pair<CategoryItem?, ChannelItem?>> {
    val ids = cats.mapTo(mutableSetOf()) { it.id }
    chs.filter { it.categoryId == null || it.categoryId !in ids }.sortedBy { it.position }.forEach { add(null to it) }
    cats.sortedBy { it.position }.forEach { c -> chs.filter { it.categoryId == c.id }.sortedBy { it.position }.takeIf { it.isNotEmpty() }?.let { add(c to null); it.forEach { ch -> add(null to ch) } } }
}
internal fun showChannelEmpty(ctx: Context, list: LinearLayout, loading: Boolean, err: String?, empty: Boolean, retry: () -> Unit): Boolean {
    val m = when { loading && empty -> "채널을 불러오는 중입니다..."; err != null && empty -> err; empty -> "표시할 채널이 없습니다"; else -> null } ?: return false
    list.addView(ctx.label(m, 13f, C_MUTED).apply { setPadding(ctx.dp(6), ctx.dp(14), ctx.dp(6), ctx.dp(6)) })
    if (err != null) list.addView(ctx.actionBtn("다시 시도", C_SURF, retry), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(8) })
    return true
}
internal fun buildTextChannelRow(ctx: Context, ch: ChannelItem, onOpen: () -> Unit): View {
    val pillText = if (ch.can(ChannelItem.SEND)) "열기" else "읽기 전용"
    val badge = ctx.label("#", 17f, 0xFF9BB0BA.toInt(), true).apply { gravity = Gravity.CENTER; background = ctx.box(0xFF252530.toInt(), 12, 0xFF343440.toInt()); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(ctx.label(ch.name, 15f, 0xFFE5EEF2.toInt()).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
        addView(ctx.label(ch.topic ?: "텍스트 채널", 12f, 0xFF7D939E.toInt()).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) })
    }
    val pill = ctx.label(pillText, 12f, 0xFFA9BDC7.toInt()).apply { background = ctx.box(0xFF252530.toInt(), 999, 0xFF343440.toInt()); setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    return LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dp(60); setPadding(ctx.dp(18), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x2EC4B5FD), ctx.box(0xFF13131A.toInt(), 16, 0xFF343440.toInt()), ctx.box(Color.WHITE, 16))
        isClickable = true; isFocusable = true; contentDescription = "${ch.name}, 텍스트 채널, $pillText"; setOnClickListener { onOpen() }
        accessibilityDelegate = object : View.AccessibilityDelegate() { override fun onInitializeAccessibilityNodeInfo(h: View, i: android.view.accessibility.AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(h, i); i.className = Button::class.java.name } }
        addView(badge, LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38))); addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(12); marginEnd = ctx.dp(10) }); addView(pill, LinearLayout.LayoutParams(-2, -2))
    }
}

internal class TextChatPane(private val act: AppCompatActivity, private val listPane: View,
    private val onSpaceJoined: () -> Unit,
    private val onNavigationChanged: () -> Unit,
    private val onEnsureNotificationPermission: () -> Unit = {},
) : LinearLayout(act) {
    var spaceId: String? = null; private var token: String? = null; private var ch: ChannelItem? = null
    private var msgs: List<MessageItem> = emptyList(); private var sending = false; private var loadReq = 0; private var sendReq = 0
    private var notifReq = 0; private var notifSaving = false; private var notifLoaded = false
    private var dmNotifMuted = false
    private var channelNotifLevel = "mentions"; private var channelNotifMuted = false; private var spaceNotifMuted = false
    private val fmt = java.text.SimpleDateFormat("HH:mm", Locale.KOREA)
    private val dayFmt = java.text.SimpleDateFormat("yyyy년 M월 d일", Locale.KOREA)
    private val avatars = LinkedHashMap<String, kotlinx.coroutines.Deferred<android.graphics.Bitmap?>>()
    private val backCb = object : androidx.activity.OnBackPressedCallback(false) { override fun handleOnBackPressed() { close() } }
    private var dmProfile: HomeFriend? = null
    private var avatarRequest: kotlinx.coroutines.Job? = null
    private val avatarInitial = act.label("", 18f, C_TEXT, true).apply { gravity = Gravity.CENTER }
    private val avatarImage = android.widget.ImageView(act).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private val avatarBadge = android.widget.FrameLayout(act).apply {
        background = act.box(0xFF3B3165.toInt(), 16)
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(avatarInitial, android.widget.FrameLayout.LayoutParams(-1, -1))
        addView(avatarImage, android.widget.FrameLayout.LayoutParams(-1, -1))
    }
    private val title = act.label("", 21f, C_TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }; private val topic = act.label("", 12f, C_MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; visibility = GONE }
    private val notifBtn = act.actionBtn("알림", C_SURF) { onNotificationButtonClick() }.apply {
        textSize = 12f
        setPadding(act.dp(10), act.dp(7), act.dp(10), act.dp(7))
    }
    private val status = act.label("", 12f, C_MUTED).apply { setPadding(0, act.dp(4), 0, act.dp(4)); visibility = GONE }; private val readOnly = act.label("이 채널에서는 메시지를 보낼 수 없습니다", 12f, C_MUTED).apply { gravity = Gravity.CENTER; background = act.box(C_SURF, 10); setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)); visibility = GONE }
    private val list = LinearLayout(act).apply { orientation = VERTICAL }; private val scroll = ScrollView(act).apply { addView(list, ViewGroup.LayoutParams(-1, -2)) }
    private val input = EditText(act).apply { textSize = 17f; setTextColor(C_TEXT); setHintTextColor(C_MUTED); background = act.box(C_SURF, 12); setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)); maxLines = 4 }
    private val sendBtn = act.actionBtn("전송", 0xFF7C6CF6.toInt()) { send() }; private val composer = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.BOTTOM; addView(input, LayoutParams(0, -2, 1f)); addView(sendBtn, LayoutParams(-2, -2).apply { marginStart = act.dp(8) }) }
    init {
        orientation = VERTICAL; background = act.box(0xFF1A1A23.toInt(), 22); setPadding(act.dp(14), act.dp(14), act.dp(14), act.dp(6)); visibility = GONE
        act.onBackPressedDispatcher.addCallback(act, backCb)
        val top = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(act.actionBtn("←", C_SURF) { close() }.apply { contentDescription = "뒤로" }, LayoutParams(-2, -2))
            addView(avatarBadge, LayoutParams(act.dp(46), act.dp(46)).apply { marginStart = act.dp(8) })
            addView(LinearLayout(act).apply { orientation = VERTICAL; addView(title); addView(topic) }, LayoutParams(0, -2, 1f).apply { marginStart = act.dp(8); marginEnd = act.dp(8) })
            addView(notifBtn, LayoutParams(-2, -2))
        }
        addView(top, LayoutParams(-1, -2).apply { bottomMargin = act.dp(6) }); addView(status, LayoutParams(-1, -2)); addView(scroll, LayoutParams(-1, 0, 1f))
        addView(composer, LayoutParams(-1, -2).apply { topMargin = act.dp(8); bottomMargin = act.dp(4) }); addView(readOnly, LayoutParams(-1, -2).apply { topMargin = act.dp(8); bottomMargin = act.dp(4) })
    }
    fun currentId(): String? = ch?.id
    fun sync(auth: String, updated: ChannelItem) { token = auth; ch = updated; syncChrome(updated) }
    fun close() {
        ch?.id?.let { ActiveConversationTracker.clearIfCurrent(it) }
        incomingRefresh?.cancel(); avatarRequest?.cancel(); dmProfile = null; afterRead = null
        loadReq++; sendReq++; notifReq++; notifSaving = false; notifLoaded = false
        token = null; spaceId = null; ch = null; msgs = emptyList(); sending = false
        input.text.clear(); visibility = GONE; listPane.visibility = VISIBLE; backCb.isEnabled = false; onNavigationChanged()
    }

    fun refreshNotificationState() {
        if (visibility == VISIBLE && ch != null && token != null) loadNotificationState()
    }
    private var afterRead: ((String, String) -> Unit)? = null

    private var incomingRefresh: kotlinx.coroutines.Job? = null

    fun receiveChatChange(id: String? = null) {
        val channel = ch ?: return
        if (visibility != VISIBLE || (id != null && channel.id != id)) return
        incomingRefresh?.cancel()
        incomingRefresh = act.lifecycleScope.launch {
            kotlinx.coroutines.delay(160)
            if (visibility == VISIBLE && ch?.id == channel.id) load(background = true)
        }
    }

    fun open(auth: String, sid: String?, target: ChannelItem, profile: HomeFriend? = null, onRead: ((String, String) -> Unit)? = null) {
        afterRead = onRead
        dmProfile = profile
        showConversationAvatar(target, profile)
        if (ch?.id != target.id) { input.text.clear(); msgs = emptyList() }
        token = auth; spaceId = sid; ch = target; sending = false; sendReq++; notifSaving = false; notifLoaded = false
        ActiveConversationTracker.setActive(target.id, isDm = target.type == "dm")
        PushManager.cancelConversationNotification(act, target.id)
        listPane.visibility = GONE; visibility = VISIBLE; backCb.isEnabled = true; onNavigationChanged(); syncChrome(target); renderNotificationButton(); load(); loadNotificationState()
    }
    private fun showConversationAvatar(target: ChannelItem, profile: HomeFriend?) {
        avatarRequest?.cancel()
        avatarImage.setImageDrawable(null)
        avatarImage.visibility = GONE
        avatarInitial.text = when {
            profile != null -> profile.name.trim().take(2).ifBlank { "?" }
            target.type == "dm" -> target.name.trim().take(2).ifBlank { "그룹" }
            target.isText -> "#"
            else -> "음성"
        }
        val avatar = profile?.avatar ?: return
        avatarRequest = act.lifecycleScope.launch {
            val image = runCatching { BackspaceApi.loadChatAvatar(avatar) }.getOrNull() ?: return@launch
            if (ch?.id != target.id) return@launch
            avatarImage.setImageBitmap(image)
            avatarImage.visibility = VISIBLE
        }
    }

    private fun syncChrome(c: ChannelItem) {
        title.text = if (c.type == "dm") c.name else if (c.isText) "# ${c.name}" else "${c.name} · 채팅"; topic.text = if (c.type == "dm") dmProfile?.bio.orEmpty() else c.topic.orEmpty(); topic.visibility = if (topic.text.isBlank()) GONE else VISIBLE; input.hint = "${c.name}에 메시지 입력"
        val canSend = c.can(ChannelItem.SEND); composer.visibility = if (canSend) VISIBLE else GONE; readOnly.visibility = if (canSend) GONE else VISIBLE
        sendBtn.isEnabled = !sending; sendBtn.text = if (sending) "전송 중" else "전송"
        renderNotificationButton()
    }

    private fun renderNotificationButton() {
        val c = ch ?: return
        notifBtn.isEnabled = notifLoaded && !notifSaving
        if (!notifLoaded) {
            notifBtn.text = "알림..."
            notifBtn.background = act.box(C_SURF, 10)
            notifBtn.contentDescription = "알림 설정 불러오는 중"
            return
        }
        if (c.type == "dm") {
            val on = !dmNotifMuted
            notifBtn.text = if (notifSaving) "저장..." else if (on) "알림 켬" else "알림 끔"
            notifBtn.background = act.box(if (on) 0xFF3B3165.toInt() else C_SURF, 10, if (on) 0xFF7C6CF6.toInt() else 0xFF343440.toInt())
            notifBtn.contentDescription = if (on) "이 대화 알림 켜짐, 탭하여 끄기" else "이 대화 알림 꺼짐, 탭하여 켜기"
        } else {
            val effectiveMuted = channelNotifMuted || spaceNotifMuted
            val isOff = effectiveMuted || channelNotifLevel == "nothing"
            val isAll = !isOff && channelNotifLevel == "all"
            notifBtn.text = when {
                notifSaving -> "저장..."
                isOff -> "알림 끔"
                isAll -> "알림 켬"
                else -> "멘션만"
            }
            notifBtn.background = act.box(
                if (isAll) 0xFF3B3165.toInt() else C_SURF,
                10,
                if (isAll) 0xFF7C6CF6.toInt() else 0xFF343440.toInt(),
            )
            notifBtn.contentDescription = when {
                isOff -> "채널 알림 꺼짐, 탭하여 변경"
                isAll -> "모든 채널 메시지 알림 켜짐, 탭하여 변경"
                else -> "멘션만 알림, 탭하여 변경"
            }
        }
    }

    private fun loadNotificationState() {
        val auth = token ?: return
        val c = ch ?: return
        val sid = spaceId
        val req = ++notifReq
        renderNotificationButton()
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.getNotificationSettings(auth) }
                .onSuccess { snapshot ->
                    if (req != notifReq || ch?.id != c.id || token != auth) return@onSuccess
                    val now = System.currentTimeMillis()
                    if (c.type == "dm") {
                        val dmSetting = snapshot.dmSettings.firstOrNull { it.dmChannelId == c.id }
                        dmNotifMuted = dmSetting?.isMutedAt(now) == true
                    } else {
                        val spaceSetting = sid?.let { id -> snapshot.settings.firstOrNull { it.spaceId == id && it.channelId == null } }
                        val chanSetting = snapshot.settings.firstOrNull { it.channelId == c.id }
                        channelNotifLevel = chanSetting?.level ?: spaceSetting?.level ?: "mentions"
                        channelNotifMuted = chanSetting?.isMutedAt(now) == true
                        spaceNotifMuted = spaceSetting?.isMutedAt(now) == true
                    }
                    notifLoaded = true
                    renderNotificationButton()
                }
                .onFailure {
                    if (req != notifReq || ch?.id != c.id || token != auth) return@onFailure
                    notifLoaded = false
                    notifBtn.text = "알림 !"
                    notifBtn.isEnabled = true
                    notifBtn.contentDescription = "알림 설정 불러오기 실패, 탭하여 다시 시도"
                }
        }
    }

    private fun onNotificationButtonClick() {
        val auth = token ?: return
        val c = ch ?: return
        if (notifSaving) return
        if (!notifLoaded) {
            loadNotificationState()
            return
        }
        if (c.type == "dm") {
            val nextMuted = !dmNotifMuted
            if (!nextMuted) onEnsureNotificationPermission()
            notifSaving = true
            renderNotificationButton()
            act.lifecycleScope.launch {
                runCatching { BackspaceApi.updateDmNotificationSetting(auth, c.id, mute = if (nextMuted) "indefinite" else null) }
                    .onSuccess { updated ->
                        if (ch?.id != c.id || token != auth) return@onSuccess
                        dmNotifMuted = updated.isMutedAt(System.currentTimeMillis())
                        notifSaving = false
                        renderNotificationButton()
                        android.widget.Toast.makeText(
                            act,
                            if (dmNotifMuted) "이 대화의 알림을 껐습니다" else "이 대화의 알림을 켰습니다",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        if (ch?.id != c.id || token != auth) return@onFailure
                        notifSaving = false
                        renderNotificationButton()
                        android.widget.Toast.makeText(act, err.message ?: "알림 설정을 변경하지 못했습니다", android.widget.Toast.LENGTH_SHORT).show()
                    }
            }
            return
        }
        val items = arrayOf("모든 메시지 알림 (켜기)", "멘션만 알림 (기본)", "알림 끄기")
        val checked = when {
            channelNotifMuted || channelNotifLevel == "nothing" -> 2
            channelNotifLevel == "all" -> 0
            else -> 1
        }
        val builder = androidx.appcompat.app.AlertDialog.Builder(act)
            .setTitle("${c.name} 알림 설정")
            .setSingleChoiceItems(items, checked) { dialog, which ->
                dialog.dismiss()
                applyChannelNotificationChoice(auth, c, which)
            }
            .setNegativeButton("취소", null)
        val sid = spaceId
        if (spaceNotifMuted && sid != null) {
            builder.setNeutralButton("스페이스 음소거 해제") { _, _ ->
                unmuteParentSpace(auth, sid, c)
            }
        }
        builder.show()
    }

    private fun applyChannelNotificationChoice(auth: String, c: ChannelItem, choice: Int) {
        if (choice != 2) onEnsureNotificationPermission()
        notifSaving = true
        renderNotificationButton()
        act.lifecycleScope.launch {
            val result = runCatching {
                when (choice) {
                    0 -> BackspaceApi.updateChannelNotificationSetting(auth, c.id, level = "all", includeLevel = true, mute = null, includeMute = true)
                    1 -> BackspaceApi.updateChannelNotificationSetting(auth, c.id, level = "mentions", includeLevel = true, mute = null, includeMute = true)
                    else -> BackspaceApi.updateChannelNotificationSetting(auth, c.id, mute = "indefinite", includeMute = true)
                }
            }
            if (ch?.id != c.id || token != auth) return@launch
            result.onSuccess { updated ->
                channelNotifMuted = updated.isMutedAt(System.currentTimeMillis())
                channelNotifLevel = updated.level ?: channelNotifLevel
                notifSaving = false
                renderNotificationButton()
                val msg = when {
                    choice == 2 -> "이 채널의 알림을 껐습니다"
                    spaceNotifMuted -> "채널 설정을 저장했지만 스페이스 전체가 음소거 상태입니다"
                    choice == 0 -> "이 채널의 모든 메시지 알림을 켰습니다"
                    else -> "이 채널을 멘션만 알림으로 설정했습니다"
                }
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                notifSaving = false
                renderNotificationButton()
                android.widget.Toast.makeText(act, err.message ?: "채널 알림 설정을 변경하지 못했습니다", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun unmuteParentSpace(auth: String, sid: String, c: ChannelItem) {
        onEnsureNotificationPermission()
        notifSaving = true
        renderNotificationButton()
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.updateSpaceNotificationSetting(auth, sid, mute = null, includeMute = true) }
                .onSuccess {
                    if (ch?.id != c.id || token != auth) return@onSuccess
                    spaceNotifMuted = false
                    notifSaving = false
                    renderNotificationButton()
                    android.widget.Toast.makeText(act, "스페이스 음소거를 해제했습니다", android.widget.Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    if (ch?.id != c.id || token != auth) return@onFailure
                    notifSaving = false
                    renderNotificationButton()
                    android.widget.Toast.makeText(act, err.message ?: "스페이스 음소거를 해제하지 못했습니다", android.widget.Toast.LENGTH_SHORT).show()
                }
        }
    }
    private fun load(background: Boolean = false) {
        val auth = token ?: return; val c = ch ?: return; val req = ++loadReq
        if (!c.can(ChannelItem.HISTORY)) { setStatus("이전 메시지 기록 조회 권한이 없습니다"); render(); return }
        if (!background) { setStatus("메시지 불러오는 중..."); render(loading = true) }
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.getMessages(auth, c.id, dm = c.type == "dm") }
                .onSuccess { if (req == loadReq && ch?.id == c.id && token == auth) { msgs = it; setStatus(null); render(preserveScroll = background); msgs.mapNotNull { message -> message.id.toBigIntegerOrNull() }.maxOrNull()?.let { id -> afterRead?.invoke(c.id, id.toString()) } } }
                .onFailure { if (req == loadReq && ch?.id == c.id && token == auth) { val m = it.message ?: "메시지를 불러오지 못했습니다"; setStatus(m); render(error = m, preserveScroll = background) } }
        }
    }
    private fun send() {
        val auth = token ?: return; val c = ch ?: return; if (!c.can(ChannelItem.SEND) || sending) return
        val text = input.text.toString().trim(); if (text.isEmpty()) return
        val req = ++sendReq; sending = true; syncChrome(c); setStatus(null)
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.sendMessage(auth, c.id, text, dm = c.type == "dm") }
                .onSuccess { s -> if (req == sendReq && ch?.id == c.id && token == auth) { sending = false; input.text.clear(); if (msgs.none { it.id == s.id }) msgs = msgs + s; syncChrome(c); render() } }
                .onFailure { if (req == sendReq && ch?.id == c.id && token == auth) { sending = false; syncChrome(c); setStatus(it.message ?: "메시지 전송에 실패했습니다") } }
        }
    }
    private data class ChatInvite(val name: String, val code: String?, val origin: String?, val memberCount: Int?, val instance: String?)

    private fun parseInvite(content: String?): ChatInvite? {
        if (content?.trimStart()?.startsWith("{") != true) return null
        val payload = runCatching { org.json.JSONObject(content) }.getOrNull() ?: return null
        if (payload.optString("event") != "space_invite") return null
        val snap = payload.optJSONObject("snapshot")
        val origin = (payload.opt("spaceInstanceOrigin") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val count = (snap?.opt("memberCount") as? Number)?.let { n -> n.toInt().takeIf { n.toDouble() == it.toDouble() && it >= 0 } }
        val instance = (snap?.opt("instanceName") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: origin?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }?.takeIf { it.isNotBlank() }
        return ChatInvite(
            name = snap?.optString("spaceName").orEmpty().trim(),
            code = (payload.opt("inviteCode") as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) },
            origin = origin, memberCount = count, instance = instance,
        )
    }

    private fun openSpaceInvite(invite: ChatInvite) {
        val auth = token ?: return
        val code = invite.code ?: return
        val server = android.net.Uri.parse(BuildConfig.BASE_URL)
        val origin = invite.origin?.takeIf { it.isNotBlank() }?.let(android.net.Uri::parse) ?: server
        if (origin.scheme != "https" || origin.host.isNullOrBlank() || origin.userInfo != null) return
        val joinUrl = origin.buildUpon().path("/join").appendPath(code).clearQuery().fragment(null).build().toString()
        val local = origin.host.equals(server.host, ignoreCase = true) &&
            (if (origin.port < 0) 443 else origin.port) == (if (server.port < 0) 443 else server.port)
        if (!local) {
            openChatWebLink(act, joinUrl)
            return
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(act)
            .setTitle(invite.name.ifBlank { "스페이스 초대" })
            .setMessage("이 스페이스에 참가할까요?")
            .setNegativeButton("취소", null)
            .setNeutralButton("웹에서 열기") { _, _ -> openChatWebLink(act, joinUrl) }
            .setPositiveButton("참가", null)
            .show()
        val join = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        join.setOnClickListener {
            join.isEnabled = false
            act.lifecycleScope.launch {
                val result = runCatching { BackspaceApi.joinSpaceFromChat(auth, code) }
                if (!dialog.isShowing) return@launch
                join.isEnabled = true
                result.onSuccess {
                    dialog.dismiss()
                    onSpaceJoined()
                    android.widget.Toast.makeText(act, "스페이스에 참가했어요", android.widget.Toast.LENGTH_SHORT).show()
                }.onFailure { dialog.setMessage("참가할 수 없어요. 초대가 유효한지 확인하거나 웹에서 열어보세요.") }
            }
        }
    }

    private fun render(loading: Boolean = false, error: String? = null, preserveScroll: Boolean = false) {
        val priorScroll = scroll.scrollY.takeIf { preserveScroll && scroll.canScrollVertically(1) }
        list.removeAllViews(); val c = ch ?: return
        val empty = when { loading && msgs.isEmpty() -> "메시지를 불러오는 중입니다..."; error != null && msgs.isEmpty() -> error; msgs.isEmpty() -> when { !c.can(ChannelItem.HISTORY) -> "이전 메시지 기록을 볼 권한이 없습니다"; c.can(ChannelItem.SEND) -> "아직 메시지가 없습니다. 첫 대화를 시작해 보세요."; else -> "아직 메시지가 없습니다." }; else -> null }
        if (empty != null) { list.addView(act.label(empty, 13f, C_MUTED).apply { setPadding(act.dp(6), act.dp(14), act.dp(6), act.dp(6)) }); if (error != null) list.addView(act.actionBtn("다시 시도", C_SURF) { load() }, LayoutParams(-2, -2).apply { topMargin = act.dp(8) }); return }
        var previous: MessageItem? = null
        var previousDay: String? = null
        var group: LinearLayout? = null
        msgs.sortedBy { it.createdAt }.forEach { message ->
            val day = message.createdAt.takeIf { it > 0 }?.let { dayFmt.format(Date(it)) }
            val dayChanged = day != previousDay
            if (dayChanged && day != null) {
                list.addView(act.label(day, 12f, C_MUTED, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, act.dp(14), 0, act.dp(12))
                }, LayoutParams(-1, -2))
            }
            val prior = previous
            val continues = prior != null && !dayChanged && message.type != "system" && prior.type != "system" &&
                message.authorId != null && message.authorId == prior.authorId &&
                message.createdAt > 0 && prior.createdAt > 0 &&
                message.createdAt - prior.createdAt in 0L..60_000L
            if (!continues || group == null) group = addMessageGroup(message)
            appendMessage(group ?: return@forEach, message)
            previous = message
            previousDay = day
        }
        scroll.post { if (priorScroll == null) scroll.fullScroll(View.FOCUS_DOWN) else scroll.scrollTo(0, priorScroll) }
    }
    private fun addMessageGroup(message: MessageItem): LinearLayout {
        val column = LinearLayout(act).apply { orientation = VERTICAL }
        val time = message.createdAt.takeIf { it > 0 }?.let { fmt.format(Date(it)) }
        val titleRow = LinearLayout(act).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(act.label(message.authorName, 15f, C_TEXT, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LayoutParams(-2, -2).apply { weight = 1f })
            if (time != null) addView(act.label(time, 12f, C_MUTED), LayoutParams(-2, -2))
        }
        column.addView(titleRow, LayoutParams(-1, -2))
        val avatar = android.widget.FrameLayout(act).apply {
            background = act.box(0xFF3B3165.toInt(), 14)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(act.label(message.authorName.trim().take(2).ifBlank { "?" }, 14f, C_TEXT, true).apply {
                gravity = Gravity.CENTER
            }, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        message.authorAvatar?.let { path ->
            val cached = avatars[path] ?: run {
                if (avatars.size >= 64) avatars.remove(avatars.keys.first())
                act.lifecycleScope.async { runCatching { BackspaceApi.loadChatAvatar(path) }.getOrNull() }
                    .also { avatars[path] = it }
            }
            val image = android.widget.ImageView(act).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                visibility = GONE
            }
            avatar.addView(image, android.widget.FrameLayout.LayoutParams(-1, -1))
            act.lifecycleScope.launch {
                val bitmap = cached.await() ?: return@launch
                image.setImageBitmap(bitmap)
                image.visibility = VISIBLE
            }
        }
        list.addView(LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            addView(avatar, LayoutParams(act.dp(42), act.dp(42)).apply { marginEnd = act.dp(10) })
            addView(column, LayoutParams(0, -2, 1f))
        }, LayoutParams(-1, -2).apply { topMargin = act.dp(12) })
        return column
    }

    private fun buildInviteCard(message: MessageItem, invite: ChatInvite): View {
        val sender = message.authorName.trim().ifEmpty { "알 수 없음" }; val spaceName = invite.name.ifBlank { "스페이스 초대" }
        val initials = spaceName.trim().take(2).uppercase(Locale.ROOT).ifEmpty { "S" }
        val meta = listOfNotNull(invite.memberCount?.let { "멤버 ${it}명" }, invite.instance).joinToString(" · ")
        val r = act.dp(15).toFloat(); val stroke = act.dp(1).coerceAtLeast(1)
        val header = act.label("${sender} 님의 스페이스 초대", 11.5f, 0xFFC4B5FD.toInt(), true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(act.dp(12), act.dp(7), act.dp(12), act.dp(7))
            background = GradientDrawable().apply { setColor(0xFF262338.toInt()); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
        }
        val badge = act.label(initials, 15f, 0xFFF5F5FA.toInt(), true).apply {
            gravity = Gravity.CENTER; background = act.box(0xFF302951.toInt(), 12, 0xFF4A3F7A.toInt()); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val info = LinearLayout(act).apply {
            orientation = VERTICAL
            addView(act.label(spaceName, 15.5f, 0xFFF5F5FA.toInt(), true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            if (meta.isNotEmpty()) addView(act.label(meta, 12f, 0xFFA0A0B8.toInt()).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LayoutParams(-1, -2).apply { topMargin = act.dp(3) })
        }
        val action: View = if (invite.code != null) act.label("참가", 13.5f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; minHeight = act.dp(40); minWidth = act.dp(64); setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8))
            background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x38FFFFFF), act.box(0xFF7C6CF6.toInt(), 10, 0xFF9385FA.toInt()), act.box(Color.WHITE, 10))
            isClickable = true; isFocusable = true; contentDescription = "$spaceName 참가"; setOnClickListener { openSpaceInvite(invite) }
        } else act.label("참가 불가", 12f, 0xFF8E8EA4.toInt(), true).apply {
            gravity = Gravity.CENTER; setPadding(act.dp(10), act.dp(7), act.dp(10), act.dp(7)); background = act.box(0xFF282836.toInt(), 10, 0xFF38384A.toInt())
        }
        val body = LinearLayout(act).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(act.dp(12), act.dp(12), act.dp(12), act.dp(12))
            addView(badge, LayoutParams(act.dp(44), act.dp(44))); addView(info, LayoutParams(0, -2, 1f).apply { marginStart = act.dp(12); marginEnd = act.dp(10) }); addView(action, LayoutParams(-2, -2))
        }
        return LinearLayout(act).apply {
            orientation = VERTICAL; background = act.box(0xFF20202C.toInt(), 16, 0xFF3A3552.toInt()); setPadding(stroke, stroke, stroke, stroke)
            addView(header, LayoutParams(-1, -2)); addView(View(act).apply { setBackgroundColor(0xFF34304A.toInt()) }, LayoutParams(-1, stroke)); addView(body, LayoutParams(-1, -2))
        }
    }

    private fun appendMessage(group: LinearLayout, message: MessageItem) {
        val invite = if (message.type == "system") parseInvite(message.content) else null
        if (invite != null) {
            group.addView(buildInviteCard(message, invite), LayoutParams(-1, -2).apply { topMargin = act.dp(6); bottomMargin = act.dp(4) })
            return
        }
        val text = when {
            !message.content.isNullOrBlank() -> message.content
            message.attachments.isEmpty() -> "(내용 없음)"
            else -> ""
        }
        if (text.isNotEmpty()) group.addView(act.label(text, 17f, C_TEXT).apply {
            setPadding(0, act.dp(3), 0, act.dp(3))
            configureMessageLinks(this)
        })
        if (message.edited) group.addView(act.label("수정됨", 11f, C_MUTED))
        message.attachments.forEach { file ->
            group.addView(act.actionBtn("다운로드 · ${file.originalName}", C_SURF) {
                enqueueChatAttachment(act, BuildConfig.BASE_URL, file.filename, file.originalName)
            })
        }
    }

    private fun setStatus(m: String?) { status.text = m.orEmpty(); status.visibility = if (m.isNullOrBlank()) GONE else VISIBLE }
}

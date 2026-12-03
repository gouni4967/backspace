package com.backspace.mobile

import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.widget.*
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import com.backspace.mobile.data.*
import com.backspace.mobile.net.ApiHttpException
import com.backspace.mobile.net.BackspaceApi
import com.backspace.mobile.net.TusAttachmentUploader
import com.backspace.mobile.net.TusUploadException
import com.backspace.mobile.push.ActiveConversationTracker
import com.backspace.mobile.push.PushManager
import kotlinx.coroutines.launch
import java.util.*

private val C_SURF = 0xFF252530.toInt(); private val C_INPUT = 0xFF111118.toInt(); private val C_BORDER = 0xFF343440.toInt()
private val C_ACCENT = 0xFF7C6CF6.toInt(); private val C_LAVENDER = 0xFFC4B5FD.toInt(); private val C_TEXT = 0xFFEFEFEF.toInt(); private val C_MUTED = 0xFFA0A0AA.toInt()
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
    val m = when { loading && empty -> ctx.getString(R.string.nav_channel_loading_empty); err != null && empty -> err; empty -> ctx.getString(R.string.nav_channel_none); else -> null } ?: return false
    list.addView(ctx.label(m, 13f, C_MUTED).apply { setPadding(ctx.dp(6), ctx.dp(14), ctx.dp(6), ctx.dp(6)) })
    if (err != null) list.addView(ctx.actionBtn(ctx.getString(R.string.common_retry), C_SURF, retry), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(8) })
    return true
}
internal fun buildTextChannelRow(ctx: Context, ch: ChannelItem, onOpen: () -> Unit): View {
    val pillText = ctx.getString(if (ch.can(ChannelItem.SEND)) R.string.chat_open else R.string.chat_read_only_pill)
    val badge = ctx.label("#", 17f, C_LAVENDER, true).apply { gravity = Gravity.CENTER; background = ctx.box(C_SURF, 12, C_BORDER); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(ctx.label(ch.name, 15f, C_TEXT).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
        addView(ctx.label(ch.topic ?: ctx.getString(R.string.chat_text_channel), 12f, C_MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) })
    }
    val pill = ctx.label(pillText, 12f, 0xFFD8D8DE.toInt()).apply { background = ctx.box(C_SURF, 999, C_BORDER); setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    return LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dp(60); setPadding(ctx.dp(18), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x2EC4B5FD), ctx.box(0xFF13131A.toInt(), 16, 0xFF343440.toInt()), ctx.box(Color.WHITE, 16))
        isClickable = true; isFocusable = true; contentDescription = ctx.getString(R.string.chat_text_channel_row_desc, ch.name, pillText); setOnClickListener { onOpen() }
        accessibilityDelegate = object : View.AccessibilityDelegate() { override fun onInitializeAccessibilityNodeInfo(h: View, i: android.view.accessibility.AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(h, i); i.className = Button::class.java.name } }
        addView(badge, LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38))); addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(12); marginEnd = ctx.dp(10) }); addView(pill, LinearLayout.LayoutParams(-2, -2))
    }
}

internal class TextChatPane(private val act: AppCompatActivity, private val listPane: View,
    private val onSpaceJoined: () -> Unit,
    private val onNavigationChanged: () -> Unit,
    private val onEnsureNotificationPermission: () -> Unit = {},
    private val currentUserIdProvider: () -> String? = { null },
    private val onSendReactionAdd: (messageId: String, emoji: String) -> Boolean = { _, _ -> false },
    private val onSendReactionRemove: (messageId: String, emoji: String) -> Boolean = { _, _ -> false },
) : LinearLayout(act) {
    var spaceId: String? = null; private var token: String? = null; private var ch: ChannelItem? = null
    private var msgs: List<MessageItem> = emptyList(); private var sending = false; private var loadReq = 0; private var sendReq = 0
    private var replyTarget: MessageItem? = null
    private var detachedFromPresent = false
    private var detachedHasNewMessages = false
    private var highlightedMessageId: String? = null
    private var highlightClearJob: kotlinx.coroutines.Job? = null
    private var editingMessageId: String? = null
    private val reactionInFlight = ReactionInFlightTracker()
    private val messageRowViews = LinkedHashMap<String, View>()
    private var actionDialog: ChatMessageActionDialog? = null
    private var reactionPickerDialog: ChatReactionPickerDialog? = null
    private var editDialog: ChatMessageEditDialog? = null
    private var searchDialog: ChatSearchDialog? = null
    private var deleteConfirmDialog: androidx.appcompat.app.AlertDialog? = null
    private val draftAttachments = mutableListOf<DraftAttachment>()
    private val uploadJobs = LinkedHashMap<String, kotlinx.coroutines.Job>()
    private var draftSessionGen = 0
    private var pickerReq = 0
    private data class PendingPickerContext(
        val reqId: Int,
        val sessionGen: Int,
        val channelId: String,
        val token: String,
        val origin: String?,
        val imagesOnly: Boolean = false,
    )
    private var pendingPicker: PendingPickerContext? = null
    private val documentPicker = act.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        onDocumentsPicked(uris)
    }
    private var stickerDocumentRequest: Pair<String, Int>? = null
    private val stickerDocumentPicker = act.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val (auth, generation) = stickerDocumentRequest ?: return@registerForActivityResult
        stickerDocumentRequest = null
        if (uri != null && token == auth && draftSessionGen == generation) {
            promptStickerName { name ->
                saveSticker(auth, generation, reopenPicker = true) {
                    BackspaceApi.uploadSticker(auth, act.contentResolver, uri, name)
                }
            }
        }
    }

    private val photoPicker = act.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        onDocumentsPicked(uris)
    }
    private var attachMenuPopup: PopupWindow? = null
    private var imagePreviewDialog: ChatImagePreviewDialog? = null
    private var renderImageGen = 0
    private val thumbnailLoadJobs = mutableListOf<kotlinx.coroutines.Job>()
    private var notifReq = 0; private var notifSaving = false; private var notifLoaded = false
    private var isGroupDm = false
    private var dmNotifMuted = false; private var dmNotifMutedUntil: Long? = null
    private var channelNotifLevel: String? = null; private var spaceNotifLevel = "mentions"
    private var channelNotifMuted = false; private var channelNotifMutedUntil: Long? = null
    private var spaceNotifMuted = false; private var spaceNotifMutedUntil: Long? = null
    private var notifDialog: ChatNotificationDialog? = null
    private val fmt = java.text.SimpleDateFormat("HH:mm", AppSettingsStore.currentLocale(act))
    private val dayFmt = java.text.SimpleDateFormat(act.getString(R.string.chat_date_format), AppSettingsStore.currentLocale(act))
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
    private val searchBtn = act.actionBtn(act.getString(R.string.chat_search_btn), C_SURF) { openSearchDialog() }.apply {
        textSize = 12f
        background = act.box(C_SURF, 10, C_BORDER)
        setPadding(act.dp(10), act.dp(7), act.dp(10), act.dp(7))
        contentDescription = act.getString(R.string.chat_search_btn_desc)
        visibility = GONE
    }
    private val notifBtn = act.actionBtn(act.getString(R.string.chat_notif_btn), C_SURF) { onNotificationButtonClick() }.apply {
        textSize = 12f
        setPadding(act.dp(10), act.dp(7), act.dp(10), act.dp(7))
    }
    private val detachedBannerText = act.label(act.getString(R.string.chat_detached_banner), 12.5f, C_LAVENDER, true).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val detachedBanner = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = act.box(0xFF26213C.toInt(), 10, 0xFF4F4285.toInt())
        setPadding(act.dp(12), act.dp(7), act.dp(8), act.dp(7))
        visibility = GONE
        addView(detachedBannerText, LayoutParams(0, -2, 1f).apply { marginEnd = act.dp(8) })
        addView(
            act.actionBtn(act.getString(R.string.chat_detached_jump_latest), C_ACCENT) { returnToLatestMessages() }.apply {
                textSize = 12f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(act.dp(10), act.dp(5), act.dp(10), act.dp(5))
            },
            LayoutParams(-2, -2),
        )
    }
    private val replyBannerTitle = act.label("", 12f, C_LAVENDER, true).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val replyBannerPreview = act.label("", 12f, C_MUTED).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val replyBanner = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = act.box(0xFF221F34.toInt(), 10, 0xFF473E73.toInt())
        setPadding(act.dp(10), act.dp(7), act.dp(6), act.dp(7))
        visibility = GONE
        addView(
            View(act).apply { background = act.box(C_ACCENT, 2) },
            LayoutParams(act.dp(3), act.dp(30)).apply { marginEnd = act.dp(8) },
        )
        addView(
            LinearLayout(act).apply {
                orientation = VERTICAL
                addView(replyBannerTitle)
                addView(replyBannerPreview, LayoutParams(-1, -2).apply { topMargin = act.dp(1) })
            },
            LayoutParams(0, -2, 1f).apply { marginEnd = act.dp(6) },
        )
        addView(
            act.actionBtn("×", Color.TRANSPARENT) { setReplyTarget(null) }.apply {
                textSize = 16f
                setTextColor(C_MUTED)
                background = act.box(0x22FFFFFF, 8)
                minWidth = act.dp(32)
                minimumWidth = act.dp(32)
                minHeight = act.dp(32)
                minimumHeight = act.dp(32)
                setPadding(act.dp(6), act.dp(2), act.dp(6), act.dp(2))
                contentDescription = act.getString(R.string.chat_reply_cancel_desc)
            },
            LayoutParams(-2, -2),
        )
    }
    private val status = act.label("", 12f, C_MUTED).apply { setPadding(0, act.dp(4), 0, act.dp(4)); visibility = GONE }; private val readOnly = act.label(act.getString(R.string.chat_read_only_banner), 12f, C_MUTED).apply { gravity = Gravity.CENTER; background = act.box(C_SURF, 10); setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)); visibility = GONE }
    private val list = LinearLayout(act).apply { orientation = VERTICAL }; private val scroll = ScrollView(act).apply { addView(list, ViewGroup.LayoutParams(-1, -2)) }
    private val draftAttachmentsRow = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val draftAttachmentsScroll = HorizontalScrollView(act).apply {
        isHorizontalScrollBarEnabled = false
        visibility = GONE
        addView(draftAttachmentsRow, ViewGroup.LayoutParams(-2, -2))
    }
    private var stickerDialog: androidx.appcompat.app.AlertDialog? = null
    private val stickerButton = act.actionBtn("☺", C_SURF) { openStickerPicker() }.apply {
        contentDescription = act.getString(R.string.chat_choose_sticker)
    }

    private val attachBtn = act.actionBtn("+", C_SURF) { toggleAttachMenu() }.apply {
        textSize = 20f
        setTextColor(C_LAVENDER)
        setTypeface(null, Typeface.BOLD)
        background = act.box(C_SURF, 12, C_BORDER)
        minWidth = act.dp(44)
        minimumWidth = act.dp(44)
        minHeight = act.dp(44)
        minimumHeight = act.dp(44)
        setPadding(act.dp(10), act.dp(6), act.dp(10), act.dp(6))
        contentDescription = act.getString(R.string.chat_attach_menu_desc)
    }
    private val input = EditText(act).apply {
        textSize = 17f; setTextColor(C_TEXT); setHintTextColor(C_MUTED); background = act.box(C_INPUT, 12, C_BORDER)
        setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)); maxLines = 4
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = syncComposerControls()
        })
    }
    private val sendBtn = act.actionBtn(act.getString(R.string.chat_send), C_ACCENT) { send() }.apply { setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD) }
    private val composer = LinearLayout(act).apply {
        orientation = HORIZONTAL; gravity = Gravity.BOTTOM
        addView(attachBtn, LayoutParams(-2, -2).apply { marginEnd = act.dp(8) })
        addView(stickerButton, LayoutParams(-2, -2).apply { marginEnd = act.dp(8) })
        addView(input, LayoutParams(0, -2, 1f))
        addView(sendBtn, LayoutParams(-2, -2).apply { marginStart = act.dp(8) })
    }
    init {
        orientation = VERTICAL; background = act.box(0xFF1A1A23.toInt(), 22, 0xFF2D2940.toInt()); setPadding(act.dp(14), act.dp(14), act.dp(14), act.dp(6)); visibility = GONE
        act.onBackPressedDispatcher.addCallback(act, backCb)
        val top = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(act.actionBtn("←", C_SURF) { close() }.apply { background = act.box(C_SURF, 10, 0xFF3A3552.toInt()); contentDescription = act.getString(R.string.common_back) }, LayoutParams(-2, -2))
            addView(avatarBadge, LayoutParams(act.dp(46), act.dp(46)).apply { marginStart = act.dp(8) })
            addView(LinearLayout(act).apply { orientation = VERTICAL; addView(title); addView(topic) }, LayoutParams(0, -2, 1f).apply { marginStart = act.dp(8); marginEnd = act.dp(8) })
            addView(searchBtn, LayoutParams(-2, -2).apply { marginEnd = act.dp(6) })
            addView(notifBtn, LayoutParams(-2, -2))
        }
        addView(top, LayoutParams(-1, -2).apply { bottomMargin = act.dp(8) })
        addView(View(act).apply { setBackgroundColor(0xFF2A2738.toInt()) }, LayoutParams(-1, act.dp(1).coerceAtLeast(1)).apply { bottomMargin = act.dp(4) })
        addView(status, LayoutParams(-1, -2)); addView(scroll, LayoutParams(-1, 0, 1f))
        addView(detachedBanner, LayoutParams(-1, -2).apply { topMargin = act.dp(6) })
        addView(replyBanner, LayoutParams(-1, -2).apply { topMargin = act.dp(6) })
        addView(draftAttachmentsScroll, LayoutParams(-1, -2).apply { topMargin = act.dp(6) })
        addView(composer, LayoutParams(-1, -2).apply { topMargin = act.dp(8); bottomMargin = act.dp(4) }); addView(readOnly, LayoutParams(-1, -2).apply { topMargin = act.dp(8); bottomMargin = act.dp(4) })
    }
    fun currentId(): String? = ch?.id
    fun sync(auth: String, updated: ChannelItem) {
        val clearDrafts = ChatAttachmentDraftPolicy.shouldClearAttachmentsOnSync(ch, token, updated, auth)
        val hadDrafts = draftAttachments.isNotEmpty()
        val channelSwitched = ch?.id != updated.id || ch?.origin != updated.origin || token != auth
        if (clearDrafts || !updated.canAttachFiles()) dismissAttachMenu()
        if (clearDrafts) clearDraftAttachments()
        if (channelSwitched || !updated.canReply()) setReplyTarget(null)
        if (channelSwitched || !ChatMessagePermissions.canSearch(updated)) dismissSearchDialog()
        token = auth; ch = updated; syncChrome(updated)
        if (visibility == VISIBLE && msgs.isNotEmpty()) render(preserveScroll = true)
        if (clearDrafts && hadDrafts && !updated.canAttachFiles() && updated.can(ChannelItem.SEND)) {
            setStatus(act.getString(R.string.chat_attach_no_permission))
        }
    }
    fun onSelfUserResolved() {
        if (visibility == VISIBLE && ch != null && msgs.isNotEmpty()) {
            render(preserveScroll = true)
        }
    }
    fun onSessionTokenChanged(newToken: String) {
        if (token == null || token == newToken) return
        val hadDrafts = draftAttachments.isNotEmpty()
        dismissAttachMenu()
        dismissImagePreview()
        dismissParityDialogs()
        cancelThumbnailLoads()
        BackspaceApi.clearChatImageCache()
        clearDraftAttachments()
        setReplyTarget(null)
        reactionInFlight.clearAll()
        token = newToken
        if (visibility == VISIBLE) {
            ch?.let(::syncChrome)
            if (hadDrafts) setStatus(act.getString(R.string.chat_attachment_session_reset))
        }
    }
    fun cancelDraftUploads() {
        dismissAttachMenu()
        dismissImagePreview()
        dismissParityDialogs()
        cancelThumbnailLoads()
        clearDraftAttachments()
    }
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        dismissAttachMenu()
        dismissImagePreview()
        dismissParityDialogs()
        cancelThumbnailLoads()
    }
    fun close() {
        ch?.id?.let { ActiveConversationTracker.clearIfCurrent(it) }
        dismissAttachMenu()
        dismissImagePreview()
        dismissParityDialogs()
        cancelThumbnailLoads()
        notifDialog?.dismiss(); notifDialog = null
        clearDraftAttachments()
        highlightClearJob?.cancel(); highlightClearJob = null
        highlightedMessageId = null
        detachedFromPresent = false; detachedHasNewMessages = false; renderDetachedBanner()
        setReplyTarget(null)
        reactionInFlight.clearAll()
        messageRowViews.clear()
        incomingRefresh?.cancel(); avatarRequest?.cancel(); dmProfile = null; isGroupDm = false; afterRead = null
        loadReq++; sendReq++; notifReq++; notifSaving = false; notifLoaded = false
        dmNotifMuted = false; dmNotifMutedUntil = null; channelNotifLevel = null; spaceNotifLevel = "mentions"
        channelNotifMuted = false; channelNotifMutedUntil = null; spaceNotifMuted = false; spaceNotifMutedUntil = null
        token = null; spaceId = null; ch = null; msgs = emptyList(); sending = false
        input.text.clear(); setStatus(null); visibility = GONE; listPane.visibility = VISIBLE; backCb.isEnabled = false; onNavigationChanged()
    }

    fun refreshNotificationState() {
        if (visibility == VISIBLE && ch != null && token != null) loadNotificationState()
    }
    private var afterRead: ((String, String) -> Unit)? = null

    private var incomingRefresh: kotlinx.coroutines.Job? = null

    fun receiveChatChange(id: String? = null) {
        val channel = ch ?: return
        if (visibility != VISIBLE || (id != null && channel.id != id)) return
        if (detachedFromPresent) return
        incomingRefresh?.cancel()
        incomingRefresh = act.lifecycleScope.launch {
            kotlinx.coroutines.delay(160)
            if (visibility == VISIBLE && ch?.id == channel.id && !detachedFromPresent) load(background = true)
        }
    }

    fun receiveRealtimeEvent(event: ChatRealtimeEvent) {
        val channel = ch ?: return
        if (visibility != VISIBLE) return
        when (event) {
            is ChatRealtimeEvent.MessageCreated -> {
                if (event.channelId != channel.id || event.isDm != channel.isDm) return
                val applied = ChatMessageListReducer.applyMessageCreated(msgs, event.message, detachedFromPresent)
                if (applied.deferredBecauseDetached) {
                    detachedHasNewMessages = true
                    renderDetachedBanner()
                    return
                }
                if (applied.appended) {
                    val wasNearBottom = !scroll.canScrollVertically(1)
                    msgs = applied.messages
                    render(preserveScroll = !wasNearBottom)
                    ackLatestIfAttached(channel)
                }
            }
            is ChatRealtimeEvent.MessageUpdated -> {
                if (event.channelId != channel.id || event.isDm != channel.isDm) return
                if (replyTarget?.id == event.message.id) {
                    replyTarget = event.message
                    renderReplyBanner()
                }
                val updated = ChatMessageListReducer.applyMessageUpdated(msgs, event.message)
                if (updated !== msgs) {
                    msgs = updated
                    render(preserveScroll = true)
                }
            }
            is ChatRealtimeEvent.MessageDeleted -> {
                if (event.channelId != channel.id || event.isDm != channel.isDm) return
                if (replyTarget?.id == event.messageId) {
                    setReplyTarget(null)
                }
                if (editingMessageId == event.messageId) {
                    editDialog?.dismiss(); editDialog = null; editingMessageId = null
                }
                val updated = ChatMessageListReducer.applyMessageDeleted(msgs, event.messageId)
                if (updated !== msgs) {
                    msgs = updated
                    render(preserveScroll = true)
                }
            }
            is ChatRealtimeEvent.ReactionAdded -> {
                if (event.reaction.userId == currentUserIdProvider()) {
                    reactionInFlight.clear(event.messageId, event.reaction.emoji)
                }
                val updated = ChatReactionReducer.applyReactionAdded(msgs, event.messageId, event.reaction)
                if (updated !== msgs) {
                    msgs = updated
                    render(preserveScroll = true)
                }
            }
            is ChatRealtimeEvent.ReactionRemoved -> {
                if (event.userId == currentUserIdProvider()) {
                    reactionInFlight.clear(event.messageId, event.emoji)
                }
                val updated = ChatReactionReducer.applyReactionRemoved(msgs, event.messageId, event.userId, event.emoji)
                if (updated !== msgs) {
                    msgs = updated
                    render(preserveScroll = true)
                }
            }
        }
    }

    fun open(auth: String, sid: String?, target: ChannelItem, profile: HomeFriend? = null, onRead: ((String, String) -> Unit)? = null, isGroupDm: Boolean = false) {
        afterRead = onRead
        dmProfile = profile
        this.isGroupDm = target.type == "dm" && isGroupDm
        notifDialog?.dismiss(); notifDialog = null
        dismissParityDialogs()
        showConversationAvatar(target, profile)
        val resetDrafts = ChatAttachmentDraftPolicy.shouldResetDraftsOnOpen(ch, token, target, auth)
        dismissAttachMenu()
        if (resetDrafts) {
            dismissImagePreview()
            cancelThumbnailLoads()
            clearDraftAttachments()
            setReplyTarget(null)
            reactionInFlight.clearAll()
            highlightClearJob?.cancel(); highlightClearJob = null
            highlightedMessageId = null
            detachedFromPresent = false; detachedHasNewMessages = false
            input.text.clear()
            msgs = emptyList()
        } else {
            if (!target.canAttachFiles()) clearDraftAttachments()
            if (!target.canReply()) setReplyTarget(null)
        }
        token = auth; spaceId = sid; ch = target; sending = false; sendReq++; notifSaving = false; notifLoaded = false
        dmNotifMuted = false; dmNotifMutedUntil = null; channelNotifLevel = null; spaceNotifLevel = "mentions"
        channelNotifMuted = false; channelNotifMutedUntil = null; spaceNotifMuted = false; spaceNotifMutedUntil = null
        ActiveConversationTracker.setActive(target.id, isDm = target.type == "dm")
        PushManager.cancelConversationNotification(act, target.id)
        listPane.visibility = GONE; visibility = VISIBLE; backCb.isEnabled = true; onNavigationChanged(); syncChrome(target); renderDetachedBanner(); renderReplyBanner(); renderNotificationButton(); load(); loadNotificationState()
    }
    private fun showConversationAvatar(target: ChannelItem, profile: HomeFriend?) {
        avatarRequest?.cancel()
        avatarImage.setImageDrawable(null)
        avatarImage.visibility = GONE
        avatarBadge.background = if (profile != null) {
            AvatarPalette.avatarDrawable(
                AvatarPalette.resolve(id = profile.id, name = profile.name, avatarColor = profile.avatarColor),
                act.dp(16).toFloat(),
            )
        } else {
            act.box(0xFF3B3165.toInt(), 16)
        }
        avatarInitial.text = when {
            profile != null -> profile.name.trim().take(2).ifBlank { "?" }
            target.type == "dm" -> target.name.trim().take(2).ifBlank { act.getString(R.string.common_group_badge) }
            target.isText -> "#"
            else -> act.getString(R.string.chat_voice_short)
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
        title.text = if (c.type == "dm") c.name else if (c.isText) "# ${c.name}" else act.getString(R.string.chat_voice_chat_title, c.name); topic.text = if (c.type == "dm") dmProfile?.bio.orEmpty() else c.topic.orEmpty(); topic.visibility = if (topic.text.isBlank()) GONE else VISIBLE; input.hint = act.getString(R.string.chat_input_hint, c.name)
        val canSend = c.can(ChannelItem.SEND)
        composer.visibility = if (canSend) VISIBLE else GONE
        readOnly.visibility = if (canSend) GONE else VISIBLE
        attachBtn.visibility = if (c.canAttachFiles()) VISIBLE else GONE
        searchBtn.visibility = if (ChatMessagePermissions.canSearch(c)) VISIBLE else GONE
        renderDetachedBanner()
        renderReplyBanner()
        renderDraftAttachments()
        syncComposerControls()
        renderNotificationButton()
    }

    private fun syncComposerControls() {
        val c = ch
        val canAttach = c?.canAttachFiles() == true
        attachBtn.visibility = if (canAttach) VISIBLE else GONE
        stickerButton.isEnabled = c?.can(ChannelItem.SEND) == true && !sending
        attachBtn.isEnabled = canAttach && !sending
        attachBtn.alpha = if (attachBtn.isEnabled) 1f else 0.5f
        val hasUploading = ChatAttachmentDraftPolicy.hasUploading(draftAttachments)
        val canSubmit = ChatAttachmentDraftPolicy.canSendMessage(c, input.text.toString(), draftAttachments, sending)
        sendBtn.isEnabled = canSubmit
        sendBtn.alpha = if (canSubmit) 1f else 0.55f
        sendBtn.text = act.getString(
            when {
                sending -> R.string.chat_sending
                hasUploading -> R.string.chat_uploading
                else -> R.string.chat_send
            },
        )
    }

    private fun dismissAttachMenu() {
        attachMenuPopup?.dismiss()
        attachMenuPopup = null
    }

    private fun dismissImagePreview() {
        imagePreviewDialog?.dismiss()
        imagePreviewDialog = null
    }

    private fun dismissSearchDialog() {
        searchDialog?.dismiss()
        searchDialog = null
    }

    private fun dismissParityDialogs() {
        stickerDialog?.dismiss()
        stickerDialog = null
        stickerDocumentRequest = null
        actionDialog?.dismiss(); actionDialog = null
        reactionPickerDialog?.dismiss(); reactionPickerDialog = null
        editDialog?.dismiss(); editDialog = null; editingMessageId = null
        deleteConfirmDialog?.dismiss(); deleteConfirmDialog = null
        dismissSearchDialog()
    }

    private fun renderDetachedBanner() {
        detachedBanner.visibility = if (detachedFromPresent) VISIBLE else GONE
        if (detachedFromPresent) {
            detachedBannerText.text = act.getString(
                if (detachedHasNewMessages) R.string.chat_detached_new_messages else R.string.chat_detached_banner,
            )
        }
    }

    private fun renderReplyBanner() {
        val target = replyTarget
        val canShow = target != null && ch?.canReply() == true
        replyBanner.visibility = if (canShow) VISIBLE else GONE
        if (canShow && target != null) {
            replyBannerTitle.text = act.getString(R.string.chat_reply_banner_title, target.authorName)
            replyBannerPreview.text = ChatMessageListReducer.replyPreviewSnippet(
                content = target.content,
                hasAttachments = target.attachments.isNotEmpty(),
                attachmentFallback = act.getString(R.string.chat_reply_attachment_fallback),
                emptyFallback = act.getString(R.string.chat_no_content),
                maxLength = 100,
            )
        }
    }

    private fun setReplyTarget(target: MessageItem?) {
        replyTarget = target
        renderReplyBanner()
        if (target != null && composer.visibility == VISIBLE) {
            input.requestFocus()
        }
    }

    private fun ackLatestIfAttached(c: ChannelItem) {
        if (detachedFromPresent) return
        msgs.mapNotNull { message -> message.id.toBigIntegerOrNull() }.maxOrNull()?.let { id ->
            afterRead?.invoke(c.id, id.toString())
        }
    }

    private fun returnToLatestMessages() {
        detachedFromPresent = false
        detachedHasNewMessages = false
        highlightedMessageId = null
        highlightClearJob?.cancel(); highlightClearJob = null
        renderDetachedBanner()
        load(background = false)
    }

    private fun openSearchDialog() {
        val auth = token ?: return
        val c = ch ?: return
        if (!ChatMessagePermissions.canSearch(c)) return
        dismissSearchDialog()
        lateinit var dialog: ChatSearchDialog
        dialog = ChatSearchDialog(
            context = act,
            scope = act.lifecycleScope,
            conversationTitle = if (c.isText) "#${c.name}" else c.name,
            performSearch = { q, from, has, offset, limit ->
                BackspaceApi.searchMessages(
                    token = auth,
                    channelId = c.id,
                    query = q,
                    from = from,
                    has = has,
                    offset = offset,
                    limit = limit,
                    dm = c.isDm,
                    channelOrigin = c.origin,
                )
            },
            onJumpToMessage = { targetId -> jumpToMessage(targetId) },
            onDismissed = {
                if (searchDialog === dialog) searchDialog = null
            },
        )
        searchDialog = dialog
        dialog.show()
    }

    private fun jumpToMessage(messageId: String) {
        val auth = token ?: return
        val c = ch ?: return
        if (msgs.any { it.id == messageId } && messageRowViews.containsKey(messageId)) {
            highlightAndScrollToMessage(messageId)
            return
        }
        val req = ++loadReq
        setStatus(act.getString(R.string.chat_loading_messages))
        act.lifecycleScope.launch {
            runCatching {
                BackspaceApi.getMessagesAround(
                    token = auth,
                    channelId = c.id,
                    messageId = messageId,
                    limit = ChatMessageListReducer.DEFAULT_AROUND_LIMIT,
                    dm = c.isDm,
                    channelOrigin = c.origin,
                )
            }.onSuccess { window ->
                if (req != loadReq || ch?.id != c.id || token != auth) return@onSuccess
                val reachesPresent = ChatMessageListReducer.aroundReachesPresent(
                    messages = window,
                    targetMessageId = messageId,
                    limit = ChatMessageListReducer.DEFAULT_AROUND_LIMIT,
                )
                detachedFromPresent = !reachesPresent
                detachedHasNewMessages = false
                msgs = window
                highlightedMessageId = messageId
                setStatus(null)
                renderDetachedBanner()
                render(scrollToMessageId = messageId)
                scheduleHighlightClear(messageId)
                if (reachesPresent) ackLatestIfAttached(c)
            }.onFailure { err ->
                if (req != loadReq || ch?.id != c.id || token != auth) return@onFailure
                setStatus(null)
                val statusCode = (err as? ApiHttpException)?.statusCode
                val msg = if (statusCode == 404) {
                    act.getString(R.string.chat_jump_not_found)
                } else {
                    err.message?.takeIf { it.isNotBlank() } ?: act.getString(R.string.chat_jump_failed)
                }
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun highlightAndScrollToMessage(messageId: String) {
        highlightedMessageId?.let { prev ->
            if (prev != messageId) messageRowViews[prev]?.background = null
        }
        highlightedMessageId = messageId
        val row = messageRowViews[messageId] ?: return
        row.background = act.box(0x387C6CF6, 10, C_ACCENT)
        scrollToMessageView(row)
        scheduleHighlightClear(messageId)
    }

    private fun scheduleHighlightClear(messageId: String) {
        highlightClearJob?.cancel()
        highlightClearJob = act.lifecycleScope.launch {
            kotlinx.coroutines.delay(1800L)
            if (highlightedMessageId == messageId) {
                highlightedMessageId = null
                messageRowViews[messageId]?.background = null
            }
        }
    }

    private fun scrollToMessageView(targetView: View) {
        scroll.post {
            var y = 0
            var current: View? = targetView
            while (current != null && current !== list) {
                y += current.top
                current = current.parent as? View
            }
            val centered = (y - ((scroll.height - targetView.height) / 2)).coerceAtLeast(0)
            scroll.smoothScrollTo(0, centered)
        }
    }

    private fun openMessageActionSheet(message: MessageItem) {
        val c = ch ?: return
        val current = msgs.firstOrNull { it.id == message.id } ?: message
        val uid = currentUserIdProvider()
        if (!ChatMessagePermissions.hasAnyLongPressAction(c, current, uid)) return
        actionDialog?.dismiss()
        val reactedByMe = current.reactions
            .filter { !uid.isNullOrBlank() && it.userId == uid }
            .mapTo(HashSet()) { it.emoji }
        lateinit var dialog: ChatMessageActionDialog
        dialog = ChatMessageActionDialog(
            context = act,
            message = current,
            canAddReaction = ChatMessagePermissions.canAddReaction(c, current),
            canReply = ChatMessagePermissions.canReply(c, current),
            canCopy = ChatMessagePermissions.canCopyText(current),
            canEdit = ChatMessagePermissions.canEdit(c, current, uid),
            canDelete = ChatMessagePermissions.canDelete(c, current, uid),
            reactedEmojis = reactedByMe,
            onQuickReaction = { emoji -> toggleReaction(current, emoji) },
            onOpenEmojiPicker = { openReactionPicker(current) },
            onReply = { setReplyTarget(current) },
            onCopy = { copyMessageText(current) },
            onEdit = { openEditMessageDialog(current) },
            onDelete = { confirmDeleteMessage(current) },
            onDismissed = {
                if (actionDialog === dialog) actionDialog = null
            },
        )
        actionDialog = dialog
        dialog.show()
    }

    private fun copyMessageText(message: MessageItem) {
        val content = message.content?.takeIf { it.isNotBlank() } ?: return
        val clipboard = act.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("message", content))
        android.widget.Toast.makeText(act, act.getString(R.string.chat_action_copied), android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun openReactionPicker(message: MessageItem) {
        val c = ch ?: return
        if (!ChatMessagePermissions.canAddReaction(c, message)) return
        reactionPickerDialog?.dismiss()
        lateinit var dialog: ChatReactionPickerDialog
        dialog = ChatReactionPickerDialog(
            context = act,
            onEmojiSelected = { emoji -> toggleReaction(message, emoji) },
            onDismissed = {
                if (reactionPickerDialog === dialog) reactionPickerDialog = null
            },
        )
        reactionPickerDialog = dialog
        dialog.show()
    }

    private fun toggleReaction(message: MessageItem, emoji: String) {
        val c = ch ?: return
        val latest = msgs.firstOrNull { it.id == message.id } ?: message
        val uid = currentUserIdProvider()
        when (ChatMessagePermissions.reactionToggleAction(c, latest, emoji, uid)) {
            ReactionToggleAction.BLOCKED -> return
            ReactionToggleAction.REMOVE -> {
                reactionInFlight.clear(latest.id, emoji)
                if (!onSendReactionRemove(latest.id, emoji)) {
                    android.widget.Toast.makeText(act, act.getString(R.string.chat_reaction_unavailable), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            ReactionToggleAction.ADD -> {
                val now = System.currentTimeMillis()
                if (reactionInFlight.isInFlight(latest.id, emoji, now)) return
                if (onSendReactionAdd(latest.id, emoji)) {
                    reactionInFlight.markSent(latest.id, emoji, now)
                } else {
                    android.widget.Toast.makeText(act, act.getString(R.string.chat_reaction_unavailable), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showReactorsDialog(group: ReactionGroup) {
        val namesText = group.reactorNames.joinToString("\n")
        androidx.appcompat.app.AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.chat_reaction_reactors_title, group.emoji, group.count))
            .setMessage(namesText)
            .setPositiveButton(act.getString(R.string.common_close), null)
            .show()
    }

    private fun openEditMessageDialog(message: MessageItem) {
        val auth = token ?: return
        val c = ch ?: return
        if (!ChatMessagePermissions.canEdit(c, message, currentUserIdProvider())) return
        editDialog?.dismiss()
        editingMessageId = message.id
        lateinit var dialog: ChatMessageEditDialog
        dialog = ChatMessageEditDialog(
            context = act,
            originalContent = message.content.orEmpty(),
            onSave = { newContent ->
                dialog.setBusy(true)
                act.lifecycleScope.launch {
                    runCatching {
                        BackspaceApi.editMessage(
                            token = auth,
                            messageId = message.id,
                            content = newContent,
                            dm = c.isDm,
                            channelOrigin = c.origin,
                        )
                    }.onSuccess { updated ->
                        if (ch?.id != c.id || token != auth) return@onSuccess
                        msgs = ChatMessageListReducer.applyMessageUpdated(msgs, updated)
                        if (replyTarget?.id == updated.id) {
                            replyTarget = updated
                            renderReplyBanner()
                        }
                        dialog.dismiss()
                        if (editDialog === dialog) {
                            editDialog = null
                            editingMessageId = null
                        }
                        render(preserveScroll = true)
                    }.onFailure { err ->
                        if (ch?.id != c.id || token != auth) return@onFailure
                        val errText = err.message?.takeIf { it.isNotBlank() } ?: act.getString(R.string.chat_edit_failed)
                        if (dialog.isShowing) {
                            dialog.setBusy(false)
                            dialog.showError(errText)
                        } else {
                            setStatus(errText)
                        }
                    }
                }
            },
            onDismissed = {
                if (editDialog === dialog) {
                    editDialog = null
                    editingMessageId = null
                }
            },
        )
        editDialog = dialog
        dialog.show()
    }

    private fun confirmDeleteMessage(message: MessageItem) {
        val auth = token ?: return
        val c = ch ?: return
        if (!ChatMessagePermissions.canDelete(c, message, currentUserIdProvider())) return
        deleteConfirmDialog?.dismiss()
        val preview = ChatMessageListReducer.replyPreviewSnippet(
            content = message.content,
            hasAttachments = message.attachments.isNotEmpty(),
            attachmentFallback = act.getString(R.string.chat_reply_attachment_fallback),
            emptyFallback = "",
            maxLength = 100,
        )
        val body = if (preview.isNotEmpty()) {
            act.getString(R.string.chat_delete_confirm_with_preview, preview)
        } else {
            act.getString(R.string.chat_delete_confirm_body)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(act)
            .setTitle(act.getString(R.string.chat_delete_confirm_title))
            .setMessage(body)
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .setPositiveButton(act.getString(R.string.chat_delete_confirm_action), null)
            .show()
        deleteConfirmDialog = dialog
        dialog.setOnDismissListener {
            if (deleteConfirmDialog === dialog) deleteConfirmDialog = null
        }
        val confirmBtn = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        confirmBtn.setTextColor(0xFFFDA4AF.toInt())
        confirmBtn.setOnClickListener {
            confirmBtn.isEnabled = false
            act.lifecycleScope.launch {
                val result = runCatching {
                    BackspaceApi.deleteMessage(
                        token = auth,
                        messageId = message.id,
                        dm = c.isDm,
                        channelOrigin = c.origin,
                    )
                }
                if (ch?.id != c.id || token != auth) return@launch
                val alreadyGone = (result.exceptionOrNull() as? ApiHttpException)?.statusCode == 404
                if (result.isSuccess || alreadyGone) {
                    dialog.dismiss()
                    if (replyTarget?.id == message.id) setReplyTarget(null)
                    msgs = ChatMessageListReducer.applyMessageDeleted(msgs, message.id)
                    render(preserveScroll = true)
                } else {
                    confirmBtn.isEnabled = true
                    val errText = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: act.getString(R.string.chat_delete_failed)
                    android.widget.Toast.makeText(act, errText, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun cancelThumbnailLoads() {
        renderImageGen++
        val toCancel = thumbnailLoadJobs.toList()
        thumbnailLoadJobs.clear()
        toCancel.forEach { it.cancel() }
    }

    private fun toggleAttachMenu() {
        if (attachMenuPopup?.isShowing == true) {
            dismissAttachMenu()
            return
        }
        val c = ch ?: return
        if (sending || !c.canAttachFiles()) {
            setStatus(act.getString(R.string.chat_attach_no_permission))
            return
        }
        showAttachMenu()
    }

    private fun buildAttachMenuItem(
        labelText: String,
        descText: String,
        onClick: () -> Unit,
    ): TextView = TextView(act).apply {
        text = labelText
        textSize = 14f
        setTextColor(C_TEXT)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minWidth = act.dp(120)
        minimumWidth = act.dp(120)
        minHeight = act.dp(42)
        minimumHeight = act.dp(42)
        setPadding(act.dp(14), act.dp(10), act.dp(14), act.dp(10))
        background = RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x30C4B5FD),
            act.box(Color.TRANSPARENT, 10),
            act.box(Color.WHITE, 10),
        )
        isClickable = true
        isFocusable = true
        contentDescription = descText
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: android.view.accessibility.AccessibilityNodeInfo,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        setOnClickListener {
            dismissAttachMenu()
            onClick()
        }
    }

    private fun showAttachMenu() {
        dismissAttachMenu()
        val menuView = LinearLayout(act).apply {
            orientation = VERTICAL
            background = act.box(0xFF222230.toInt(), 14, 0xFF3E3A58.toInt())
            setPadding(act.dp(6), act.dp(6), act.dp(6), act.dp(6))
            addView(
                buildAttachMenuItem(
                    labelText = act.getString(R.string.chat_attach_photo),
                    descText = act.getString(R.string.chat_attach_photo_desc),
                    onClick = ::launchPhotoPicker,
                ),
                LayoutParams(-1, -2),
            )
            addView(
                View(act).apply { setBackgroundColor(0xFF302E44.toInt()) },
                LayoutParams(-1, act.dp(1).coerceAtLeast(1)).apply {
                    marginStart = act.dp(6)
                    marginEnd = act.dp(6)
                },
            )
            addView(
                buildAttachMenuItem(
                    labelText = act.getString(R.string.chat_attach_file),
                    descText = act.getString(R.string.chat_attach_file_desc),
                    onClick = ::launchDocumentPicker,
                ),
                LayoutParams(-1, -2),
            )
        }
        menuView.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val anchorLoc = IntArray(2)
        attachBtn.getLocationInWindow(anchorLoc)
        val windowWidth = act.window?.decorView?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val pos = ChatImageAttachments.computePopupAboveAnchor(
            anchorX = anchorLoc[0],
            anchorY = anchorLoc[1],
            anchorWidth = attachBtn.width,
            popupWidth = menuView.measuredWidth,
            popupHeight = menuView.measuredHeight,
            windowWidth = windowWidth,
            gapPx = act.dp(6),
            marginPx = act.dp(10),
            isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL,
        )
        val popup = PopupWindow(
            menuView,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            isTouchable = true
            isClippingEnabled = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            elevation = act.dp(10).toFloat()
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        popup.setOnDismissListener {
            if (attachMenuPopup === popup) attachMenuPopup = null
        }
        attachMenuPopup = popup
        runCatching {
            popup.showAtLocation(attachBtn, Gravity.NO_GRAVITY, pos.x, pos.y)
        }.onFailure {
            attachMenuPopup = null
        }
    }

    private fun launchPhotoPicker() {
        val auth = token ?: return
        val c = ch ?: return
        if (sending || !c.canAttachFiles()) {
            setStatus(act.getString(R.string.chat_attach_no_permission))
            return
        }
        val reqId = ++pickerReq
        pendingPicker = PendingPickerContext(
            reqId = reqId,
            sessionGen = draftSessionGen,
            channelId = c.id,
            token = auth,
            origin = c.origin,
            imagesOnly = true,
        )
        val request = PickVisualMediaRequest.Builder()
            .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly)
            .build()
        val launched = runCatching { photoPicker.launch(request) }.isSuccess ||
            runCatching { documentPicker.launch(arrayOf("image/*")) }.isSuccess
        if (!launched) {
            pendingPicker = null
            setStatus(act.getString(R.string.chat_attach_picker_unavailable))
        }
    }

    private fun launchDocumentPicker() {
        val auth = token ?: return
        val c = ch ?: return
        if (sending || !c.canAttachFiles()) {
            setStatus(act.getString(R.string.chat_attach_no_permission))
            return
        }
        val reqId = ++pickerReq
        pendingPicker = PendingPickerContext(
            reqId = reqId,
            sessionGen = draftSessionGen,
            channelId = c.id,
            token = auth,
            origin = c.origin,
            imagesOnly = false,
        )
        val launched = runCatching { documentPicker.launch(arrayOf("*/*")) }.isSuccess
        if (!launched) {
            pendingPicker = null
            setStatus(act.getString(R.string.chat_attach_picker_unavailable))
        }
    }

    private fun onDocumentsPicked(uris: List<Uri>) {
        val expected = pendingPicker
        pendingPicker = null
        if (expected == null || uris.isEmpty()) return
        val current = ch ?: return
        val auth = token ?: return
        if (expected.reqId != pickerReq ||
            expected.sessionGen != draftSessionGen ||
            visibility != VISIBLE ||
            current.id != expected.channelId ||
            current.origin != expected.origin ||
            auth != expected.token ||
            !current.canAttachFiles() ||
            sending
        ) {
            return
        }
        setStatus(null)
        uris.forEach { uri -> stagePickedDocument(uri, auth, current, expected.sessionGen, expected.imagesOnly) }
    }

    private fun stagePickedDocument(
        uri: Uri,
        auth: String,
        target: ChannelItem,
        sessionGen: Int,
        imagesOnly: Boolean,
    ) {
        act.lifecycleScope.launch {
            val inspected = runCatching { BackspaceApi.inspectPickedDocument(act.contentResolver, uri) }
            if (sessionGen != draftSessionGen ||
                visibility != VISIBLE ||
                ch?.id != target.id ||
                ch?.origin != target.origin ||
                token != auth ||
                ch?.canAttachFiles() != true
            ) {
                return@launch
            }
            inspected.onSuccess { info ->
                if (imagesOnly && !ChatImageAttachments.isPickedImageFile(info.mimeType, info.displayName)) {
                    setStatus(act.getString(R.string.chat_attach_photo_only))
                    return@onSuccess
                }
                val draft = DraftAttachment(
                    localId = UUID.randomUUID().toString(),
                    uriString = uri.toString(),
                    displayName = info.displayName,
                    mimeType = info.mimeType,
                    sizeBytes = info.sizeBytes,
                    status = DraftAttachmentStatus.UPLOADING,
                )
                draftAttachments.add(draft)
                renderDraftAttachments()
                syncComposerControls()
                startDraftUpload(draft.localId, auth, target, sessionGen)
            }.onFailure { err ->
                setStatus(err.message ?: act.getString(R.string.api_attachment_read_failed))
            }
        }
    }

    private fun startDraftUpload(localId: String, auth: String, target: ChannelItem, sessionGen: Int) {
        val initial = draftAttachments.firstOrNull { it.localId == localId } ?: return
        uploadJobs.remove(localId)?.cancel()
        val resumeUrl = initial.tusUploadUrl.takeIf { initial.canResume }
        updateDraft(localId) {
            it.copy(
                status = DraftAttachmentStatus.UPLOADING,
                errorMessage = null,
                uploadedBytes = if (resumeUrl != null) it.uploadedBytes else 0L,
            )
        }
        renderDraftAttachments()
        syncComposerControls()
        val job = act.lifecycleScope.launch {
            try {
                val uploaded = BackspaceApi.uploadChatAttachment(
                    token = auth,
                    resolver = act.contentResolver,
                    uri = Uri.parse(initial.uriString),
                    displayName = initial.displayName,
                    mimeType = initial.mimeType,
                    sizeBytes = initial.sizeBytes,
                    channelOrigin = target.origin,
                    existingUploadUrl = resumeUrl,
                    onUploadCreated = { uploadUrl ->
                        act.runOnUiThread {
                            if (sessionGen == draftSessionGen && ch?.id == target.id && token == auth) {
                                updateDraft(localId) { it.copy(tusUploadUrl = uploadUrl, canResume = true) }
                            }
                        }
                    },
                    onProgress = { loaded, total ->
                        act.runOnUiThread {
                            if (sessionGen == draftSessionGen && ch?.id == target.id && token == auth) {
                                val prev = draftAttachments.firstOrNull { it.localId == localId }
                                if (prev != null && prev.status == DraftAttachmentStatus.UPLOADING) {
                                    val prevPct = ChatAttachmentDraftPolicy.progressPercent(prev)
                                    val next = prev.copy(
                                        uploadedBytes = loaded,
                                        sizeBytes = if (total >= 0L) total else prev.sizeBytes,
                                    )
                                    val nextPct = ChatAttachmentDraftPolicy.progressPercent(next)
                                    updateDraft(localId) { next }
                                    if (nextPct != prevPct) renderDraftAttachments()
                                }
                            }
                        }
                    },
                )
                if (sessionGen != draftSessionGen || ch?.id != target.id || token != auth) return@launch
                uploadJobs.remove(localId)
                if (updateDraft(localId) {
                        it.copy(
                            status = DraftAttachmentStatus.UPLOADED,
                            uploadedBytes = uploaded.size,
                            sizeBytes = uploaded.size,
                            uploaded = uploaded,
                            errorMessage = null,
                            canResume = false,
                        )
                    }
                ) {
                    renderDraftAttachments()
                    syncComposerControls()
                    if (!ChatAttachmentDraftPolicy.hasFailed(draftAttachments)) setStatus(null)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (sessionGen != draftSessionGen || ch?.id != target.id || token != auth) return@launch
                uploadJobs.remove(localId)
                val permanent = (err as? TusUploadException)?.permanent == true
                val message = err.message?.takeIf { it.isNotBlank() }
                    ?: act.getString(R.string.chat_attachment_upload_failed)
                if (updateDraft(localId) {
                        it.copy(
                            status = DraftAttachmentStatus.FAILED,
                            errorMessage = message,
                            tusUploadUrl = if (permanent) null else it.tusUploadUrl,
                            canResume = !permanent && !it.tusUploadUrl.isNullOrBlank(),
                        )
                    }
                ) {
                    renderDraftAttachments()
                    syncComposerControls()
                    setStatus(message)
                }
            }
        }
        uploadJobs[localId] = job
    }

    private fun retryDraftAttachment(localId: String) {
        if (sending) return
        val auth = token ?: return
        val c = ch ?: return
        if (!c.canAttachFiles()) {
            setStatus(act.getString(R.string.chat_attach_no_permission))
            return
        }
        val draft = draftAttachments.firstOrNull { it.localId == localId } ?: return
        if (draft.status != DraftAttachmentStatus.FAILED) return
        setStatus(null)
        startDraftUpload(localId, auth, c, draftSessionGen)
    }

    private fun removeDraftAttachment(localId: String) {
        if (sending) return
        val idx = draftAttachments.indexOfFirst { it.localId == localId }
        if (idx < 0) return
        val draft = draftAttachments.removeAt(idx)
        val activeJob = uploadJobs.remove(localId)
        if (activeJob != null && activeJob.isActive) {
            activeJob.cancel()
        } else if (draft.uploaded == null && !draft.tusUploadUrl.isNullOrBlank()) {
            val auth = token
            val origin = ch?.origin
            val tusUrl = draft.tusUploadUrl
            if (auth != null) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    BackspaceApi.abortChatAttachmentUpload(auth, tusUrl, channelOrigin = origin)
                }
            }
        }
        renderDraftAttachments()
        syncComposerControls()
        if (!ChatAttachmentDraftPolicy.hasFailed(draftAttachments)) setStatus(null)
    }

    private fun clearDraftAttachments() {
        draftSessionGen++
        pickerReq++
        pendingPicker = null
        val prevToken = token
        val prevOrigin = ch?.origin
        val activeIds = uploadJobs.keys.toSet()
        uploadJobs.values.forEach { it.cancel() }
        uploadJobs.clear()
        if (prevToken != null) {
            draftAttachments.forEach { draft ->
                if (draft.localId !in activeIds && draft.uploaded == null && !draft.tusUploadUrl.isNullOrBlank()) {
                    val tusUrl = draft.tusUploadUrl
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        BackspaceApi.abortChatAttachmentUpload(prevToken, tusUrl, channelOrigin = prevOrigin)
                    }
                }
            }
        }
        draftAttachments.clear()
        renderDraftAttachments()
        syncComposerControls()
    }

    private fun updateDraft(localId: String, transform: (DraftAttachment) -> DraftAttachment): Boolean {
        val idx = draftAttachments.indexOfFirst { it.localId == localId }
        if (idx < 0) return false
        draftAttachments[idx] = transform(draftAttachments[idx])
        return true
    }

    private fun renderDraftAttachments() {
        draftAttachmentsRow.removeAllViews()
        val canShow = ch?.canAttachFiles() == true && draftAttachments.isNotEmpty()
        draftAttachmentsScroll.visibility = if (canShow) VISIBLE else GONE
        if (!canShow) return
        draftAttachments.forEachIndexed { idx, draft ->
            val isFailed = draft.status == DraftAttachmentStatus.FAILED
            val isReady = draft.status == DraftAttachmentStatus.UPLOADED
            val chipFill = when {
                isFailed -> 0xFF2B1A22.toInt()
                isReady -> 0xFF232136.toInt()
                else -> C_SURF
            }
            val chipStroke = when {
                isFailed -> 0xFF66303E.toInt()
                isReady -> 0xFF4A3F7A.toInt()
                else -> C_BORDER
            }
            val sizeText = ChatAttachmentDraftPolicy.formatFileSize(draft.sizeBytes)
            val subText = when (draft.status) {
                DraftAttachmentStatus.UPLOADING -> {
                    val pct = ChatAttachmentDraftPolicy.progressPercent(draft)
                    if (sizeText.isNotEmpty()) {
                        act.getString(R.string.chat_attachment_uploading_size_pct, sizeText, pct)
                    } else {
                        act.getString(R.string.chat_attachment_uploading_pct, pct)
                    }
                }
                DraftAttachmentStatus.UPLOADED -> {
                    if (sizeText.isNotEmpty()) {
                        act.getString(R.string.chat_attachment_ready_size, sizeText)
                    } else {
                        act.getString(R.string.chat_attachment_ready)
                    }
                }
                DraftAttachmentStatus.FAILED -> draft.errorMessage ?: act.getString(R.string.chat_attachment_upload_failed)
            }
            val subColor = when (draft.status) {
                DraftAttachmentStatus.UPLOADING -> C_LAVENDER
                DraftAttachmentStatus.UPLOADED -> 0xFF86EFAC.toInt()
                DraftAttachmentStatus.FAILED -> 0xFFFDA4AF.toInt()
            }
            val infoCol = LinearLayout(act).apply {
                orientation = VERTICAL
                addView(act.label(draft.displayName, 12.5f, C_TEXT, true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    maxWidth = act.dp(156)
                })
                addView(act.label(subText, 11f, subColor).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = act.dp(156)
                }, LayoutParams(-2, -2).apply { topMargin = act.dp(1) })
            }
            val chip = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = act.box(chipFill, 12, chipStroke)
                setPadding(act.dp(10), act.dp(6), act.dp(6), act.dp(6))
                addView(infoCol, LayoutParams(-2, -2))
            }
            if (isFailed) {
                val retryChipBtn = act.actionBtn(act.getString(R.string.common_retry), 0xFF3A2430.toInt()) {
                    retryDraftAttachment(draft.localId)
                }.apply {
                    textSize = 11.5f
                    setTextColor(0xFFFDA4AF.toInt())
                    background = act.box(0xFF3A2430.toInt(), 8, 0xFF66303E.toInt())
                    minWidth = act.dp(36)
                    minimumWidth = act.dp(36)
                    minHeight = act.dp(32)
                    minimumHeight = act.dp(32)
                    setPadding(act.dp(8), act.dp(4), act.dp(8), act.dp(4))
                    isEnabled = !sending
                    contentDescription = act.getString(R.string.chat_attachment_retry_desc, draft.displayName)
                }
                chip.addView(retryChipBtn, LayoutParams(-2, -2).apply { marginStart = act.dp(6) })
            }
            val removeChipBtn = act.actionBtn("×", Color.TRANSPARENT) {
                removeDraftAttachment(draft.localId)
            }.apply {
                textSize = 15f
                setTextColor(if (isFailed) 0xFFFDA4AF.toInt() else C_MUTED)
                background = act.box(0x22FFFFFF, 8)
                minWidth = act.dp(32)
                minimumWidth = act.dp(32)
                minHeight = act.dp(32)
                minimumHeight = act.dp(32)
                setPadding(act.dp(6), act.dp(2), act.dp(6), act.dp(2))
                isEnabled = !sending
                contentDescription = act.getString(
                    if (draft.status == DraftAttachmentStatus.UPLOADING) {
                        R.string.chat_attachment_cancel_desc
                    } else {
                        R.string.chat_attachment_remove_desc
                    },
                    draft.displayName,
                )
            }
            chip.addView(removeChipBtn, LayoutParams(-2, -2).apply { marginStart = act.dp(6) })
            draftAttachmentsRow.addView(chip, LayoutParams(-2, -2).apply {
                if (idx > 0) marginStart = act.dp(8)
            })
        }
    }

    private fun renderNotificationButton() {
        val c = ch ?: return
        notifBtn.isEnabled = notifLoaded && !notifSaving
        if (!notifLoaded) {
            notifBtn.text = act.getString(R.string.chat_notif_loading)
            notifBtn.setTextColor(C_MUTED)
            notifBtn.background = act.box(C_SURF, 10, C_BORDER)
            notifBtn.contentDescription = act.getString(R.string.chat_notif_loading_desc)
            return
        }
        if (c.type == "dm") {
            val on = !dmNotifMuted
            notifBtn.text = act.getString(if (notifSaving) R.string.chat_notif_saving else if (on) R.string.chat_notif_on else R.string.chat_notif_off)
            notifBtn.setTextColor(if (on) C_TEXT else 0xFFFDA4AF.toInt())
            notifBtn.background = act.box(if (on) 0xFF302951.toInt() else 0xFF2B1A22.toInt(), 10, if (on) C_ACCENT else 0xFF66303E.toInt())
            val targetLabel = act.getString(if (isGroupDm) R.string.common_group_dm else R.string.chat_notif_this_dm)
            notifBtn.contentDescription = act.getString(if (on) R.string.chat_notif_dm_on_desc else R.string.chat_notif_dm_off_desc, targetLabel)
        } else {
            val effectiveLevel = channelNotifLevel ?: spaceNotifLevel
            val effectiveMuted = channelNotifMuted || spaceNotifMuted
            val isOff = effectiveMuted || effectiveLevel == "nothing"
            val isAll = !isOff && effectiveLevel == "all"
            notifBtn.text = act.getString(when {
                notifSaving -> R.string.chat_notif_saving
                isOff -> R.string.chat_notif_off
                isAll -> R.string.chat_notif_on
                else -> R.string.chat_notif_mentions
            })
            notifBtn.setTextColor(when {
                isOff -> 0xFFFDA4AF.toInt()
                isAll -> C_TEXT
                else -> C_LAVENDER
            })
            notifBtn.background = act.box(
                when {
                    isOff -> 0xFF2B1A22.toInt()
                    isAll -> 0xFF302951.toInt()
                    else -> C_SURF
                },
                10,
                when {
                    isOff -> 0xFF66303E.toInt()
                    isAll -> C_ACCENT
                    else -> 0xFF453C6B.toInt()
                },
            )
            notifBtn.contentDescription = act.getString(when {
                isOff -> R.string.chat_notif_channel_off_desc
                isAll -> R.string.chat_notif_channel_all_desc
                else -> R.string.chat_notif_channel_mentions_desc
            })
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
                        val muted = dmSetting?.isMutedAt(now) == true
                        dmNotifMuted = muted
                        dmNotifMutedUntil = if (muted) dmSetting?.mutedUntil else null
                    } else {
                        val spaceSetting = sid?.let { id -> snapshot.settings.firstOrNull { it.spaceId == id && it.channelId == null } }
                        val chanSetting = snapshot.settings.firstOrNull { it.channelId == c.id }
                        spaceNotifLevel = spaceSetting?.level ?: "mentions"
                        channelNotifLevel = chanSetting?.level
                        val cMuted = chanSetting?.isMutedAt(now) == true
                        channelNotifMuted = cMuted
                        channelNotifMutedUntil = if (cMuted) chanSetting?.mutedUntil else null
                        val sMuted = spaceSetting?.isMutedAt(now) == true
                        spaceNotifMuted = sMuted
                        spaceNotifMutedUntil = if (sMuted) spaceSetting?.mutedUntil else null
                    }
                    notifLoaded = true
                    renderNotificationButton()
                }
                .onFailure {
                    if (req != notifReq || ch?.id != c.id || token != auth) return@onFailure
                    notifLoaded = false
                    notifBtn.text = act.getString(R.string.chat_notif_error)
                    notifBtn.setTextColor(0xFFFDA4AF.toInt())
                    notifBtn.background = act.box(0xFF2B1A22.toInt(), 10, 0xFF66303E.toInt())
                    notifBtn.isEnabled = true
                    notifBtn.contentDescription = act.getString(R.string.chat_notif_error_desc)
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
        notifDialog?.dismiss()
        lateinit var dialog: ChatNotificationDialog
        dialog = if (c.type == "dm") {
            ChatNotificationDialog(
                context = act,
                kind = if (isGroupDm) ChatNotificationDialog.Kind.GROUP_DM else ChatNotificationDialog.Kind.DM,
                targetName = c.name,
                initialMuted = dmNotifMuted,
                initialMutedUntil = dmNotifMutedUntil,
                onSaveDm = { mute -> saveDmNotificationSetting(auth, c, mute, dialog) },
            )
        } else {
            val sid = spaceId
            ChatNotificationDialog(
                context = act,
                kind = if (c.isText) ChatNotificationDialog.Kind.TEXT_CHANNEL else ChatNotificationDialog.Kind.VOICE_CHANNEL,
                targetName = c.name,
                initialLevel = channelNotifLevel,
                spaceDefaultLevel = spaceNotifLevel,
                initialMuted = channelNotifMuted,
                initialMutedUntil = channelNotifMutedUntil,
                initialSpaceMuted = spaceNotifMuted,
                initialSpaceMutedUntil = spaceNotifMutedUntil,
                canUnmuteSpace = sid != null,
                onSaveChannel = { level, mute, includeMute -> saveChannelNotificationSetting(auth, c, level, mute, includeMute, dialog) },
                onUnmuteSpace = { if (sid != null) unmuteParentSpace(auth, sid, c, dialog) },
            )
        }
        notifDialog = dialog
        dialog.show()
    }

    private fun saveDmNotificationSetting(auth: String, c: ChannelItem, mute: String?, dialog: ChatNotificationDialog) {
        if (mute == null) onEnsureNotificationPermission()
        notifSaving = true
        dialog.setBusy(true)
        renderNotificationButton()
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.updateDmNotificationSetting(auth, c.id, mute = mute) }
                .onSuccess { updated ->
                    if (ch?.id != c.id || token != auth) return@onSuccess
                    val muted = updated.isMutedAt(System.currentTimeMillis())
                    dmNotifMuted = muted
                    dmNotifMutedUntil = if (muted) updated.mutedUntil else null
                    notifSaving = false
                    renderNotificationButton()
                    dialog.dismiss()
                    if (notifDialog === dialog) notifDialog = null
                    val msg = act.getString(when {
                        !muted -> if (isGroupDm) R.string.chat_dm_notif_enabled_group else R.string.chat_dm_notif_enabled
                        mute == "1h" -> if (isGroupDm) R.string.chat_dm_notif_muted_1h_group else R.string.chat_dm_notif_muted_1h
                        mute == "8h" -> if (isGroupDm) R.string.chat_dm_notif_muted_8h_group else R.string.chat_dm_notif_muted_8h
                        mute == "24h" -> if (isGroupDm) R.string.chat_dm_notif_muted_24h_group else R.string.chat_dm_notif_muted_24h
                        else -> if (isGroupDm) R.string.chat_dm_notif_muted_group else R.string.chat_dm_notif_muted
                    })
                    android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    if (ch?.id != c.id || token != auth) return@onFailure
                    notifSaving = false
                    renderNotificationButton()
                    val errMsg = err.message ?: act.getString(R.string.chat_notif_save_failed)
                    if (dialog.isShowing) {
                        dialog.setBusy(false)
                        dialog.showError(errMsg)
                    } else {
                        android.widget.Toast.makeText(act, errMsg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
        }
    }

    private fun saveChannelNotificationSetting(
        auth: String,
        c: ChannelItem,
        level: String?,
        mute: String?,
        includeMute: Boolean,
        dialog: ChatNotificationDialog,
    ) {
        val effectiveLevel = level ?: spaceNotifLevel
        val willBeMuted = if (includeMute) mute != null else channelNotifMuted
        if (!willBeMuted && effectiveLevel != "nothing") onEnsureNotificationPermission()
        notifSaving = true
        dialog.setBusy(true)
        renderNotificationButton()
        act.lifecycleScope.launch {
            val result = runCatching {
                BackspaceApi.updateChannelNotificationSetting(
                    token = auth,
                    channelId = c.id,
                    level = level,
                    includeLevel = true,
                    mute = mute,
                    includeMute = includeMute,
                )
            }
            if (ch?.id != c.id || token != auth) return@launch
            result.onSuccess { updated ->
                val cMuted = updated.isMutedAt(System.currentTimeMillis())
                channelNotifMuted = cMuted
                channelNotifMutedUntil = if (cMuted) updated.mutedUntil else null
                channelNotifLevel = updated.level
                notifSaving = false
                renderNotificationButton()
                dialog.dismiss()
                if (notifDialog === dialog) notifDialog = null
                val resolvedLevel = channelNotifLevel ?: spaceNotifLevel
                val msg = act.getString(when {
                    cMuted && mute == "1h" -> R.string.chat_channel_notif_muted_1h
                    cMuted && mute == "8h" -> R.string.chat_channel_notif_muted_8h
                    cMuted && mute == "24h" -> R.string.chat_channel_notif_muted_24h
                    cMuted -> R.string.chat_channel_notif_muted
                    spaceNotifMuted -> R.string.chat_channel_notif_space_muted
                    resolvedLevel == "nothing" -> R.string.chat_channel_notif_muted
                    resolvedLevel == "all" -> R.string.chat_channel_notif_all
                    channelNotifLevel == null -> R.string.chat_channel_notif_default
                    else -> R.string.chat_channel_notif_mentions
                })
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                notifSaving = false
                renderNotificationButton()
                val errMsg = err.message ?: act.getString(R.string.chat_channel_notif_save_failed)
                if (dialog.isShowing) {
                    dialog.setBusy(false)
                    dialog.showError(errMsg)
                } else {
                    android.widget.Toast.makeText(act, errMsg, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun unmuteParentSpace(auth: String, sid: String, c: ChannelItem, dialog: ChatNotificationDialog) {
        onEnsureNotificationPermission()
        notifSaving = true
        dialog.setBusy(true)
        renderNotificationButton()
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.updateSpaceNotificationSetting(auth, sid, mute = null, includeMute = true) }
                .onSuccess {
                    if (ch?.id != c.id || token != auth) return@onSuccess
                    spaceNotifMuted = false
                    spaceNotifMutedUntil = null
                    notifSaving = false
                    renderNotificationButton()
                    if (dialog.isShowing) {
                        dialog.setBusy(false)
                        dialog.onSpaceUnmuted()
                    }
                    android.widget.Toast.makeText(act, act.getString(R.string.chat_space_unmuted), android.widget.Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    if (ch?.id != c.id || token != auth) return@onFailure
                    notifSaving = false
                    renderNotificationButton()
                    val errMsg = err.message ?: act.getString(R.string.chat_space_unmute_failed)
                    if (dialog.isShowing) {
                        dialog.setBusy(false)
                        dialog.showError(errMsg)
                    } else {
                        android.widget.Toast.makeText(act, errMsg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
        }
    }
    private fun load(background: Boolean = false) {
        val auth = token ?: return; val c = ch ?: return; val req = ++loadReq
        if (!c.isDm && !c.can(ChannelItem.HISTORY)) { setStatus(act.getString(R.string.chat_no_history_permission)); render(); return }
        if (!background) { setStatus(act.getString(R.string.chat_loading_messages)); render(loading = true) }
        act.lifecycleScope.launch {
            runCatching { BackspaceApi.getMessages(auth, c.id, dm = c.type == "dm", channelOrigin = c.origin) }
                .onSuccess {
                    if (req == loadReq && ch?.id == c.id && token == auth) {
                        detachedFromPresent = false
                        detachedHasNewMessages = false
                        renderDetachedBanner()
                        msgs = it
                        if (!background || !ChatAttachmentDraftPolicy.hasFailed(draftAttachments)) setStatus(null)
                        render(preserveScroll = background)
                        ackLatestIfAttached(c)
                    }
                }
                .onFailure { if (req == loadReq && ch?.id == c.id && token == auth) { val m = it.message ?: act.getString(R.string.chat_load_messages_failed); setStatus(m); render(error = m, preserveScroll = background) } }
        }
    }
    private fun promptStickerName(onSave: (String) -> Unit) {
        val nameField = android.widget.EditText(act).apply {
            hint = act.getString(R.string.chat_sticker_name)
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(100))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(act)
            .setTitle(R.string.chat_sticker_name)
            .setView(nameField)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.chat_sticker_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val name = nameField.text.toString().trim()
                if (name.isBlank()) nameField.error = act.getString(R.string.chat_sticker_name)
                else {
                    dialog.dismiss()
                    onSave(name)
                }
            }
        }
        stickerDialog?.dismiss()
        stickerDialog = dialog
        dialog.show()
    }

    private fun saveSticker(auth: String, generation: Int, reopenPicker: Boolean = false, save: suspend () -> Unit) {
        if (token != auth || draftSessionGen != generation) return
        act.lifecycleScope.launch {
            try {
                save()
                if (token == auth && draftSessionGen == generation) {
                    android.widget.Toast.makeText(act, R.string.chat_sticker_saved, android.widget.Toast.LENGTH_SHORT).show()
                    if (reopenPicker) openStickerPicker()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (token == auth && draftSessionGen == generation) {
                    setStatus(error.message ?: act.getString(R.string.chat_sticker_save_failed))
                }
            }
        }
    }

    private fun openStickerPicker() {
        val auth = token ?: return
        val channel = ch ?: return
        if (sending || !channel.can(ChannelItem.SEND)) return
        val generation = draftSessionGen
        act.lifecycleScope.launch {
            val items = runCatching { BackspaceApi.listStickerTokens(auth) }
            if (token != auth || draftSessionGen != generation || ch?.id != channel.id) return@launch
            items.onSuccess { stickers ->
                stickerDialog?.dismiss()
                val builder = androidx.appcompat.app.AlertDialog.Builder(act)
                    .setTitle(R.string.chat_choose_sticker)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setNeutralButton(R.string.chat_sticker_add_photo) { _, _ ->
                        if (token == auth && draftSessionGen == generation) {
                            stickerDocumentRequest = auth to generation
                            stickerDocumentPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp", "image/gif"))
                        }
                    }
                if (stickers.isEmpty()) {
                    stickerDialog = builder.setMessage(R.string.chat_no_stickers).show()
                    return@onSuccess
                }
                val images = mutableListOf<kotlinx.coroutines.Job>()
                val list = LinearLayout(act).apply {
                    orientation = VERTICAL
                    setPadding(act.dp(8), act.dp(8), act.dp(8), act.dp(8))
                }
                val scroll = ScrollView(act).apply {
                    addView(list, ViewGroup.LayoutParams(-1, -2))
                }
                val dialog = builder.setView(scroll).create()
                stickers.chunked(3).forEach { row ->
                    list.addView(LinearLayout(act).apply {
                        row.forEach { (name, value) ->
                            val cell = LinearLayout(act).apply {
                                orientation = VERTICAL
                                gravity = Gravity.CENTER
                                contentDescription = name
                                isFocusable = true
                                setOnClickListener {
                                    dialog.dismiss()
                                    if (token == auth && draftSessionGen == generation && ch?.id == channel.id) send(value)
                                }
                            }
                            val image = android.widget.ImageView(act).apply {
                                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            }
                            cell.addView(image, LayoutParams(act.dp(56), act.dp(56)))
                            cell.addView(act.label(name, 11f, C_TEXT).apply {
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            }, LayoutParams(-1, -2))
                            addView(cell, LayoutParams(0, act.dp(82), 1f))
                            images.add(act.lifecycleScope.launch {
                                val bitmap = runCatching { BackspaceApi.loadSticker(value) }.getOrNull()
                                if (bitmap != null && dialog.isShowing) image.setImageBitmap(bitmap)
                            })
                        }
                        repeat(3 - row.size) { addView(View(act), LayoutParams(0, 0, 1f)) }
                    })
                }
                dialog.setOnDismissListener { images.forEach { it.cancel() } }
                stickerDialog = dialog
                dialog.show()
            }.onFailure { setStatus(act.getString(R.string.chat_sticker_load_failed)) }
        }
    }

    private fun send(sticker: String? = null) {
        val auth = token ?: return; val c = ch ?: return; if (!c.can(ChannelItem.SEND) || sending) return
        val rawText = sticker ?: input.text.toString()
        if (rawText.length > ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH) {
            setStatus(act.getString(R.string.chat_message_too_long, ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH))
            return
        }
        if (ChatAttachmentDraftPolicy.hasUploading(draftAttachments)) {
            setStatus(act.getString(R.string.chat_attachment_wait_upload))
            return
        }
        if (ChatAttachmentDraftPolicy.hasFailed(draftAttachments)) {
            setStatus(act.getString(R.string.chat_attachment_fix_failed))
            return
        }
        if (!ChatAttachmentDraftPolicy.canSendMessage(c, rawText, draftAttachments, sending)) return
        val text = rawText.trim()
        val attachmentIds = if (sticker == null) ChatAttachmentDraftPolicy.readyAttachmentIds(draftAttachments) else emptyList()
        val activeReply = replyTarget
        dismissAttachMenu()
        val req = ++sendReq; val gen = draftSessionGen; sending = true; syncChrome(c); setStatus(null)
        act.lifecycleScope.launch {
            runCatching {
                BackspaceApi.sendMessage(
                    token = auth,
                    channelId = c.id,
                    content = text,
                    dm = c.type == "dm",
                    attachmentIds = attachmentIds,
                    replyToId = activeReply?.id,
                    channelOrigin = c.origin,
                )
            }
                .onSuccess { s ->
                    if (req == sendReq && gen == draftSessionGen && ch?.id == c.id && token == auth) {
                        sending = false
                        if (sticker == null) {
                            input.text.clear()
                            draftAttachments.clear()
                        }
                        if (replyTarget?.id == activeReply?.id) setReplyTarget(null)
                        if (detachedFromPresent) {
                            syncChrome(c)
                            returnToLatestMessages()
                        } else {
                            if (msgs.none { it.id == s.id }) msgs = msgs + s
                            syncChrome(c)
                            render()
                            ackLatestIfAttached(c)
                        }
                    }
                }
                .onFailure { err ->
                    if (req == sendReq && gen == draftSessionGen && ch?.id == c.id && token == auth) {
                        sending = false
                        val errorCode = (err as? ApiHttpException)?.errorCode
                        if (activeReply != null && !ChatMessageListReducer.shouldRestoreReplyOnSendError(errorCode)) {
                            if (replyTarget?.id == activeReply.id) setReplyTarget(null)
                        }
                        if (attachmentIds.isNotEmpty() && ChatAttachmentDraftPolicy.isAttachmentInvalidError(errorCode)) {
                            val reuploadMsg = err.message?.takeIf { it.isNotBlank() }
                                ?: act.getString(R.string.chat_attachment_reupload_required)
                            for (i in draftAttachments.indices) {
                                val d = draftAttachments[i]
                                if (d.status == DraftAttachmentStatus.UPLOADED) {
                                    draftAttachments[i] = d.copy(
                                        status = DraftAttachmentStatus.FAILED,
                                        uploaded = null,
                                        tusUploadUrl = null,
                                        canResume = false,
                                        errorMessage = reuploadMsg,
                                    )
                                }
                            }
                        }
                        syncChrome(c)
                        val displayErr = if (errorCode == "reply_target_invalid") {
                            act.getString(R.string.chat_reply_target_invalid)
                        } else {
                            err.message ?: act.getString(R.string.chat_send_failed)
                        }
                        setStatus(displayErr)
                    }
                }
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
            .setTitle(invite.name.ifBlank { act.getString(R.string.chat_invite_title) })
            .setMessage(act.getString(R.string.chat_invite_confirm))
            .setNegativeButton(act.getString(R.string.common_cancel), null)
            .setNeutralButton(act.getString(R.string.chat_invite_open_web)) { _, _ -> openChatWebLink(act, joinUrl) }
            .setPositiveButton(act.getString(R.string.chat_invite_join), null)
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
                    android.widget.Toast.makeText(act, act.getString(R.string.chat_invite_joined), android.widget.Toast.LENGTH_SHORT).show()
                }.onFailure { dialog.setMessage(act.getString(R.string.chat_invite_join_failed)) }
            }
        }
    }

    private fun render(
        loading: Boolean = false,
        error: String? = null,
        preserveScroll: Boolean = false,
        scrollToMessageId: String? = null,
    ) {
        val priorScroll = scroll.scrollY.takeIf { preserveScroll && scrollToMessageId == null && scroll.canScrollVertically(1) }
        cancelThumbnailLoads()
        messageRowViews.clear()
        list.removeAllViews(); val c = ch ?: return
        val empty = when { loading && msgs.isEmpty() -> act.getString(R.string.chat_loading_messages_empty); error != null && msgs.isEmpty() -> error; msgs.isEmpty() -> when { !c.isDm && !c.can(ChannelItem.HISTORY) -> act.getString(R.string.chat_no_history_empty); c.can(ChannelItem.SEND) -> act.getString(R.string.chat_empty_can_send); else -> act.getString(R.string.chat_empty) }; else -> null }
        if (empty != null) { list.addView(act.label(empty, 13f, C_MUTED).apply { setPadding(act.dp(6), act.dp(14), act.dp(6), act.dp(6)) }); if (error != null) list.addView(act.actionBtn(act.getString(R.string.common_retry), C_SURF) { load() }, LayoutParams(-2, -2).apply { topMargin = act.dp(8) }); return }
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
            val hasReply = message.replyTo != null || !message.replyToId.isNullOrBlank()
            val continues = prior != null && !dayChanged && !hasReply && message.type != "system" && prior.type != "system" &&
                message.authorId != null && message.authorId == prior.authorId &&
                message.createdAt > 0 && prior.createdAt > 0 &&
                message.createdAt - prior.createdAt in 0L..60_000L
            if (!continues || group == null) group = addMessageGroup(message)
            appendMessage(group ?: return@forEach, message)
            previous = message
            previousDay = day
        }
        val jumpTarget = scrollToMessageId?.let { messageRowViews[it] }
        if (jumpTarget != null) {
            scrollToMessageView(jumpTarget)
        } else {
            scroll.post { if (priorScroll == null) scroll.fullScroll(View.FOCUS_DOWN) else scroll.scrollTo(0, priorScroll) }
        }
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
            val paletteEntry = AvatarPalette.resolve(
                id = message.authorId,
                name = message.authorName,
                avatarColor = message.authorAvatarColor,
            )
            background = AvatarPalette.avatarDrawable(paletteEntry, act.dp(14).toFloat())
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
        val sender = message.authorName.trim().ifEmpty { act.getString(R.string.common_unknown) }; val spaceName = invite.name.ifBlank { act.getString(R.string.chat_invite_title) }
        val initials = spaceName.trim().take(2).uppercase(Locale.ROOT).ifEmpty { "S" }
        val meta = listOfNotNull(invite.memberCount?.let { act.getString(R.string.chat_invite_members, it) }, invite.instance).joinToString(" · ")
        val r = act.dp(15).toFloat(); val stroke = act.dp(1).coerceAtLeast(1)
        val header = act.label(act.getString(R.string.chat_invite_header, sender), 11.5f, 0xFFC4B5FD.toInt(), true).apply {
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
        val action: View = if (invite.code != null) act.label(act.getString(R.string.chat_invite_join), 13.5f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; minHeight = act.dp(40); minWidth = act.dp(64); setPadding(act.dp(14), act.dp(8), act.dp(14), act.dp(8))
            background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x38FFFFFF), act.box(0xFF7C6CF6.toInt(), 10, 0xFF9385FA.toInt()), act.box(Color.WHITE, 10))
            isClickable = true; isFocusable = true; contentDescription = act.getString(R.string.chat_invite_join_desc, spaceName); setOnClickListener { openSpaceInvite(invite) }
        } else act.label(act.getString(R.string.chat_invite_unavailable), 12f, 0xFF8E8EA4.toInt(), true).apply {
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
            val card = buildInviteCard(message, invite)
            messageRowViews[message.id] = card
            group.addView(card, LayoutParams(-1, -2).apply { topMargin = act.dp(6); bottomMargin = act.dp(4) })
            return
        }
        val uid = currentUserIdProvider()
        val canLongPress = ChatMessagePermissions.hasAnyLongPressAction(ch, message, uid)
        val messageRow = LinearLayout(act).apply {
            orientation = VERTICAL
            setPadding(act.dp(4), act.dp(2), act.dp(4), act.dp(2))
            if (highlightedMessageId == message.id) {
                background = act.box(0x387C6CF6, 10, C_ACCENT)
            }
            if (canLongPress) {
                isLongClickable = true
                setOnLongClickListener {
                    openMessageActionSheet(message)
                    true
                }
            }
        }
        messageRowViews[message.id] = messageRow

        if (message.replyTo != null || !message.replyToId.isNullOrBlank()) {
            messageRow.addView(
                buildReplyQuoteHeader(message),
                LayoutParams(-1, -2).apply { topMargin = act.dp(2); bottomMargin = act.dp(4) },
            )
        }

        val sticker = message.content?.takeIf { BackspaceApi.stickerAsset(it) != null }
        if (sticker != null) {
            val picture = android.widget.ImageView(act).apply {
                contentDescription = act.getString(R.string.chat_choose_sticker)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            picture.setOnLongClickListener {
                val auth = token ?: return@setOnLongClickListener false
                val generation = draftSessionGen
                promptStickerName { name ->
                    saveSticker(auth, generation) { BackspaceApi.collectSticker(auth, sticker, name) }
                }
                true
            }
            messageRow.addView(picture, LayoutParams(act.dp(120), act.dp(120)))
            val generation = renderImageGen
            val job = act.lifecycleScope.launch {
                val bitmap = runCatching { BackspaceApi.loadSticker(sticker) }.getOrNull()
                if (generation == renderImageGen && bitmap != null) picture.setImageBitmap(bitmap)
            }
            picture.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) { job.cancel() }
            })
        }
        val text = when {
            sticker != null -> ""
            !message.content.isNullOrBlank() -> message.content
            message.attachments.isEmpty() -> act.getString(R.string.chat_no_content)
            else -> ""
        }
        if (text.isNotEmpty()) {
            messageRow.addView(act.label(text, 17f, C_TEXT).apply {
                setPadding(0, act.dp(3), 0, act.dp(3))
                configureMessageLinks(this)
                if (canLongPress) {
                    isLongClickable = true
                    setOnLongClickListener {
                        openMessageActionSheet(message)
                        true
                    }
                }
            })
        }
        if (message.edited) {
            messageRow.addView(act.label(act.getString(R.string.chat_edited), 11f, C_MUTED))
        }
        val auth = token
        val channelOrigin = ch?.origin
        val expectedChannelId = ch?.id
        val expectedGen = renderImageGen
        val downloadOrigin = runCatching {
            TusAttachmentUploader.resolveOrigin(channelOrigin, BuildConfig.BASE_URL).toString()
        }.getOrDefault(BuildConfig.BASE_URL)
        message.attachments.forEach { file ->
            val supportsInlineImage = ChatImageAttachments.isSupportedImageAttachment(
                attachment = file,
                sdkInt = android.os.Build.VERSION.SDK_INT,
            ) && ChatImageAttachments.thumbnailCandidateUrls(
                attachment = file,
                channelOrigin = channelOrigin,
                trustedSessionOrigin = BuildConfig.BASE_URL,
            ).isNotEmpty()
            if (supportsInlineImage) {
                messageRow.addView(
                    buildImageAttachmentView(
                        file = file,
                        auth = auth,
                        channelOrigin = channelOrigin,
                        downloadOrigin = downloadOrigin,
                        expectedChannelId = expectedChannelId,
                        expectedGen = expectedGen,
                        onLongPress = if (canLongPress) { { openMessageActionSheet(message) } } else null,
                    ),
                    LayoutParams(-2, -2).apply { topMargin = act.dp(6) },
                )
            } else {
                messageRow.addView(
                    buildNormalAttachmentButton(
                        file = file,
                        auth = auth,
                        downloadOrigin = downloadOrigin,
                        onLongPress = if (canLongPress) { { openMessageActionSheet(message) } } else null,
                    ),
                    LayoutParams(-2, -2).apply { topMargin = act.dp(4) },
                )
            }
        }

        val reactionGroups = ChatReactionReducer.groupReactions(
            reactions = message.reactions,
            currentUserId = uid,
            unknownLabel = act.getString(R.string.common_unknown),
        )
        if (reactionGroups.isNotEmpty()) {
            messageRow.addView(
                buildReactionsBar(message, reactionGroups),
                LayoutParams(-1, -2).apply { topMargin = act.dp(6); bottomMargin = act.dp(2) },
            )
        }

        group.addView(messageRow, LayoutParams(-1, -2))
    }

    private fun buildReplyQuoteHeader(message: MessageItem): View {
        val ref = message.replyTo
        val quoteRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = act.box(0xFF211F30.toInt(), 8, 0xFF36324C.toInt())
            setPadding(act.dp(8), act.dp(5), act.dp(8), act.dp(5))
        }
        quoteRow.addView(
            View(act).apply { background = act.box(C_LAVENDER, 2) },
            LayoutParams(act.dp(2).coerceAtLeast(2), act.dp(18)).apply { marginEnd = act.dp(7) },
        )
        if (ref != null) {
            val snippet = ChatMessageListReducer.replyPreviewSnippet(
                content = ref.content,
                hasAttachments = ref.hasAttachments,
                attachmentFallback = act.getString(R.string.chat_reply_attachment_fallback),
                emptyFallback = act.getString(R.string.chat_no_content),
                maxLength = 75,
            )
            quoteRow.addView(
                act.label("↩ ${ref.authorName}", 12f, C_LAVENDER, true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LayoutParams(-2, -2).apply { marginEnd = act.dp(6) },
            )
            quoteRow.addView(
                act.label(snippet, 12f, C_MUTED).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LayoutParams(0, -2, 1f),
            )
            quoteRow.isClickable = true
            quoteRow.isFocusable = true
            quoteRow.contentDescription = "${act.getString(R.string.chat_reply_jump_desc)}: ${ref.authorName} $snippet"
            quoteRow.setOnClickListener { jumpToMessage(ref.id) }
        } else {
            quoteRow.addView(
                act.label("↩ ${act.getString(R.string.chat_reply_deleted_original)}", 12f, C_MUTED).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LayoutParams(0, -2, 1f),
            )
        }
        return quoteRow
    }

    private fun buildReactionsBar(message: MessageItem, groups: List<ReactionGroup>): View {
        val c = ch
        val uid = currentUserIdProvider()
        val canAdd = ChatMessagePermissions.canAddReaction(c, message)
        val container = LinearLayout(act).apply {
            orientation = VERTICAL
        }
        val pills = mutableListOf<View>()
        groups.forEach { group ->
            val toggleAction = ChatMessagePermissions.reactionToggleAction(c, message, group.emoji, uid)
            val fill = if (group.reactedByMe) 0xFF302951.toInt() else C_SURF
            val stroke = if (group.reactedByMe) C_ACCENT else C_BORDER
            val countColor = if (group.reactedByMe) C_LAVENDER else C_TEXT
            val pill = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x30C4B5FD),
                    act.box(fill, 999, stroke),
                    act.box(Color.WHITE, 999),
                )
                setPadding(act.dp(9), act.dp(4), act.dp(9), act.dp(4))
                isClickable = toggleAction != ReactionToggleAction.BLOCKED
                isFocusable = true
                isLongClickable = true
                alpha = if (toggleAction == ReactionToggleAction.BLOCKED) 0.72f else 1f
                contentDescription = act.getString(
                    if (group.reactedByMe) R.string.chat_reaction_pill_mine_desc else R.string.chat_reaction_pill_desc,
                    group.emoji,
                    group.count,
                )
                addView(act.label(group.emoji, 14f, C_TEXT))
                addView(
                    act.label(group.count.toString(), 12.5f, countColor, true),
                    LayoutParams(-2, -2).apply { marginStart = act.dp(5) },
                )
                if (toggleAction != ReactionToggleAction.BLOCKED) {
                    setOnClickListener { toggleReaction(message, group.emoji) }
                }
                setOnLongClickListener {
                    showReactorsDialog(group)
                    true
                }
            }
            pills.add(pill)
        }
        if (canAdd) {
            val addPill = act.label("+", 14f, C_MUTED, true).apply {
                gravity = Gravity.CENTER
                background = RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x30C4B5FD),
                    act.box(C_SURF, 999, C_BORDER),
                    act.box(Color.WHITE, 999),
                )
                setPadding(act.dp(10), act.dp(4), act.dp(10), act.dp(4))
                isClickable = true
                isFocusable = true
                contentDescription = act.getString(R.string.chat_reaction_add_btn_desc)
                setOnClickListener { openReactionPicker(message) }
            }
            pills.add(addPill)
        }
        // Wrap pills across clean rows (up to 4 per row on compact phones)
        pills.chunked(4).forEachIndexed { rowIdx, rowPills ->
            val row = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            rowPills.forEachIndexed { idx, pill ->
                row.addView(pill, LayoutParams(-2, -2).apply { if (idx > 0) marginStart = act.dp(6) })
            }
            container.addView(row, LayoutParams(-1, -2).apply { if (rowIdx > 0) topMargin = act.dp(5) })
        }
        return container
    }

    private fun buildNormalAttachmentButton(
        file: ChatAttachment,
        auth: String?,
        downloadOrigin: String,
        onLongPress: (() -> Unit)? = null,
    ): View = act.actionBtn(act.getString(R.string.chat_download_attachment, file.originalName), C_SURF) {
        enqueueChatAttachment(
            context = act,
            serverUrl = downloadOrigin,
            filename = file.filename,
            title = file.originalName,
            authToken = auth,
            trustedOrigin = BuildConfig.BASE_URL,
        )
    }.apply {
        if (onLongPress != null) {
            isLongClickable = true
            setOnLongClickListener {
                onLongPress()
                true
            }
        }
    }

    private fun buildImageAttachmentView(
        file: ChatAttachment,
        auth: String?,
        channelOrigin: String?,
        downloadOrigin: String,
        expectedChannelId: String?,
        expectedGen: Int,
        onLongPress: (() -> Unit)? = null,
    ): View {
        val availableWidth = (resources.displayMetrics.widthPixels - act.dp(96)).coerceAtLeast(act.dp(140))
        val maxWidthPx = minOf(act.dp(240), availableWidth)
        val maxHeightPx = act.dp(220)
        val minWidthPx = act.dp(96).coerceAtMost(maxWidthPx)
        val minHeightPx = act.dp(64).coerceAtMost(maxHeightPx)
        val defaultWidthPx = act.dp(216).coerceAtMost(maxWidthPx)
        val defaultHeightPx = act.dp(152).coerceAtMost(maxHeightPx)
        val decodeMaxDim = maxOf(maxWidthPx, maxHeightPx).coerceIn(256, ChatImageAttachments.MAX_THUMBNAIL_DECODE_DIM)

        val initialBounds = ChatImageAttachments.computeThumbnailBounds(
            intrinsicWidth = file.width,
            intrinsicHeight = file.height,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            minWidthPx = minWidthPx,
            minHeightPx = minHeightPx,
            defaultWidthPx = defaultWidthPx,
            defaultHeightPx = defaultHeightPx,
        )

        val wrapper = FrameLayout(act)
        val imageView = ImageView(act).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = GONE
        }
        val loadingBox = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(act.dp(10), act.dp(8), act.dp(10), act.dp(8))
            addView(
                ProgressBar(act).apply {
                    isIndeterminate = true
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(C_LAVENDER)
                },
                LayoutParams(act.dp(16), act.dp(16)),
            )
            addView(
                act.label(act.getString(R.string.chat_image_loading), 11.5f, C_MUTED).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(act.dp(6), 0, 0, 0)
                },
                LayoutParams(-2, -2),
            )
        }

        var loadedThumb: Bitmap? = BackspaceApi.getCachedChatThumbnail(file, channelOrigin, decodeMaxDim)
        val thumbFrame = FrameLayout(act).apply {
            background = act.box(0xFF14141D.toInt(), 10)
            clipToOutline = true
            isClickable = true
            isFocusable = true
            contentDescription = act.getString(R.string.chat_image_preview_desc, file.originalName)
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: android.view.accessibility.AccessibilityNodeInfo,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
            addView(imageView, FrameLayout.LayoutParams(-1, -1))
            addView(loadingBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            setOnClickListener {
                openImagePreview(
                    file = file,
                    initialThumbnail = loadedThumb,
                    auth = auth,
                    channelOrigin = channelOrigin,
                    downloadOrigin = downloadOrigin,
                )
            }
            if (onLongPress != null) {
                isLongClickable = true
                setOnLongClickListener {
                    onLongPress()
                    true
                }
            }
        }

        val sizeLabel = ChatAttachmentDraftPolicy.formatFileSize(file.size)
        val infoCol = LinearLayout(act).apply {
            orientation = VERTICAL
            addView(
                act.label(file.originalName, 12f, C_TEXT, true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                },
                LayoutParams(-1, -2),
            )
            if (sizeLabel.isNotEmpty()) {
                addView(
                    act.label(sizeLabel, 10.5f, C_MUTED).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                    LayoutParams(-1, -2).apply { topMargin = act.dp(1) },
                )
            }
        }

        val downloadBtn = act.actionBtn(act.getString(R.string.chat_image_download), 0xFF2B2B3A.toInt()) {
            enqueueChatAttachment(
                context = act,
                serverUrl = downloadOrigin,
                filename = file.filename,
                title = file.originalName,
                authToken = auth,
                trustedOrigin = BuildConfig.BASE_URL,
            )
        }.apply {
            textSize = 11.5f
            setTextColor(C_LAVENDER)
            background = act.box(0xFF2B2B3A.toInt(), 8, 0xFF453C6B.toInt())
            minWidth = act.dp(40)
            minimumWidth = act.dp(40)
            minHeight = act.dp(34)
            minimumHeight = act.dp(34)
            setPadding(act.dp(10), act.dp(5), act.dp(10), act.dp(5))
            contentDescription = act.getString(R.string.chat_image_download_desc, file.originalName)
        }

        val footer = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(infoCol, LayoutParams(0, -2, 1f).apply { marginEnd = act.dp(8) })
            addView(downloadBtn, LayoutParams(-2, -2))
        }

        val card = LinearLayout(act).apply {
            orientation = VERTICAL
            background = act.box(0xFF1E1E2A.toInt(), 14, C_BORDER)
            setPadding(act.dp(6), act.dp(6), act.dp(6), act.dp(6))
            addView(thumbFrame, LayoutParams(initialBounds.widthPx, initialBounds.heightPx).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(footer, LayoutParams(maxOf(initialBounds.widthPx, act.dp(176)).coerceAtMost(maxWidthPx), -2).apply { topMargin = act.dp(6) })
        }
        wrapper.addView(card, FrameLayout.LayoutParams(-2, -2))

        fun applyLoadedBitmap(bitmap: Bitmap) {
            loadedThumb = bitmap
            if (file.width == null || file.height == null) {
                val refined = ChatImageAttachments.computeThumbnailBounds(
                    intrinsicWidth = bitmap.width,
                    intrinsicHeight = bitmap.height,
                    maxWidthPx = maxWidthPx,
                    maxHeightPx = maxHeightPx,
                    minWidthPx = minWidthPx,
                    minHeightPx = minHeightPx,
                    defaultWidthPx = defaultWidthPx,
                    defaultHeightPx = defaultHeightPx,
                )
                thumbFrame.layoutParams = LayoutParams(refined.widthPx, refined.heightPx).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                footer.layoutParams = LayoutParams(maxOf(refined.widthPx, act.dp(176)).coerceAtMost(maxWidthPx), -2).apply {
                    topMargin = act.dp(6)
                }
            }
            imageView.setImageBitmap(bitmap)
            imageView.visibility = VISIBLE
            loadingBox.visibility = GONE
        }

        val cached = loadedThumb
        if (cached != null) {
            applyLoadedBitmap(cached)
        } else {
            lateinit var job: kotlinx.coroutines.Job
            job = act.lifecycleScope.launch {
                try {
                    val bitmap = try {
                        BackspaceApi.loadChatAttachmentThumbnail(
                            token = auth,
                            attachment = file,
                            channelOrigin = channelOrigin,
                            maxDimension = decodeMaxDim,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (expectedGen != renderImageGen ||
                        visibility != VISIBLE ||
                        ch?.id != expectedChannelId ||
                        token != auth ||
                        !wrapper.isAttachedToWindow
                    ) {
                        return@launch
                    }
                    if (bitmap != null) {
                        applyLoadedBitmap(bitmap)
                    } else {
                        wrapper.removeAllViews()
                        wrapper.addView(
                            buildNormalAttachmentButton(file, auth, downloadOrigin, onLongPress),
                            FrameLayout.LayoutParams(-2, -2),
                        )
                    }
                } finally {
                    thumbnailLoadJobs.remove(job)
                }
            }
            thumbnailLoadJobs.add(job)
            wrapper.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    job.cancel()
                    thumbnailLoadJobs.remove(job)
                }
            })
        }
        return wrapper
    }

    private fun openImagePreview(
        file: ChatAttachment,
        initialThumbnail: Bitmap?,
        auth: String?,
        channelOrigin: String?,
        downloadOrigin: String,
    ) {
        dismissImagePreview()
        val fullMaxDim = maxOf(
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels,
        ).coerceIn(1024, ChatImageAttachments.MAX_FULL_DECODE_DIM)
        val initialBitmap = BackspaceApi.getCachedChatFullImage(file, channelOrigin, fullMaxDim) ?: initialThumbnail
        lateinit var dialog: ChatImagePreviewDialog
        dialog = ChatImagePreviewDialog(
            context = act,
            scope = act.lifecycleScope,
            title = file.originalName,
            sizeBytes = file.size,
            initialThumbnail = initialBitmap,
            loadFullImage = {
                BackspaceApi.loadChatAttachmentFullImage(
                    token = auth,
                    attachment = file,
                    channelOrigin = channelOrigin,
                    maxDimension = fullMaxDim,
                )
            },
            onDownload = {
                enqueueChatAttachment(
                    context = act,
                    serverUrl = downloadOrigin,
                    filename = file.filename,
                    title = file.originalName,
                    authToken = auth,
                    trustedOrigin = BuildConfig.BASE_URL,
                )
            },
            onDismissed = {
                if (imagePreviewDialog === dialog) imagePreviewDialog = null
            },
        )
        imagePreviewDialog = dialog
        dialog.show()
    }

    private fun setStatus(m: String?) { status.text = m.orEmpty(); status.visibility = if (m.isNullOrBlank()) GONE else VISIBLE }
}

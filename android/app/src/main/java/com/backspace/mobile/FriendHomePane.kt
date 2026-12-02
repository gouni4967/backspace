package com.backspace.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.net.BackspaceApi
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.Locale

data class HomeFriend(
    val name: String,
    val username: String,
    val status: String?,
    val id: String,
    val unread: Boolean = false,
    val bio: String? = null,
    val avatar: String? = null,
    val avatarColor: String? = null,
)
data class HomeGroupDm(val id: String, val name: String, val memberCount: Int, val unread: Boolean = false)

class FriendHomePane(
    context: Context,
    private val onAddFriend: () -> Unit,
    private val onRefresh: () -> Unit,
    private val onFriend: (HomeFriend) -> Unit,
    private val onGroupDm: (HomeGroupDm) -> Unit = {},
) : LinearLayout(context) {
    private data class StatusMeta(val key: String, val label: String, val dot: Int, val bg: Int, val fg: Int)
    private var allFriends: List<HomeFriend> = emptyList()
    private var allGroupDms: List<HomeGroupDm> = emptyList()
    private var isLoading = false
    private var currentError: String? = null
    private var query = ""
    private var renderVersion = 0
    private val pendingAvatars = HashMap<String, Deferred<Bitmap?>>()
    private val countView = label(context.getString(R.string.friends_count_summary, 0, 0), 12f, TEAL_SOFT, singleLine = true)
    private val searchInput = EditText(context)
    private val clearButton = label("✕", 14f, TEXT_SECONDARY)
    private val errorText = label("", 14f, ERR_TEXT)
    private val errorCard = LinearLayout(context)
    private val loadingRow = LinearLayout(context)
    private val groupHeader = label(context.getString(R.string.common_group_dm), 12f, TEXT_MUTED, bold = true).apply { visibility = View.GONE }
    private val groupContainer = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE }
    private val sectionHeader = label(context.getString(R.string.friends_all_header, 0), 12f, TEXT_MUTED, bold = true)
    private val listContainer = LinearLayout(context).apply { orientation = VERTICAL }

    init {
        orientation = VERTICAL; setBackgroundColor(BG)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        val titleCol = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) }
            addView(label(context.getString(R.string.friends_title), 22f, TEXT_PRIMARY, bold = true, singleLine = true))
            addView(countView, lp(LayoutParams.MATCH_PARENT, top = 2))
        }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(10))
            addView(titleCol); addView(actionButton(context.getString(R.string.friends_add_btn), TEAL_ON_FILL, TEAL, null, 24f, context.getString(R.string.friends_add_desc), onAddFriend))
        })
        clearButton.apply {
            gravity = Gravity.CENTER; minWidth = dp(48); minHeight = dp(48); visibility = View.GONE
            isClickable = true; isFocusable = true; contentDescription = context.getString(R.string.friends_clear_search_desc)
            setOnClickListener { searchInput.setText("") }
        }
        searchInput.apply {
            hint = context.getString(R.string.friends_search_hint); setHintTextColor(TEXT_MUTED); setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); background = null; minHeight = dp(48); isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
            setPadding(dp(14), dp(10), dp(8), dp(10)); contentDescription = context.getString(R.string.friends_search_desc)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    clearButton.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                    updateList()
                }
            })
        }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(48)
            background = roundRect(SURFACE, BORDER, 14f)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(2), dp(16), dp(8)) }
            addView(searchInput); addView(clearButton)
        })
        errorCard.apply {
            orientation = VERTICAL; visibility = View.GONE; background = roundRect(ERR_BG, ERR_BORDER, 14f)
            setPadding(dp(14), dp(14), dp(14), dp(14)); layoutParams = lp(LayoutParams.MATCH_PARENT, bottom = 12)
            addView(errorText)
            addView(actionButton(context.getString(R.string.common_retry), ERR_BTN_TEXT, ERR_BTN_BG, ERR_BORDER, 12f, context.getString(R.string.friends_retry_desc), onRefresh), lp(LayoutParams.WRAP_CONTENT, top = 10))
        }
        loadingRow.apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            background = roundRect(SURFACE, BORDER, 14f); setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = lp(LayoutParams.MATCH_PARENT, bottom = 12)
            addView(ProgressBar(context).apply { indeterminateTintList = ColorStateList.valueOf(TEAL) }, LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
            addView(label(context.getString(R.string.friends_loading), 14f, TEXT_SECONDARY))
        }
        groupHeader.setPadding(dp(2), dp(4), dp(2), dp(8))
        sectionHeader.setPadding(dp(2), dp(4), dp(2), dp(8))
        val content = LinearLayout(context).apply {
            orientation = VERTICAL; addView(errorCard); addView(loadingRow); addView(groupHeader); addView(groupContainer); addView(sectionHeader); addView(listContainer)
        }
        val scrollView = ScrollView(context).apply {
            isFillViewport = true; clipToPadding = false; overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(dp(16), dp(6), dp(16), dp(100))
            addView(content, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun render(friends: List<HomeFriend>, loading: Boolean, error: String?, groupDms: List<HomeGroupDm> = allGroupDms) {
        allFriends = friends; allGroupDms = groupDms; isLoading = loading; currentError = error
        val online = allFriends.count { statusOf(it.status).key == "online" }
        countView.text = if (isLoading && allFriends.isEmpty()) context.getString(R.string.friends_syncing) else context.getString(R.string.friends_count_summary, allFriends.size, online)
        loadingRow.visibility = if (isLoading) View.VISIBLE else View.GONE
        errorCard.visibility = if (currentError != null) View.VISIBLE else View.GONE
        errorText.text = currentError?.ifBlank { context.getString(R.string.friends_load_error_default) }.orEmpty()
        updateList()
    }

    override fun onDetachedFromWindow() {
        renderVersion++
        pendingAvatars.clear()
        super.onDetachedFromWindow()
    }

    private fun updateList() {
        val q = query.trim(); val qHandle = q.trimStart('@')
        val filteredGroups = if (q.isEmpty()) allGroupDms else allGroupDms.filter { it.name.contains(q, ignoreCase = true) }
        groupContainer.removeAllViews()
        if (filteredGroups.isNotEmpty()) {
            groupHeader.text = context.getString(R.string.friends_group_header, filteredGroups.size)
            groupHeader.visibility = View.VISIBLE
            groupContainer.visibility = View.VISIBLE
            filteredGroups.sortedByDescending { it.unread }.forEach { groupContainer.addView(buildGroupRow(it)) }
        } else {
            groupHeader.visibility = View.GONE
            groupContainer.visibility = View.GONE
        }
        val filtered = if (q.isEmpty()) allFriends else allFriends.filter { f ->
            val h = f.username.trim().trimStart('@')
            f.name.contains(q, ignoreCase = true) || "@$h".contains(q, ignoreCase = true) || (qHandle.isNotEmpty() && h.contains(qHandle, ignoreCase = true))
        }
        sectionHeader.text = if (q.isEmpty()) context.getString(R.string.friends_all_header, filtered.size) else context.getString(R.string.friends_search_header, filtered.size, allFriends.size)
        renderVersion++
        listContainer.removeAllViews()
        if (filtered.isEmpty()) {
            if (!isLoading && currentError == null) listContainer.addView(buildEmptyCard(q))
            return
        }
        filtered.sortedByDescending { it.unread }.forEach { listContainer.addView(buildFriendRow(it)) }
    }

    private fun buildGroupRow(group: HomeGroupDm): View {
        val displayName = group.name.trim().ifEmpty { context.getString(R.string.common_group_dm) }
        val avatar = label(initialsOf(displayName, "GR"), 14f, TEAL_SOFT, bold = true).apply {
            gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = oval(AVATAR_TINTS[(group.id.hashCode() and 0x7FFFFFFF) % AVATAR_TINTS.size], AVATAR_RING, 1)
        }
        return LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(64)
            background = RippleDrawable(ColorStateList.valueOf(0x2EC4B5FD), roundRect(CARD, BORDER, 16f), roundRect(CARD, null, 16f))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = lp(LayoutParams.MATCH_PARENT, bottom = 10)
            isClickable = true; isFocusable = true
            contentDescription = if (group.unread) context.getString(R.string.friends_group_a11y_unread, displayName) else context.getString(R.string.friends_group_a11y, displayName)
            setOnClickListener { onGroupDm(group) }
            addView(avatar, LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
            addView(LinearLayout(context).apply {
                orientation = VERTICAL; layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                addView(label(displayName, 15f, TEXT_PRIMARY, bold = true, singleLine = true))
                addView(label(context.getString(R.string.friends_group_members, group.memberCount), 12f, TEXT_SECONDARY, singleLine = true), lp(LayoutParams.MATCH_PARENT, top = 2))
            })
            if (group.unread) addView(View(context).apply {
                background = oval(TEAL, TEAL, 0); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            addView(label(context.getString(R.string.common_group_badge), 11f, TEAL_SOFT, bold = true, singleLine = true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = roundRect(0xFF26233D.toInt(), null, 999f); setPadding(dp(8), dp(4), dp(8), dp(4))
            })
        }
    }

    private fun buildFriendRow(friend: HomeFriend): View {
        val meta = statusOf(friend.status); val rawHandle = friend.username.trim().trimStart('@')
        val handle = if (rawHandle.isNotEmpty()) "@$rawHandle" else ""
        val displayName = friend.name.trim().ifEmpty { handle.ifEmpty { context.getString(R.string.friends_unnamed) } }
        val version = renderVersion
        val avatar = FrameLayout(context).apply {
            val paletteEntry = AvatarPalette.resolve(id = friend.id, name = displayName, avatarColor = friend.avatarColor)
            val avatarCircle = FrameLayout(context).apply {
                background = AvatarPalette.avatarDrawable(paletteEntry, 0f, dp(1), AVATAR_RING, oval = true)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(label(initialsOf(friend.name, rawHandle), 15f, TEXT_PRIMARY, bold = true).apply {
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                val avatarImage = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    visibility = View.GONE
                }
                addView(avatarImage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                val avatarPath = friend.avatar?.trim()?.takeIf { it.isNotEmpty() }
                if (avatarPath != null) {
                    val cached = BackspaceApi.getCachedAvatar(avatarPath)
                    if (cached != null) {
                        avatarImage.setImageBitmap(cached)
                        avatarImage.visibility = View.VISIBLE
                    } else {
                        (context as? LifecycleOwner)?.lifecycleScope?.let { scope ->
                            val deferred = pendingAvatars[avatarPath]?.takeIf { it.isActive }
                                ?: scope.async { runCatching { BackspaceApi.loadChatAvatar(avatarPath) }.getOrNull() }
                                    .also { job -> pendingAvatars[avatarPath] = job; job.invokeOnCompletion { if (pendingAvatars[avatarPath] === job) pendingAvatars.remove(avatarPath) } }
                            scope.launch {
                                val bitmap = deferred.await() ?: return@launch
                                if (version != renderVersion || !avatarImage.isAttachedToWindow) return@launch
                                avatarImage.setImageBitmap(bitmap)
                                avatarImage.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }
            addView(avatarCircle, FrameLayout.LayoutParams(dp(44), dp(44)))
            addView(View(context).apply {
                background = oval(meta.dot, CARD, 2); contentDescription = context.getString(R.string.friends_status_a11y, meta.label)
            }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.BOTTOM or Gravity.END))
        }
        return LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(64)
            background = roundRect(CARD, BORDER, 16f); setPadding(dp(12), dp(10), dp(12), dp(10)); isFocusable = true
            setOnClickListener { onFriend(friend) }
            contentDescription = listOf(displayName, friend.bio.orEmpty(), context.getString(R.string.friends_status_a11y, meta.label), if (friend.unread) context.getString(R.string.friends_unread_a11y) else "").filter { it.isNotEmpty() }.joinToString(", ")
            layoutParams = lp(LayoutParams.MATCH_PARENT, bottom = 8)
            addView(avatar, LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                addView(label(displayName, 15f, TEXT_PRIMARY, bold = true, singleLine = true))
                friend.bio?.trim()?.takeIf { it.isNotEmpty() }?.let { bio ->
                    addView(label(bio, 13f, TEXT_SECONDARY, singleLine = true), lp(LayoutParams.MATCH_PARENT, top = 2))
                }
            })
            if (friend.unread) addView(View(context).apply {
                background = oval(TEAL, TEAL, 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            addView(label(meta.label, 11f, meta.fg, bold = true, singleLine = true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = roundRect(meta.bg, null, 999f); setPadding(dp(8), dp(4), dp(8), dp(4))
            })
        }
    }

    private fun buildEmptyCard(q: String): View = LinearLayout(context).apply {
        orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        background = roundRect(SURFACE, BORDER, 16f); setPadding(dp(20), dp(24), dp(20), dp(24))
        addView(label(if (q.isNotEmpty()) context.getString(R.string.friends_empty_search_title) else context.getString(R.string.friends_empty_title), 15f, TEXT_PRIMARY, bold = true).apply { gravity = Gravity.CENTER })
        val sub = if (q.isNotEmpty()) context.getString(R.string.friends_empty_search_desc, q) else context.getString(R.string.friends_empty_desc)
        addView(label(sub, 13f, TEXT_SECONDARY).apply { gravity = Gravity.CENTER }, lp(LayoutParams.MATCH_PARENT, top = 6))
    }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false, singleLine: Boolean = false) = TextView(context).apply {
        this.text = text; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (singleLine) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    }

    private fun actionButton(text: String, fg: Int, bg: Int, stroke: Int?, r: Float, desc: String, onClick: () -> Unit) =
        label(text, 14f, fg, bold = true, singleLine = true).apply {
            gravity = Gravity.CENTER; minHeight = dp(48); minWidth = dp(48); setPadding(dp(16), dp(10), dp(16), dp(10))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), roundRect(bg, stroke, r), null)
            isClickable = true; isFocusable = true; contentDescription = desc; setOnClickListener { onClick() }
        }

    private fun statusOf(raw: String?) = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "online" -> StatusMeta("online", context.getString(R.string.status_online), 0xFF22C55E.toInt(), 0xFF102A1E.toInt(), 0xFF86EFAC.toInt())
        "idle", "away" -> StatusMeta("idle", context.getString(R.string.status_idle), 0xFFF59E0B.toInt(), 0xFF2B2210.toInt(), 0xFFFDE68A.toInt())
        "dnd", "busy", "do_not_disturb" -> StatusMeta("dnd", context.getString(R.string.status_dnd), 0xFFEF4444.toInt(), 0xFF2D1518.toInt(), 0xFFFCA5A5.toInt())
        else -> StatusMeta("offline", context.getString(R.string.status_offline), 0xFF64748B.toInt(), 0xFF1D262E.toInt(), 0xFF94A3B8.toInt())
    }

    private fun initialsOf(name: String, username: String): String {
        val clean = name.trim().ifEmpty { username.trim() }
        if (clean.isEmpty()) return "?"
        val parts = clean.split(' ').filter { it.isNotEmpty() }
        return (if (parts.size >= 2) "${parts[0][0]}${parts[1][0]}" else clean.take(2)).uppercase(Locale.ROOT)
    }

    private fun lp(w: Int, top: Int = 0, bottom: Int = 0) = LayoutParams(w, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun roundRect(fill: Int, stroke: Int?, r: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE; cornerRadius = r * resources.displayMetrics.density; setColor(fill)
        if (stroke != null) setStroke(dp(1), stroke)
    }
    private fun oval(fill: Int, stroke: Int, strokeDp: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill); setStroke(dp(strokeDp), stroke) }
    private fun dp(v: Int): Int = if (v == 0) 0 else (v * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private companion object {
        val BG = 0xFF13131A.toInt(); val SURFACE = 0xFF1A1A23.toInt(); val CARD = 0xFF1A1A23.toInt(); val BORDER = 0xFF343440.toInt()
        val TEAL = 0xFF7C6CF6.toInt(); val TEAL_SOFT = 0xFFC4B5FD.toInt(); val TEAL_ON_FILL = 0xFF0B0B10.toInt(); val AVATAR_RING = 0xFF423867.toInt()
        val TEXT_PRIMARY = 0xFFF1F5F9.toInt(); val TEXT_SECONDARY = 0xFF94A3B8.toInt(); val TEXT_MUTED = 0xFF64748B.toInt()
        val ERR_BG = 0xFF28161A.toInt(); val ERR_BORDER = 0xFF7F1D1D.toInt(); val ERR_TEXT = 0xFFFECACA.toInt(); val ERR_BTN_BG = 0xFF3F1D24.toInt(); val ERR_BTN_TEXT = 0xFFFEE2E2.toInt()
        val AVATAR_TINTS = intArrayOf(0xFF2C254C.toInt(), 0xFF26233D.toInt(), 0xFF302951.toInt(), 0xFF252530.toInt())
    }
}

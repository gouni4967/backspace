package com.backspace.mobile

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.data.MessageItem
import com.backspace.mobile.data.MessageSearchPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date

private object ChatDialogPalette {
    val SHEET_BG = Color.parseColor("#181822")
    val SHEET_STROKE = Color.parseColor("#353249")
    val CARD_BG = Color.parseColor("#21212E")
    val CARD_STROKE = Color.parseColor("#343448")
    val INPUT_BG = Color.parseColor("#111118")
    val ACCENT = Color.parseColor("#7C6CF6")
    val ACCENT_WELL = Color.parseColor("#2A2444")
    val ACCENT_STROKE = Color.parseColor("#574A92")
    val LAVENDER = Color.parseColor("#C4B5FD")
    val TEXT = Color.parseColor("#F3F3F7")
    val MUTED = Color.parseColor("#A0A0B2")
    val DANGER_BG = Color.parseColor("#2C1921")
    val DANGER_STROKE = Color.parseColor("#6D3242")
    val DANGER_FG = Color.parseColor("#FDA4AF")
    val DIVIDER = Color.parseColor("#2C2B3D")
}

private fun Context.cdp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

private fun Context.cbox(fill: Int, radiusDp: Float, stroke: Int = 0, strokeDp: Float = 1f): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * resources.displayMetrics.density
        if (stroke != 0) {
            setStroke((strokeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
        }
    }

private fun Context.cripple(fill: Int, radiusDp: Float, stroke: Int = 0, ripple: Int = 0x30C4B5FD): RippleDrawable =
    RippleDrawable(
        ColorStateList.valueOf(ripple),
        cbox(fill, radiusDp, stroke),
        cbox(Color.WHITE, radiusDp),
    )

private fun Context.clabel(text: String, sp: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    if (bold) setTypeface(null, Typeface.BOLD)
}

private fun Dialog.configureSheetWindow(context: Context, maxHeightRatio: Float = 0.85f) {
    window?.let { w ->
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val dm = context.resources.displayMetrics
        val targetWidth = (dm.widthPixels - context.cdp(24)).coerceAtMost(context.cdp(460))
        w.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        w.setGravity(Gravity.CENTER)
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        if (maxHeightRatio in 0.3f..0.95f) {
            w.attributes = w.attributes.apply {
                dimAmount = 0.62f
            }
        }
    }
}

internal class ChatMessageActionDialog(
    private val context: Context,
    private val message: MessageItem,
    private val canAddReaction: Boolean,
    private val canReply: Boolean,
    private val canCopy: Boolean,
    private val canEdit: Boolean,
    private val canDelete: Boolean,
    private val reactedEmojis: Set<String>,
    private val onQuickReaction: (String) -> Unit,
    private val onOpenEmojiPicker: () -> Unit,
    private val onReply: () -> Unit,
    private val onCopy: () -> Unit,
    private val onEdit: () -> Unit,
    private val onDelete: () -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val dialog = Dialog(context)
    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { onDismissed() }

        val preview = ChatMessageListReducer.replyPreviewSnippet(
            content = message.content,
            hasAttachments = message.attachments.isNotEmpty(),
            attachmentFallback = context.getString(R.string.chat_reply_attachment_fallback),
            emptyFallback = context.getString(R.string.chat_no_content),
            maxLength = 120,
        )

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.cbox(ChatDialogPalette.SHEET_BG, 20f, ChatDialogPalette.SHEET_STROKE)
            setPadding(context.cdp(16), context.cdp(14), context.cdp(16), context.cdp(14))
        }

        root.addView(
            context.clabel(context.getString(R.string.chat_action_eyebrow), 11f, ChatDialogPalette.LAVENDER, true).apply {
                letterSpacing = 0.06f
            },
        )
        root.addView(
            context.clabel(message.authorName, 14f, ChatDialogPalette.TEXT, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(4) },
        )
        root.addView(
            context.clabel(preview, 12.5f, ChatDialogPalette.MUTED).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(2); bottomMargin = context.cdp(12) },
        )

        if (canAddReaction) {
            val quickRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            ChatReactionReducer.QUICK_EMOJIS.forEachIndexed { idx, emoji ->
                val active = emoji in reactedEmojis
                val pill = TextView(context).apply {
                    text = emoji
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    gravity = Gravity.CENTER
                    background = context.cripple(
                        fill = if (active) ChatDialogPalette.ACCENT_WELL else ChatDialogPalette.CARD_BG,
                        radiusDp = 12f,
                        stroke = if (active) ChatDialogPalette.ACCENT else ChatDialogPalette.CARD_STROKE,
                    )
                    isClickable = true
                    isFocusable = true
                    contentDescription = emoji
                    setOnClickListener {
                        dialog.dismiss()
                        onQuickReaction(emoji)
                    }
                }
                quickRow.addView(
                    pill,
                    LinearLayout.LayoutParams(context.cdp(42), context.cdp(42)).apply {
                        if (idx > 0) marginStart = context.cdp(6)
                    },
                )
            }
            val moreBtn = TextView(context).apply {
                text = "+"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTextColor(ChatDialogPalette.LAVENDER)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = context.cripple(ChatDialogPalette.CARD_BG, 12f, ChatDialogPalette.ACCENT_STROKE)
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.chat_action_more_emoji_desc)
                setOnClickListener {
                    dialog.dismiss()
                    onOpenEmojiPicker()
                }
            }
            quickRow.addView(
                moreBtn,
                LinearLayout.LayoutParams(context.cdp(42), context.cdp(42)).apply { marginStart = context.cdp(6) },
            )
            val quickScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(quickRow, ViewGroup.LayoutParams(-2, -2))
            }
            root.addView(quickScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(12) })
        }

        fun addActionRow(label: String, danger: Boolean = false, onClick: () -> Unit) {
            val row = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(if (danger) ChatDialogPalette.DANGER_FG else ChatDialogPalette.TEXT)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minHeight = context.cdp(46)
                setPadding(context.cdp(14), context.cdp(10), context.cdp(14), context.cdp(10))
                background = context.cripple(
                    fill = if (danger) ChatDialogPalette.DANGER_BG else ChatDialogPalette.CARD_BG,
                    radiusDp = 12f,
                    stroke = if (danger) ChatDialogPalette.DANGER_STROKE else ChatDialogPalette.CARD_STROKE,
                    ripple = if (danger) 0x33FDA4AF else 0x30C4B5FD,
                )
                isClickable = true
                isFocusable = true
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
                    dialog.dismiss()
                    onClick()
                }
            }
            root.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(8) })
        }

        if (canReply) {
            addActionRow(context.getString(R.string.chat_action_reply), onClick = onReply)
        }
        if (canCopy) {
            addActionRow(context.getString(R.string.chat_action_copy), onClick = onCopy)
        }
        if (canEdit) {
            addActionRow(context.getString(R.string.chat_action_edit), onClick = onEdit)
        }
        if (canDelete) {
            addActionRow(context.getString(R.string.chat_action_delete), danger = true, onClick = onDelete)
        }

        val cancelBtn = TextView(context).apply {
            text = context.getString(R.string.common_cancel)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ChatDialogPalette.MUTED)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = context.cdp(42)
            background = context.cripple(Color.TRANSPARENT, 10f)
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(cancelBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(2) })

        dialog.setContentView(root)
    }

    fun show() {
        dialog.show()
        dialog.configureSheetWindow(context)
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}

internal class ChatReactionPickerDialog(
    private val context: Context,
    private val onEmojiSelected: (String) -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val dialog = Dialog(context)
    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { onDismissed() }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.cbox(ChatDialogPalette.SHEET_BG, 20f, ChatDialogPalette.SHEET_STROKE)
            setPadding(context.cdp(16), context.cdp(14), context.cdp(16), context.cdp(14))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                context.clabel(context.getString(R.string.chat_reaction_picker_title), 17f, ChatDialogPalette.TEXT, true),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            addView(
                TextView(context).apply {
                    text = context.getString(R.string.common_close)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(ChatDialogPalette.MUTED)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(context.cdp(10), context.cdp(6), context.cdp(10), context.cdp(6))
                    background = context.cripple(ChatDialogPalette.CARD_BG, 8f, ChatDialogPalette.CARD_STROKE)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { dialog.dismiss() }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(10) })

        val customInput = EditText(context).apply {
            hint = context.getString(R.string.chat_reaction_custom_hint)
            setTextColor(ChatDialogPalette.TEXT)
            setHintTextColor(ChatDialogPalette.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            background = context.cbox(ChatDialogPalette.INPUT_BG, 10f, ChatDialogPalette.CARD_STROKE)
            setPadding(context.cdp(12), context.cdp(8), context.cdp(12), context.cdp(8))
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        fun submitCustom() {
            val raw = customInput.text.toString().trim()
            if (raw.isNotEmpty() && raw.length <= 32) {
                dialog.dismiss()
                onEmojiSelected(raw)
            }
        }
        customInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitCustom()
                true
            } else {
                false
            }
        }
        val addCustomBtn = TextView(context).apply {
            text = context.getString(R.string.chat_reaction_custom_add)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = context.cdp(40)
            setPadding(context.cdp(14), context.cdp(8), context.cdp(14), context.cdp(8))
            background = context.cripple(ChatDialogPalette.ACCENT, 10f)
            isClickable = true
            isFocusable = true
            setOnClickListener { submitCustom() }
        }
        val customRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(customInput, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.cdp(8) })
            addView(addCustomBtn, LinearLayout.LayoutParams(-2, -2))
        }
        root.addView(customRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(10) })

        val categories: List<Pair<Int, List<String>>> = listOf(
            R.string.chat_reaction_cat_frequent to listOf("👍", "❤️", "😂", "😮", "😢", "🙏", "🔥", "🎉"),
            R.string.chat_reaction_cat_faces to listOf(
                "😀", "😁", "😅", "🤣", "😊", "😍", "🥰", "😎",
                "🤔", "🤨", "😐", "😴", "🤯", "😭", "😡", "🥳",
            ),
            R.string.chat_reaction_cat_gestures to listOf(
                "👎", "👏", "🙌", "🤝", "👌", "✌️", "💪", "🫡",
                "🧡", "💛", "💚", "💙", "💜", "🤍", "💔", "💯",
            ),
            R.string.chat_reaction_cat_symbols to listOf(
                "✨", "⭐", "⚡", "🚀", "🎯", "🏆", "✅", "❌",
                "❓", "❗", "👀", "💡", "📌", "🎵", "🎮", "☕",
            ),
        )

        val gridContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val columns = 8
        for ((titleRes, emojis) in categories) {
            gridContainer.addView(
                context.clabel(context.getString(titleRes), 12f, ChatDialogPalette.MUTED, true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(8); bottomMargin = context.cdp(6) },
            )
            emojis.chunked(columns).forEach { chunk ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                for (i in 0 until columns) {
                    val emoji = chunk.getOrNull(i)
                    if (emoji != null) {
                        val btn = TextView(context).apply {
                            text = emoji
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
                            gravity = Gravity.CENTER
                            minHeight = context.cdp(40)
                            background = context.cripple(Color.TRANSPARENT, 10f)
                            isClickable = true
                            isFocusable = true
                            contentDescription = emoji
                            setOnClickListener {
                                dialog.dismiss()
                                onEmojiSelected(emoji)
                            }
                        }
                        row.addView(btn, LinearLayout.LayoutParams(0, context.cdp(42), 1f))
                    } else {
                        row.addView(View(context), LinearLayout.LayoutParams(0, context.cdp(42), 1f))
                    }
                }
                gridContainer.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(4) })
            }
        }

        val maxScrollHeight = (context.resources.displayMetrics.heightPixels * 0.48f).toInt()
        val scroll = ScrollView(context).apply {
            addView(gridContainer, ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, maxScrollHeight))

        dialog.setContentView(root)
    }

    fun show() {
        dialog.show()
        dialog.configureSheetWindow(context)
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}

internal class ChatMessageEditDialog(
    private val context: Context,
    private val originalContent: String,
    private val onSave: (String) -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val dialog = Dialog(context)
    private var busy = false
    private val input: EditText
    private val counterView: TextView
    private val errorView: TextView
    private val cancelBtn: TextView
    private val saveBtn: TextView

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { onDismissed() }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.cbox(ChatDialogPalette.SHEET_BG, 20f, ChatDialogPalette.SHEET_STROKE)
            setPadding(context.cdp(16), context.cdp(16), context.cdp(16), context.cdp(14))
        }

        root.addView(
            context.clabel(context.getString(R.string.chat_edit_title), 18f, ChatDialogPalette.TEXT, true),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(10) },
        )

        input = EditText(context).apply {
            setText(originalContent)
            setSelection(originalContent.length)
            hint = context.getString(R.string.chat_edit_hint)
            setTextColor(ChatDialogPalette.TEXT)
            setHintTextColor(ChatDialogPalette.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            background = context.cbox(ChatDialogPalette.INPUT_BG, 12f, ChatDialogPalette.CARD_STROKE)
            setPadding(context.cdp(12), context.cdp(10), context.cdp(12), context.cdp(10))
        }
        root.addView(input, LinearLayout.LayoutParams(-1, -2))

        counterView = context.clabel("", 11.5f, ChatDialogPalette.MUTED).apply {
            gravity = Gravity.END
        }
        root.addView(counterView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(6) })

        errorView = context.clabel("", 12.5f, ChatDialogPalette.DANGER_FG).apply {
            visibility = View.GONE
            background = context.cbox(ChatDialogPalette.DANGER_BG, 10f, ChatDialogPalette.DANGER_STROKE)
            setPadding(context.cdp(10), context.cdp(8), context.cdp(10), context.cdp(8))
        }
        root.addView(errorView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(8) })

        cancelBtn = TextView(context).apply {
            text = context.getString(R.string.common_cancel)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ChatDialogPalette.TEXT)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = context.cdp(42)
            setPadding(context.cdp(14), context.cdp(8), context.cdp(14), context.cdp(8))
            background = context.cripple(ChatDialogPalette.CARD_BG, 10f, ChatDialogPalette.CARD_STROKE)
            isClickable = true
            isFocusable = true
            setOnClickListener { if (!busy) dialog.dismiss() }
        }
        saveBtn = TextView(context).apply {
            text = context.getString(R.string.common_save)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = context.cdp(42)
            setPadding(context.cdp(16), context.cdp(8), context.cdp(16), context.cdp(8))
            background = context.cripple(ChatDialogPalette.ACCENT, 10f)
            isClickable = true
            isFocusable = true
            setOnClickListener { submit() }
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.cdp(8) })
            addView(saveBtn, LinearLayout.LayoutParams(-2, -2))
        }
        root.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(12) })

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                showError(null)
                syncState()
            }
        })

        syncState()
        dialog.setContentView(root)
    }

    private fun syncState() {
        val len = input.text?.length ?: 0
        val max = ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH
        counterView.text = context.getString(R.string.chat_edit_char_count, len, max)
        counterView.setTextColor(if (len > max) ChatDialogPalette.DANGER_FG else ChatDialogPalette.MUTED)
        val validation = ChatMessageListReducer.validateEditContent(input.text.toString(), originalContent)
        val canSave = !busy && validation is EditValidationResult.Valid
        saveBtn.isEnabled = canSave
        saveBtn.alpha = if (canSave) 1f else 0.5f
        saveBtn.text = context.getString(if (busy) R.string.common_saving else R.string.common_save)
        cancelBtn.isEnabled = !busy
        input.isEnabled = !busy
    }

    private fun submit() {
        if (busy) return
        when (val result = ChatMessageListReducer.validateEditContent(input.text.toString(), originalContent)) {
            is EditValidationResult.Valid -> onSave(result.trimmed)
            EditValidationResult.Empty -> showError(context.getString(R.string.chat_edit_empty_error))
            is EditValidationResult.TooLong -> showError(context.getString(R.string.chat_message_too_long, result.max))
            EditValidationResult.Unchanged -> showError(context.getString(R.string.chat_edit_unchanged))
        }
    }

    fun setBusy(isBusy: Boolean) {
        busy = isBusy
        dialog.setCancelable(!isBusy)
        dialog.setCanceledOnTouchOutside(!isBusy)
        syncState()
    }

    fun showError(message: String?) {
        errorView.text = message.orEmpty()
        errorView.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun show() {
        dialog.show()
        dialog.configureSheetWindow(context)
        input.requestFocus()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}

internal class ChatSearchDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val conversationTitle: String,
    private val performSearch: suspend (query: String?, from: String?, has: String?, offset: Int, limit: Int) -> MessageSearchPage,
    private val onJumpToMessage: (String) -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val dialog = Dialog(context)
    private val dateTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", AppSettingsStore.currentLocale(context))

    private var searchJob: Job? = null
    private var debounceJob: Job? = null
    private var searchGen = 0
    private var queryText = ""
    private var fromFilter = ""
    private var hasFilter = ""
    private var showFilters = false
    private var loading = false
    private var loadingMore = false
    private var errorMsg: String? = null
    private var totalCount = 0
    private var nextOffset = 0
    private val results = mutableListOf<MessageItem>()

    private val queryInput: EditText
    private val clearBtn: TextView
    private val filterToggleBtn: TextView
    private val filtersBox: LinearLayout
    private val fromInput: EditText
    private val hasChips = LinkedHashMap<String, TextView>()
    private val resultsList: LinearLayout

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            debounceJob?.cancel()
            searchJob?.cancel()
            onDismissed()
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.cbox(ChatDialogPalette.SHEET_BG, 20f, ChatDialogPalette.SHEET_STROKE)
            setPadding(context.cdp(14), context.cdp(14), context.cdp(14), context.cdp(12))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(context.clabel(context.getString(R.string.chat_search_eyebrow), 10.5f, ChatDialogPalette.LAVENDER, true).apply {
                        letterSpacing = 0.06f
                    })
                    addView(context.clabel(context.getString(R.string.chat_search_title, conversationTitle), 16.5f, ChatDialogPalette.TEXT, true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.cdp(8) },
            )
            addView(
                TextView(context).apply {
                    text = context.getString(R.string.common_close)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(ChatDialogPalette.MUTED)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(context.cdp(10), context.cdp(6), context.cdp(10), context.cdp(6))
                    background = context.cripple(ChatDialogPalette.CARD_BG, 8f, ChatDialogPalette.CARD_STROKE)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { dialog.dismiss() }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        root.addView(headerRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(10) })

        queryInput = EditText(context).apply {
            hint = context.getString(R.string.chat_search_hint)
            setTextColor(ChatDialogPalette.TEXT)
            setHintTextColor(ChatDialogPalette.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(context.cdp(10), context.cdp(8), context.cdp(6), context.cdp(8))
        }
        clearBtn = TextView(context).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(ChatDialogPalette.MUTED)
            gravity = Gravity.CENTER
            minWidth = context.cdp(36)
            minHeight = context.cdp(36)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.chat_search_clear_desc)
            setOnClickListener { queryInput.text.clear() }
        }
        val queryBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.cbox(ChatDialogPalette.INPUT_BG, 12f, ChatDialogPalette.CARD_STROKE)
            addView(queryInput, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearBtn, LinearLayout.LayoutParams(-2, -2))
        }
        root.addView(queryBox, LinearLayout.LayoutParams(-1, -2))

        filterToggleBtn = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(ChatDialogPalette.LAVENDER)
            setTypeface(null, Typeface.BOLD)
            setPadding(context.cdp(4), context.cdp(8), context.cdp(8), context.cdp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                showFilters = !showFilters
                syncFilterUi()
            }
        }
        root.addView(filterToggleBtn, LinearLayout.LayoutParams(-2, -2))

        fromInput = EditText(context).apply {
            hint = context.getString(R.string.chat_search_filter_from_hint)
            setTextColor(ChatDialogPalette.TEXT)
            setHintTextColor(ChatDialogPalette.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = context.cbox(ChatDialogPalette.INPUT_BG, 10f, ChatDialogPalette.CARD_STROKE)
            setPadding(context.cdp(10), context.cdp(7), context.cdp(10), context.cdp(7))
        }

        val hasRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf(
            "" to R.string.chat_search_filter_has_any,
            "file" to R.string.chat_search_filter_has_file,
            "image" to R.string.chat_search_filter_has_image,
            "link" to R.string.chat_search_filter_has_link,
        ).forEachIndexed { idx, (key, resId) ->
            val chip = TextView(context).apply {
                text = context.getString(resId)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                setPadding(context.cdp(10), context.cdp(6), context.cdp(10), context.cdp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    hasFilter = key
                    syncFilterUi()
                    scheduleSearch(immediate = true)
                }
            }
            hasChips[key] = chip
            hasRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = context.cdp(6) })
        }

        filtersBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, context.cdp(4), 0, context.cdp(6))
            addView(fromInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(8) })
            addView(
                HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(hasRow, ViewGroup.LayoutParams(-2, -2))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        root.addView(filtersBox, LinearLayout.LayoutParams(-1, -2))

        root.addView(
            View(context).apply { setBackgroundColor(ChatDialogPalette.DIVIDER) },
            LinearLayout.LayoutParams(-1, context.cdp(1).coerceAtLeast(1)).apply {
                topMargin = context.cdp(4)
                bottomMargin = context.cdp(6)
            },
        )

        resultsList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val maxResultsHeight = (context.resources.displayMetrics.heightPixels * 0.52f).toInt()
        val scroll = ScrollView(context).apply {
            addView(resultsList, ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, maxResultsHeight))

        queryInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                queryText = s?.toString().orEmpty()
                clearBtn.visibility = if (queryText.isNotEmpty()) View.VISIBLE else View.GONE
                scheduleSearch(immediate = false)
            }
        })
        queryInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                scheduleSearch(immediate = true)
                true
            } else {
                false
            }
        }
        fromInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                fromFilter = s?.toString().orEmpty()
                syncFilterUi()
                scheduleSearch(immediate = false)
            }
        })
        fromInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                scheduleSearch(immediate = true)
                true
            } else {
                false
            }
        }

        syncFilterUi()
        renderResults()
        dialog.setContentView(root)
    }

    private fun hasActiveCriteria(): Boolean =
        queryText.trim().isNotEmpty() || fromFilter.trim().isNotEmpty() || hasFilter.isNotEmpty()

    private fun syncFilterUi() {
        val activeFilter = fromFilter.trim().isNotEmpty() || hasFilter.isNotEmpty()
        val arrow = if (showFilters) "▾" else "▸"
        val dot = if (activeFilter) " •" else ""
        filterToggleBtn.text = "$arrow ${context.getString(R.string.chat_search_filter_toggle)}$dot"
        filtersBox.visibility = if (showFilters) View.VISIBLE else View.GONE
        hasChips.forEach { (key, chip) ->
            val selected = hasFilter == key
            chip.setTextColor(if (selected) Color.WHITE else ChatDialogPalette.MUTED)
            chip.background = context.cripple(
                fill = if (selected) ChatDialogPalette.ACCENT else ChatDialogPalette.CARD_BG,
                radiusDp = 999f,
                stroke = if (selected) ChatDialogPalette.ACCENT else ChatDialogPalette.CARD_STROKE,
            )
        }
    }

    private fun scheduleSearch(immediate: Boolean) {
        debounceJob?.cancel()
        if (!hasActiveCriteria()) {
            searchGen++
            searchJob?.cancel()
            loading = false
            loadingMore = false
            errorMsg = null
            results.clear()
            totalCount = 0
            nextOffset = 0
            renderResults()
            return
        }
        debounceJob = scope.launch {
            if (!immediate) delay(300L)
            executeSearch(offset = 0)
        }
    }

    private fun executeSearch(offset: Int) {
        val gen = if (offset == 0) ++searchGen else searchGen
        if (offset == 0) {
            searchJob?.cancel()
            results.clear()
            totalCount = 0
            nextOffset = 0
            loading = true
            loadingMore = false
        } else {
            if (loading || loadingMore) return
            loadingMore = true
        }
        errorMsg = null
        renderResults()

        val q = queryText.trim().takeIf { it.isNotEmpty() }
        val from = fromFilter.trim().takeIf { it.isNotEmpty() }
        val has = hasFilter.takeIf { it.isNotEmpty() }

        searchJob = scope.launch {
            try {
                val page = performSearch(q, from, has, offset, ChatMessageListReducer.DEFAULT_SEARCH_LIMIT)
                if (gen != searchGen || !dialog.isShowing) return@launch
                if (offset == 0) {
                    results.clear()
                }
                val existingIds = results.mapTo(HashSet()) { it.id }
                page.results.forEach { item ->
                    if (existingIds.add(item.id)) results.add(item)
                }
                totalCount = page.totalCount
                nextOffset = offset + page.results.size
                loading = false
                loadingMore = false
                errorMsg = null
                renderResults()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (gen != searchGen || !dialog.isShowing) return@launch
                loading = false
                loadingMore = false
                errorMsg = err.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.chat_search_failed)
                renderResults()
            }
        }
    }

    private fun renderResults() {
        resultsList.removeAllViews()
        if (!hasActiveCriteria()) {
            resultsList.addView(
                context.clabel(context.getString(R.string.chat_search_prompt), 13f, ChatDialogPalette.MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(context.cdp(8), context.cdp(28), context.cdp(8), context.cdp(28))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            return
        }

        if (loading && results.isEmpty()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, context.cdp(24), 0, context.cdp(24))
                addView(
                    ProgressBar(context).apply {
                        isIndeterminate = true
                        indeterminateTintList = ColorStateList.valueOf(ChatDialogPalette.LAVENDER)
                    },
                    LinearLayout.LayoutParams(context.cdp(20), context.cdp(20)).apply { marginEnd = context.cdp(10) },
                )
                addView(context.clabel(context.getString(R.string.chat_search_searching), 13f, ChatDialogPalette.MUTED))
            }
            resultsList.addView(row, LinearLayout.LayoutParams(-1, -2))
            return
        }

        if (errorMsg != null && results.isEmpty()) {
            resultsList.addView(
                context.clabel(errorMsg.orEmpty(), 13f, ChatDialogPalette.DANGER_FG).apply {
                    setPadding(context.cdp(6), context.cdp(14), context.cdp(6), context.cdp(10))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            val retry = TextView(context).apply {
                text = context.getString(R.string.common_retry)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ChatDialogPalette.TEXT)
                setTypeface(null, Typeface.BOLD)
                setPadding(context.cdp(12), context.cdp(8), context.cdp(12), context.cdp(8))
                background = context.cripple(ChatDialogPalette.CARD_BG, 10f, ChatDialogPalette.CARD_STROKE)
                isClickable = true
                isFocusable = true
                setOnClickListener { executeSearch(offset = 0) }
            }
            resultsList.addView(retry, LinearLayout.LayoutParams(-2, -2))
            return
        }

        if (results.isEmpty()) {
            resultsList.addView(
                context.clabel(context.getString(R.string.chat_search_empty), 13f, ChatDialogPalette.MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(context.cdp(8), context.cdp(28), context.cdp(8), context.cdp(28))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            return
        }

        resultsList.addView(
            context.clabel(context.getString(R.string.chat_search_count, totalCount), 12f, ChatDialogPalette.MUTED, true).apply {
                setPadding(context.cdp(2), context.cdp(2), context.cdp(2), context.cdp(8))
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        val trimmedQuery = queryText.trim()
        results.forEach { msg ->
            resultsList.addView(
                buildResultRow(msg, trimmedQuery),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.cdp(8) },
            )
        }

        if (errorMsg != null) {
            resultsList.addView(
                context.clabel(errorMsg.orEmpty(), 12f, ChatDialogPalette.DANGER_FG).apply {
                    setPadding(context.cdp(4), context.cdp(4), context.cdp(4), context.cdp(6))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }

        val remaining = (totalCount - nextOffset).coerceAtLeast(0)
        if (remaining > 0) {
            val moreBtn = TextView(context).apply {
                text = if (loadingMore) {
                    context.getString(R.string.chat_search_loading_more)
                } else {
                    context.getString(R.string.chat_search_load_more, remaining)
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(ChatDialogPalette.LAVENDER)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = context.cdp(42)
                background = context.cripple(ChatDialogPalette.ACCENT_WELL, 10f, ChatDialogPalette.ACCENT_STROKE)
                isClickable = !loadingMore
                isFocusable = !loadingMore
                alpha = if (loadingMore) 0.6f else 1f
                setOnClickListener {
                    if (!loadingMore) executeSearch(offset = nextOffset)
                }
            }
            resultsList.addView(moreBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(2) })
        }
    }

    private fun buildResultRow(msg: MessageItem, highlightQuery: String): View {
        val timeText = msg.createdAt.takeIf { it > 0L }?.let { dateTimeFmt.format(Date(it)) }.orEmpty()
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                context.clabel(msg.authorName, 13.5f, ChatDialogPalette.TEXT, true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.cdp(8) },
            )
            if (timeText.isNotEmpty()) {
                addView(context.clabel(timeText, 11f, ChatDialogPalette.MUTED))
            }
        }
        val bodyText = msg.content?.takeIf { it.isNotBlank() && !ChatMessagePermissions.isStickerMessage(it) }
            ?: if (msg.attachments.isNotEmpty()) context.getString(R.string.chat_reply_attachment_fallback) else context.getString(R.string.chat_no_content)
        val snippetView = TextView(context).apply {
            text = highlightMatches(bodyText, highlightQuery)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(ChatDialogPalette.TEXT)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.cripple(ChatDialogPalette.CARD_BG, 12f, ChatDialogPalette.CARD_STROKE)
            setPadding(context.cdp(12), context.cdp(10), context.cdp(12), context.cdp(10))
            isClickable = true
            isFocusable = true
            contentDescription = "${msg.authorName}: $bodyText · ${context.getString(R.string.chat_search_jump_desc)}"
            addView(header, LinearLayout.LayoutParams(-1, -2))
            addView(snippetView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(4) })
            if (msg.attachments.isNotEmpty()) {
                addView(
                    context.clabel(
                        context.getString(R.string.chat_search_attachments_count, msg.attachments.size),
                        11.5f,
                        ChatDialogPalette.LAVENDER,
                    ),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.cdp(4) },
                )
            }
            setOnClickListener {
                dialog.dismiss()
                onJumpToMessage(msg.id)
            }
        }
    }

    private fun highlightMatches(source: String, query: String): CharSequence {
        if (query.isBlank()) return source
        val spannable = SpannableString(source)
        var start = source.indexOf(query, startIndex = 0, ignoreCase = true)
        while (start >= 0 && start < source.length) {
            val end = (start + query.length).coerceAtMost(source.length)
            spannable.setSpan(BackgroundColorSpan(0x557C6CF6), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(ForegroundColorSpan(Color.WHITE), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            start = source.indexOf(query, startIndex = end, ignoreCase = true)
        }
        return spannable
    }

    fun show() {
        dialog.show()
        dialog.configureSheetWindow(context)
        queryInput.requestFocus()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}

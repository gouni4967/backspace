package com.backspace.mobile

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.*
import android.text.*
import android.util.TypedValue
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*

internal data class IncomingFriendRequest(val id: String, val displayName: String, val username: String)

internal class AddFriendDialog(
    private val context: Context,
    private val onRespond: (IncomingFriendRequest, Boolean) -> Unit,
    private val onRefreshPending: () -> Unit,
    private val onSend: (String) -> Unit,
) {
    private val density = context.resources.displayMetrics.density
    private val inputBg = box(0xFF121219.toInt(), 12f, 0xFF2E2E3E.toInt(), 1.5f)
    private val input = EditText(context)
    private val errorView = TextView(context)
    private val cancelBtn = TextView(context)
    private val sendBtn = TextView(context)
    private val pendingTitle = label(context, context.getString(R.string.add_friend_incoming_title), 0xFFC4B5FD.toInt(), 13.5f, true)
    private val refreshPendingBtn = label(context, context.getString(R.string.common_refresh), 0xFFC4B5FD.toInt(), 12f, true)
    private val pendingErrorView = TextView(context)
    private val pendingStatusView = label(context, context.getString(R.string.add_friend_incoming_loading), 0xFF9494AC.toInt(), 12.5f, false)
    private val pendingList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val dialog = Dialog(context)
    private var sending = false
    private var hasError = false

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.apply { requestWindowFeature(Window.FEATURE_NO_TITLE); setCancelable(true); setCanceledOnTouchOutside(true) }
        input.apply {
            hint = context.getString(R.string.add_friend_username_hint); setHintTextColor(0xFF6B6B82.toInt()); setTextColor(0xFFF5F5FA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); background = inputBg; minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)); isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND; setImeActionLabel(context.getString(R.string.add_friend_ime_action), EditorInfo.IME_ACTION_SEND)
            filters = arrayOf(InputFilter.LengthFilter(32))
            setOnFocusChangeListener { _, _ -> updateInputStroke() }
            setOnEditorActionListener { _, id, ev ->
                val go = id == EditorInfo.IME_ACTION_SEND || id == EditorInfo.IME_ACTION_DONE ||
                    (ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev?.action == KeyEvent.ACTION_UP)
                if (go) submit()
                go
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) = Unit
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { if (hasError) showError("") }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        errorView.apply {
            visibility = View.GONE; background = box(0xFF2B1A22.toInt(), 10f, 0xFF66303E.toInt(), 1f)
            setTextColor(0xFFFF7A88.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        setupBtn(cancelBtn, context.getString(R.string.common_cancel), 0xFFD4D4E4.toInt(), 0xFF242432.toInt(), 0xFF353548.toInt()) { if (!sending) dismiss() }
        setupBtn(sendBtn, context.getString(R.string.add_friend_send), Color.WHITE, 0xFF7C6CF6.toInt(), 0xFF9385FA.toInt()) { submit() }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(sendBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true; elevation = dpF(16f)
            background = box(0xFF1A1A23.toInt(), 20f, 0xFF2D2D3D.toInt(), 1f); setPadding(dp(22), dp(22), dp(22), dp(20))
            addView(label(context, context.getString(R.string.add_friend_title), 0xFFF5F5FA.toInt(), 19f, true))
            addView(label(context, context.getString(R.string.add_friend_subtitle), 0xFFA0A0B8.toInt(), 13.5f, false).apply { setLineSpacing(dpF(2f), 1f) }, lp(6))
            addView(label(context, context.getString(R.string.add_friend_username_label), 0xFFC8C8DC.toInt(), 12.5f, true), lp(18))
            addView(input, lp(8))
            addView(errorView, lp(10))
            addView(actions, lp(18))
            refreshPendingBtn.apply {
                gravity = Gravity.CENTER; minHeight = dp(32); setPadding(dp(10), dp(5), dp(10), dp(5)); isClickable = true; isFocusable = true
                background = RippleDrawable(ColorStateList.valueOf(0x2EC4B5FD), box(0xFF232135.toInt(), 999f, 0xFF3A3558.toInt(), 1f), null)
                setOnClickListener { onRefreshPending() }
            }
            pendingErrorView.apply {
                visibility = View.GONE; background = box(0xFF2B1A22.toInt(), 10f, 0xFF66303E.toInt(), 1f)
                setTextColor(0xFFFF7A88.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            pendingStatusView.apply { gravity = Gravity.CENTER; background = box(0xFF14141D.toInt(), 12f, 0xFF262636.toInt(), 1f); setPadding(dp(12), dp(12), dp(12), dp(12)) }
            addView(View(context).apply { setBackgroundColor(0xFF2C2C3D.toInt()) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply { topMargin = dp(18) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(pendingTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }); addView(refreshPendingBtn)
            }, lp(14))
            addView(pendingErrorView, lp(8)); addView(pendingStatusView, lp(10)); addView(pendingList, lp(10))
        }
        val cardW = minOf(context.resources.displayMetrics.widthPixels - dp(40), dp(400)).coerceAtLeast(dp(240))
        val scroll = ScrollView(context).apply { overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS; addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        val root = FrameLayout(context).apply {
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setOnClickListener { if (!sending) dismiss() }
            addView(scroll, FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setGravity(Gravity.CENTER)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.68f)
        }
    }

    fun show() { if (!dialog.isShowing) dialog.show() }
    fun dismiss() { if (dialog.isShowing) dialog.dismiss() }

    fun showError(message: String) {
        hasError = message.isNotBlank()
        errorView.text = message.trim()
        errorView.visibility = if (hasError) View.VISIBLE else View.GONE
        updateInputStroke()
    }

    fun setSending(sending: Boolean) {
        this.sending = sending
        dialog.setCancelable(!sending); dialog.setCanceledOnTouchOutside(!sending)
        input.isEnabled = !sending; cancelBtn.isEnabled = !sending; sendBtn.isEnabled = !sending
        cancelBtn.alpha = if (sending) 0.5f else 1f; sendBtn.alpha = if (sending) 0.65f else 1f
        sendBtn.text = if (sending) context.getString(R.string.add_friend_sending) else context.getString(R.string.add_friend_send)
    }

    fun setPendingRequests(requests: List<IncomingFriendRequest>, loading: Boolean, error: String? = null, busyIds: Set<String> = emptySet()) {
        pendingTitle.text = if (requests.isNotEmpty()) context.getString(R.string.add_friend_incoming_title_count, requests.size) else context.getString(R.string.add_friend_incoming_title)
        refreshPendingBtn.isEnabled = !loading; refreshPendingBtn.alpha = if (loading) 0.5f else 1f
        val err = error?.trim().orEmpty()
        pendingErrorView.text = err; pendingErrorView.visibility = if (err.isNotEmpty()) View.VISIBLE else View.GONE
        pendingList.removeAllViews()
        if (requests.isNotEmpty()) {
            pendingStatusView.visibility = View.GONE; pendingList.visibility = View.VISIBLE
            requests.forEachIndexed { idx, req -> pendingList.addView(buildPendingRow(req, req.id in busyIds), lp(if (idx == 0) 0 else 8)) }
        } else {
            pendingList.visibility = View.GONE
            pendingStatusView.text = if (loading) context.getString(R.string.add_friend_incoming_loading) else context.getString(R.string.add_friend_incoming_empty)
            pendingStatusView.visibility = View.VISIBLE
        }
    }

    private fun buildPendingRow(req: IncomingFriendRequest, busy: Boolean): View {
        val initials = req.displayName.trim().ifEmpty { req.username }.take(2).uppercase(java.util.Locale.ROOT).ifEmpty { "?" }
        val badge = label(context, initials, 0xFFF5F5FA.toInt(), 12.5f, true).apply { gravity = Gravity.CENTER; background = box(0xFF302951.toInt(), 10f, 0xFF4A3F7A.toInt(), 1f) }
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(context, req.displayName, 0xFFF5F5FA.toInt(), 14f, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            addView(label(context, "@${req.username}", 0xFF9494AC.toInt(), 12f, false).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, lp(1))
        }
        val rowActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(compactBtn(context.getString(R.string.add_friend_decline), 0xFFD4D4E4.toInt(), 0xFF242432.toInt(), 0xFF353548.toInt(), !busy) { onRespond(req, false) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(compactBtn(if (busy) context.getString(R.string.add_friend_processing) else context.getString(R.string.add_friend_accept), Color.WHITE, 0xFF7C6CF6.toInt(), 0xFF9385FA.toInt(), !busy) { onRespond(req, true) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; background = box(0xFF14141D.toInt(), 12f, 0xFF2C2C3E.toInt(), 1f); setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; addView(badge, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }); addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) })
            addView(rowActions, lp(10))
        }
    }

    private fun compactBtn(text: String, fg: Int, bg: Int, stroke: Int, enabled: Boolean, click: () -> Unit) =
        setupBtn(TextView(context), text, fg, bg, stroke) { if (enabled) click() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); minHeight = dp(38); setPadding(dp(10), dp(8), dp(10), dp(8))
            isEnabled = enabled; isClickable = enabled; isFocusable = enabled; alpha = if (enabled) 1f else 0.55f
        }

    private fun submit() {
        if (sending) return
        val username = input.text?.toString().orEmpty().trim()
        if (username.isEmpty()) { showError(context.getString(R.string.add_friend_empty_error)); input.requestFocus(); return }
        showError(""); onSend(username)
    }

    private fun updateInputStroke() = inputBg.setStroke(dpF(1.5f).toInt().coerceAtLeast(1), when { hasError -> 0xFFE05A6A.toInt(); input.hasFocus() -> 0xFF7C6CF6.toInt(); else -> 0xFF2E2E3E.toInt() })
    private fun setupBtn(v: TextView, text: String, fg: Int, bg: Int, stroke: Int, click: () -> Unit) = v.apply {
        this.text = text; setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER; minHeight = dp(48)
        setPadding(dp(14), dp(12), dp(14), dp(12)); isClickable = true; isFocusable = true; setOnClickListener { click() }
        background = RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), box(bg, 12f, stroke, 1f), null)
    }
    private fun label(ctx: Context, s: String, color: Int, sp: Float, bold: Boolean) = TextView(ctx).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun box(fill: Int, r: Float, stroke: Int, sw: Float) = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; setColor(fill); cornerRadius = dpF(r); setStroke(dpF(sw).toInt().coerceAtLeast(1), stroke) }
    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun dp(v: Int) = (v * density).toInt()
    private fun dpF(v: Float) = v * density
}

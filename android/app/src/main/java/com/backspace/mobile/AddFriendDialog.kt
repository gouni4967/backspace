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

internal class AddFriendDialog(context: Context, private val onSend: (String) -> Unit) {
    private val density = context.resources.displayMetrics.density
    private val inputBg = box(0xFF121219.toInt(), 12f, 0xFF2E2E3E.toInt(), 1.5f)
    private val input = EditText(context)
    private val errorView = TextView(context)
    private val cancelBtn = TextView(context)
    private val sendBtn = TextView(context)
    private val dialog = Dialog(context)
    private var sending = false
    private var hasError = false

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.apply { requestWindowFeature(Window.FEATURE_NO_TITLE); setCancelable(true); setCanceledOnTouchOutside(true) }
        input.apply {
            hint = "예: backspace_user"; setHintTextColor(0xFF6B6B82.toInt()); setTextColor(0xFFF5F5FA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); background = inputBg; minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)); isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND; setImeActionLabel("요청", EditorInfo.IME_ACTION_SEND)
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
        setupBtn(cancelBtn, "취소", 0xFFD4D4E4.toInt(), 0xFF242432.toInt(), 0xFF353548.toInt()) { if (!sending) dismiss() }
        setupBtn(sendBtn, "요청 보내기", Color.WHITE, 0xFF7C6CF6.toInt(), 0xFF9385FA.toInt()) { submit() }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(sendBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true; elevation = dpF(16f)
            background = box(0xFF1A1A23.toInt(), 20f, 0xFF2D2D3D.toInt(), 1f); setPadding(dp(22), dp(22), dp(22), dp(20))
            addView(label(context, "친구 추가", 0xFFF5F5FA.toInt(), 19f, true))
            addView(label(context, "상대방의 사용자 이름을 입력해 친구 요청을 보내세요.", 0xFFA0A0B8.toInt(), 13.5f, false).apply { setLineSpacing(dpF(2f), 1f) }, lp(6))
            addView(label(context, "사용자 이름", 0xFFC8C8DC.toInt(), 12.5f, true), lp(18))
            addView(input, lp(8))
            addView(errorView, lp(10))
            addView(actions, lp(18))
        }
        val cardW = minOf(context.resources.displayMetrics.widthPixels - dp(40), dp(400)).coerceAtLeast(dp(240))
        val root = FrameLayout(context).apply {
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setOnClickListener { if (!sending) dismiss() }
            addView(card, FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setGravity(Gravity.CENTER)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.68f)
        }
    }

    fun show() { if (!dialog.isShowing) dialog.show(); input.requestFocus() }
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
        sendBtn.text = if (sending) "전송 중..." else "요청 보내기"
    }

    private fun submit() {
        if (sending) return
        val username = input.text?.toString().orEmpty().trim()
        if (username.isEmpty()) { showError("사용자 이름을 입력해 주세요."); input.requestFocus(); return }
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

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
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class SpaceActionDialog(
    private val context: Context,
    private val onCreate: (name: String, visibility: String, description: String?) -> Unit,
    private val onJoin: (rawInvite: String) -> Unit,
    private val onRequestJoin: (spaceId: String, message: String?) -> Unit,
) {
    private enum class Tab { CREATE, JOIN }

    private val density = context.resources.displayMetrics.density
    private val dialog = Dialog(context)
    private var tab = Tab.CREATE
    private var visibility = "private"
    private var busy = false
    private var requestSpaceId: String? = null

    private val createTabBtn = TextView(context)
    private val joinTabBtn = TextView(context)
    private val createSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val joinSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val nameInput = field(context.getString(R.string.space_action_name_hint), 100)
    private val descInput = field(context.getString(R.string.space_action_desc_hint), 200, multiLine = true)
    private val visibilityButtons = LinkedHashMap<String, TextView>()
    private val inviteInput = field(context.getString(R.string.space_action_invite_hint), 256)
    private val requestNotice = label(context.getString(R.string.space_action_request_notice), 0xFFC4B5FD.toInt(), 12.5f, false).apply {
        background = box(0xFF26233D.toInt(), 10f, 0xFF423867.toInt(), 1f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        visibility = View.GONE
    }
    private val requestNoteInput = field(context.getString(R.string.space_action_request_note_hint), 200, multiLine = true).apply { visibility = View.GONE }
    private val statusView = TextView(context).apply {
        visibility = View.GONE
        background = box(0xFF2B1A22.toInt(), 10f, 0xFF66303E.toInt(), 1f)
        setTextColor(0xFFFF7A88.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
    }
    private val cancelBtn = TextView(context)
    private val submitBtn = TextView(context)

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.apply { requestWindowFeature(Window.FEATURE_NO_TITLE); setCancelable(true); setCanceledOnTouchOutside(true) }
        val clearOnEdit = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) = Unit
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) = clearMessage()
            override fun afterTextChanged(s: Editable?) = Unit
        }
        nameInput.addTextChangedListener(clearOnEdit)
        inviteInput.addTextChangedListener(clearOnEdit)

        setupTabBtn(createTabBtn, context.getString(R.string.space_action_tab_create)) { if (!busy) { tab = Tab.CREATE; requestSpaceId = null; clearMessage(); renderState() } }
        setupTabBtn(joinTabBtn, context.getString(R.string.space_action_tab_join)) { if (!busy) { tab = Tab.JOIN; clearMessage(); renderState() } }
        val tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = box(0xFF121219.toInt(), 12f, 0xFF2B2B3A.toInt(), 1f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(createTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            addView(joinTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        val visRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        VISIBILITY_KEYS.forEach { key ->
            val title = visibilityLabel(key)
            val chip = label(title, 0xFFD4D4E4.toInt(), 12.5f, true).apply {
                gravity = Gravity.CENTER; minHeight = dp(40); isClickable = true; isFocusable = true
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setOnClickListener { if (!busy) { this@SpaceActionDialog.visibility = key; renderState() } }
            }
            visibilityButtons[key] = chip
            visRow.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (visRow.childCount > 0) marginStart = dp(6)
            })
        }
        createSection.apply {
            addView(label(context.getString(R.string.space_action_name_label), 0xFFB8B8CC.toInt(), 12.5f, true), lp(14))
            addView(nameInput, lp(6))
            addView(label(context.getString(R.string.space_action_visibility_label), 0xFFB8B8CC.toInt(), 12.5f, true), lp(12))
            addView(visRow, lp(6))
            addView(label(context.getString(R.string.space_action_desc_label), 0xFFB8B8CC.toInt(), 12.5f, true), lp(12))
            addView(descInput, lp(6))
        }

        joinSection.apply {
            addView(label(context.getString(R.string.space_action_invite_label), 0xFFB8B8CC.toInt(), 12.5f, true), lp(14))
            addView(inviteInput, lp(6))
            addView(requestNotice, lp(10))
            addView(requestNoteInput, lp(8))
        }

        setupBtn(cancelBtn, context.getString(R.string.common_cancel), 0xFFD4D4E4.toInt(), 0xFF242432.toInt(), 0xFF353548.toInt()) { if (!busy) dismiss() }
        setupBtn(submitBtn, context.getString(R.string.space_action_tab_create), Color.WHITE, 0xFF7C6CF6.toInt(), 0xFF9385FA.toInt()) { submit() }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(submitBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true; elevation = dpF(16f)
            background = box(0xFF1A1A23.toInt(), 20f, 0xFF2D2D3D.toInt(), 1f)
            setPadding(dp(20), dp(20), dp(20), dp(18))
            addView(label(context.getString(R.string.space_action_title), 0xFFF5F5FA.toInt(), 19f, true))
            addView(label(context.getString(R.string.space_action_subtitle), 0xFF9494AC.toInt(), 13f, false), lp(4))
            addView(tabs, lp(14))
            addView(createSection, lp(0))
            addView(joinSection, lp(0))
            addView(statusView, lp(12))
            addView(actions, lp(16))
        }
        val scroll = ScrollView(context).apply { addView(card, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((context.resources.displayMetrics.widthPixels * 0.92f).toInt().coerceAtMost(dp(420)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        renderState()
    }

    fun show() = dialog.show()
    fun dismiss() = dialog.dismiss()

    fun setBusy(active: Boolean) {
        busy = active
        dialog.setCancelable(!active)
        dialog.setCanceledOnTouchOutside(!active)
        renderState()
    }

    fun showError(message: String) {
        statusView.background = box(0xFF2B1A22.toInt(), 10f, 0xFF66303E.toInt(), 1f)
        statusView.setTextColor(0xFFFF7A88.toInt())
        statusView.text = message
        statusView.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    fun showInfo(message: String) {
        statusView.background = box(0xFF1C2338.toInt(), 10f, 0xFF3A4B7A.toInt(), 1f)
        statusView.setTextColor(0xFFC4B5FD.toInt())
        statusView.text = message
        statusView.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    fun showJoinRequestForm(spaceId: String) {
        tab = Tab.JOIN
        requestSpaceId = spaceId
        clearMessage()
        renderState()
    }

    private fun clearMessage() { statusView.visibility = View.GONE }

    private fun renderState() {
        val isCreate = tab == Tab.CREATE
        createSection.visibility = if (isCreate) View.VISIBLE else View.GONE
        joinSection.visibility = if (isCreate) View.GONE else View.VISIBLE
        styleTabBtn(createTabBtn, isCreate)
        styleTabBtn(joinTabBtn, !isCreate)
        visibilityButtons.forEach { (key, chip) ->
            val on = key == visibility
            chip.background = box(if (on) 0xFF3B3165.toInt() else 0xFF14141D.toInt(), 10f, if (on) 0xFFC4B5FD.toInt() else 0xFF2E2E3E.toInt(), 1f)
            chip.setTextColor(if (on) 0xFFF5F5FA.toInt() else 0xFFA0A0AA.toInt())
            chip.isEnabled = !busy
        }
        val pendingReq = !isCreate && requestSpaceId != null
        requestNotice.visibility = if (pendingReq) View.VISIBLE else View.GONE
        requestNoteInput.visibility = if (pendingReq) View.VISIBLE else View.GONE
        inviteInput.isEnabled = !busy && !pendingReq
        nameInput.isEnabled = !busy
        descInput.isEnabled = !busy
        requestNoteInput.isEnabled = !busy
        cancelBtn.isEnabled = !busy
        submitBtn.isEnabled = !busy
        submitBtn.alpha = if (busy) 0.6f else 1f
        submitBtn.text = when {
            busy && isCreate -> context.getString(R.string.space_action_creating)
            busy && pendingReq -> context.getString(R.string.space_action_requesting)
            busy -> context.getString(R.string.space_action_joining)
            isCreate -> context.getString(R.string.space_action_tab_create)
            pendingReq -> context.getString(R.string.space_action_submit_request)
            else -> context.getString(R.string.space_action_tab_join)
        }
    }

    private fun submit() {
        if (busy) return
        clearMessage()
        if (tab == Tab.CREATE) {
            val name = nameInput.text?.toString().orEmpty().trim()
            if (name.isEmpty()) { showError(context.getString(R.string.space_action_name_required)); nameInput.requestFocus(); return }
            onCreate(name, visibility, descInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() })
            return
        }
        val reqId = requestSpaceId
        if (reqId != null) {
            onRequestJoin(reqId, requestNoteInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() })
            return
        }
        val invite = inviteInput.text?.toString().orEmpty().trim()
        if (invite.isEmpty()) { showError(context.getString(R.string.space_action_invite_required)); inviteInput.requestFocus(); return }
        onJoin(invite)
    }

    private fun visibilityLabel(key: String): String = when (key) {
        "request" -> context.getString(R.string.space_action_visibility_request)
        "public" -> context.getString(R.string.space_action_visibility_public)
        else -> context.getString(R.string.space_action_visibility_private)
    }

    private fun setupTabBtn(v: TextView, text: String, click: () -> Unit) = v.apply {
        this.text = text; gravity = Gravity.CENTER; minHeight = dp(40); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); isClickable = true; isFocusable = true; setOnClickListener { click() }
    }
    private fun styleTabBtn(v: TextView, selected: Boolean) {
        v.background = box(if (selected) 0xFF3B3165.toInt() else Color.TRANSPARENT, 9f, if (selected) 0xFF7C6CF6.toInt() else Color.TRANSPARENT, 1f)
        v.setTextColor(if (selected) 0xFFF5F5FA.toInt() else 0xFF9494AC.toInt())
    }
    private fun field(hintText: String, maxLen: Int, multiLine: Boolean = false) = EditText(context).apply {
        hint = hintText; setHintTextColor(0xFF6B6B82.toInt()); setTextColor(0xFFF5F5FA.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f); background = box(0xFF121219.toInt(), 12f, 0xFF2E2E3E.toInt(), 1.2f)
        minHeight = dp(46); setPadding(dp(12), dp(10), dp(12), dp(10)); filters = arrayOf(InputFilter.LengthFilter(maxLen))
        if (multiLine) { minLines = 2; maxLines = 4; gravity = Gravity.TOP } else { isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS }
    }
    private fun setupBtn(v: TextView, text: String, fg: Int, bg: Int, stroke: Int, click: () -> Unit) = v.apply {
        this.text = text; setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER; minHeight = dp(46)
        setPadding(dp(12), dp(10), dp(12), dp(10)); isClickable = true; isFocusable = true; setOnClickListener { click() }
        background = RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), box(bg, 12f, stroke, 1f), null)
    }
    private fun label(s: String, color: Int, sp: Float, bold: Boolean) = TextView(context).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun box(fill: Int, r: Float, stroke: Int, sw: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE; setColor(fill); cornerRadius = dpF(r)
        if (stroke != Color.TRANSPARENT) setStroke(dpF(sw).toInt().coerceAtLeast(1), stroke)
    }
    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun dp(v: Int) = (v * density).toInt()
    private fun dpF(v: Float) = v * density

    private companion object {
        val VISIBILITY_KEYS = listOf("private", "request", "public")
    }
}

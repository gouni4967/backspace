package com.backspace.mobile

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.net.BackspaceApi
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

internal class AdminStreamingView(private val act: AppCompatActivity) : LinearLayout(act) {
    private var token: String? = null
    private var reqId = 0
    private var loaded: InstanceStreamingLimits? = null
    private var syncing = false
    private var saving = false

    private val allowedResolutions = LinkedHashSet<String>()
    private val allowedFramerates = LinkedHashSet<Int>()
    private val matrixOverrides = LinkedHashMap<String, Int>()
    private val matrixInputs = LinkedHashMap<String, EditText>()
    private val resPills = LinkedHashMap<String, TextView>()
    private val fpsPills = LinkedHashMap<Int, TextView>()
    private val stepPresetPills = LinkedHashMap<Int, TextView>()

    private val loadStatusText = txt("", 13f, C_MUTED)
    private val retryBtn = btn(act.getString(R.string.common_retry), C_ACTIVE, C_ACCENT) {
        token?.let { load(it, force = true) }
    }.apply { visibility = GONE }
    private val loadBox = card().apply {
        addView(loadStatusText)
        addView(retryBtn, lp(10, 0))
    }

    private val contentBox = LinearLayout(act).apply {
        orientation = VERTICAL
        visibility = GONE
    }

    private val errorBanner = txt("", 12.5f, C_ERR).apply {
        background = box(C_ERR_BG, 12, C_ERR_BORDER)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
    }
    private val highEndWarning = txt(act.getString(R.string.admin_streaming_high_end_warning), 12f, C_WARN).apply {
        background = box(C_WARN_BG, 12, C_WARN)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
    }
    private val cappedWarning = txt("", 12f, C_WARN).apply {
        background = box(C_WARN_BG, 12, C_WARN)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
    }

    private val customBitrateSwitch = toggle {
        if (!syncing) syncActionButtons()
    }
    private val minBitratePreview = txt("", 12f, C_SOFT, true)
    private val maxBitratePreview = txt("", 12f, C_SOFT, true)
    private val stepBitratePreview = txt("", 12f, C_SOFT, true)
    private val minBitrateInput = numberField("100..1000000")
    private val maxBitrateInput = numberField("500..1000000")
    private val stepBitrateInput = numberField("50..5000")

    private val matrixScaleLabel = txt(act.getString(R.string.admin_streaming_matrix_scale, 100), 12.5f, C_SOFT, true)
    private val matrixScaleSeek = SeekBar(act).apply {
        max = 150 // 50%..200%
        progress = 50
        progressTintList = ColorStateList.valueOf(C_ACCENT)
        thumbTintList = ColorStateList.valueOf(C_SOFT)
        progressBackgroundTintList = ColorStateList.valueOf(C_BORDER)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 50 + progress
                matrixScaleLabel.text = act.getString(R.string.admin_streaming_matrix_scale, pct)
                if (fromUser && !syncing) {
                    applyMatrixScale(pct)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }
    private val resetMatrixBtn = btn(act.getString(R.string.admin_streaming_matrix_reset_all), C_CARD, C_BORDER) {
        resetMatrixOverrides()
    }
    private val matrixRowsContainer = LinearLayout(act).apply { orientation = VERTICAL }

    private val resetBtn = btn(act.getString(R.string.common_reset), C_CARD, C_BORDER) {
        loaded?.let(::bindLimits)
    }
    private val saveBtn = btn(act.getString(R.string.common_save), C_ACCENT) { saveLimits() }

    init {
        orientation = VERTICAL
        addView(loadBox, lp(0, 12))
        addView(contentBox, lp(0, 0))

        contentBox.addView(errorBanner, lp(0, 10))

        contentBox.addView(card().apply {
            addView(
                toggleRow(
                    act.getString(R.string.admin_streaming_custom_bitrate_title),
                    act.getString(R.string.admin_streaming_custom_bitrate_desc),
                    customBitrateSwitch,
                ),
            )
            addView(divider(), lp(12, 12))
            addView(txt(act.getString(R.string.admin_streaming_bitrate_section), 13f, C_TEXT, true), lp(0, 8))

            addView(labelRow(act.getString(R.string.admin_streaming_min_bitrate), minBitratePreview))
            addView(minBitrateInput, lp(6, 10))
            addView(labelRow(act.getString(R.string.admin_streaming_max_bitrate), maxBitratePreview))
            addView(maxBitrateInput, lp(6, 10))
            addView(labelRow(act.getString(R.string.admin_streaming_step_bitrate), stepBitratePreview))
            addView(stepBitrateInput, lp(6, 8))

            StreamingConstants.STEP_PRESETS.chunked(3).forEachIndexed { rowIdx, presets ->
                val row = LinearLayout(act).apply { orientation = HORIZONTAL }
                presets.forEachIndexed { colIdx, value ->
                    val pill = txt(value.toString(), 12f, C_TEXT, true).apply {
                        gravity = Gravity.CENTER
                        minHeight = dp(36)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            if (saving) return@setOnClickListener
                            stepBitrateInput.setText(value.toString())
                        }
                    }
                    stepPresetPills[value] = pill
                    row.addView(pill, LayoutParams(0, -2, 1f).apply {
                        if (colIdx > 0) marginStart = dp(6)
                    })
                }
                addView(row, lp(if (rowIdx == 0) 0 else 6, 0))
            }
        }, lp(0, 12))

        contentBox.addView(card().apply {
            addView(txt(act.getString(R.string.admin_streaming_resolutions_title), 14f, C_TEXT, true))
            addView(txt(act.getString(R.string.admin_streaming_resolutions_desc), 12f, C_MUTED), lp(3, 10))
            StreamingConstants.ALL_RESOLUTIONS.chunked(3).forEachIndexed { rowIdx, group ->
                val row = LinearLayout(act).apply { orientation = HORIZONTAL }
                group.forEachIndexed { colIdx, key ->
                    val pill = txt(resolutionLabel(key), 12.5f, C_TEXT, true).apply {
                        gravity = Gravity.CENTER
                        minHeight = dp(40)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { toggleResolution(key) }
                    }
                    resPills[key] = pill
                    row.addView(pill, LayoutParams(0, -2, 1f).apply {
                        if (colIdx > 0) marginStart = dp(6)
                    })
                }
                addView(row, lp(if (rowIdx == 0) 0 else 6, 0))
            }

            addView(divider(), lp(14, 12))
            addView(txt(act.getString(R.string.admin_streaming_framerates_title), 14f, C_TEXT, true))
            addView(txt(act.getString(R.string.admin_streaming_framerates_desc), 12f, C_MUTED), lp(3, 10))
            StreamingConstants.STANDARD_FRAMERATES.chunked(3).forEachIndexed { rowIdx, group ->
                val row = LinearLayout(act).apply { orientation = HORIZONTAL }
                group.forEachIndexed { colIdx, fps ->
                    val pill = txt("${fps}fps", 12.5f, C_TEXT, true).apply {
                        gravity = Gravity.CENTER
                        minHeight = dp(40)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { toggleFramerate(fps) }
                    }
                    fpsPills[fps] = pill
                    row.addView(pill, LayoutParams(0, -2, 1f).apply {
                        if (colIdx > 0) marginStart = dp(6)
                    })
                }
                addView(row, lp(if (rowIdx == 0) 0 else 6, 0))
            }
            addView(highEndWarning, lp(12, 0))
        }, lp(0, 12))

        contentBox.addView(card().apply {
            addView(txt(act.getString(R.string.admin_streaming_matrix_title), 14f, C_TEXT, true))
            addView(txt(act.getString(R.string.admin_streaming_matrix_desc), 12f, C_MUTED), lp(3, 10))
            val scaleHeader = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(matrixScaleLabel, LayoutParams(0, -2, 1f))
                addView(resetMatrixBtn, LayoutParams(-2, -2))
            }
            addView(scaleHeader)
            addView(matrixScaleSeek, lp(6, 10))
            addView(cappedWarning, lp(0, 10))
            addView(matrixRowsContainer)
        }, lp(0, 12))

        contentBox.addView(LinearLayout(act).apply {
            orientation = HORIZONTAL
            addView(resetBtn, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(saveBtn, LayoutParams(0, -2, 1f))
        }, lp(0, 14))

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncing) return
                updateBitrateReadouts()
                updateCappedWarning()
                syncActionButtons()
            }
        }
        minBitrateInput.addTextChangedListener(watcher)
        maxBitrateInput.addTextChangedListener(watcher)
        stepBitrateInput.addTextChangedListener(watcher)
    }

    fun reset() {
        reqId++
        token = null
        loaded = null
        saving = false
        allowedResolutions.clear()
        allowedFramerates.clear()
        matrixOverrides.clear()
        matrixInputs.clear()
        matrixRowsContainer.removeAllViews()
        errorBanner.visibility = GONE
        contentBox.visibility = GONE
        loadBox.visibility = VISIBLE
        loadStatusText.text = ""
        retryBtn.visibility = GONE
    }

    fun load(authToken: String, force: Boolean = false) {
        if (!force && token == authToken && loaded != null) return
        token = authToken
        val req = ++reqId
        saving = false
        errorBanner.visibility = GONE
        if (loaded == null || force) {
            contentBox.visibility = GONE
            loadBox.visibility = VISIBLE
            loadStatusText.text = act.getString(R.string.admin_streaming_loading)
            loadStatusText.setTextColor(C_MUTED)
            retryBtn.visibility = GONE
        }
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.getStreamingLimits(authToken) }
            if (req != reqId || token != authToken) return@launch
            res.onSuccess { limits ->
                loaded = limits
                loadBox.visibility = GONE
                contentBox.visibility = VISIBLE
                bindLimits(limits)
            }.onFailure { err ->
                // Never fabricate fallback defaults when the server request fails.
                loaded = null
                contentBox.visibility = GONE
                loadBox.visibility = VISIBLE
                loadStatusText.text = err.message ?: act.getString(R.string.admin_streaming_load_failed)
                loadStatusText.setTextColor(C_ERR)
                retryBtn.visibility = VISIBLE
            }
        }
    }

    private fun bindLimits(limits: InstanceStreamingLimits) {
        syncing = true
        errorBanner.visibility = GONE
        customBitrateSwitch.isChecked = limits.allowCustomBitrate
        minBitrateInput.setText(limits.minBitrateKbps.toString())
        maxBitrateInput.setText(limits.maxBitrateKbps.toString())
        stepBitrateInput.setText(limits.bitrateStepKbps.toString())
        allowedResolutions.clear()
        allowedResolutions.addAll(limits.allowedResolutions)
        allowedFramerates.clear()
        allowedFramerates.addAll(limits.allowedFramerates)
        matrixOverrides.clear()
        limits.bitrateMatrixOverrides?.let { matrixOverrides.putAll(it) }
        matrixScaleSeek.progress = 50
        matrixScaleLabel.text = act.getString(R.string.admin_streaming_matrix_scale, 100)
        syncing = false

        updateBitrateReadouts()
        renderOptionPills()
        rebuildMatrixEditor()
        updateCappedWarning()
        syncActionButtons()
    }

    private fun toggleResolution(key: String) {
        if (saving) return
        if (key in allowedResolutions) {
            if (allowedResolutions.size <= 1) return
            allowedResolutions.remove(key)
        } else {
            allowedResolutions.add(key)
        }
        renderOptionPills()
        rebuildMatrixEditor()
        updateCappedWarning()
        syncActionButtons()
    }

    private fun toggleFramerate(fps: Int) {
        if (saving) return
        if (fps in allowedFramerates) {
            if (allowedFramerates.size <= 1) return
            allowedFramerates.remove(fps)
        } else {
            allowedFramerates.add(fps)
        }
        renderOptionPills()
        rebuildMatrixEditor()
        updateCappedWarning()
        syncActionButtons()
    }

    private fun applyMatrixScale(percent: Int) {
        if (saving) return
        matrixOverrides.clear()
        val factor = percent / 100.0
        for (res in StreamingConstants.STANDARD_RESOLUTIONS) {
            for (fps in StreamingConstants.STANDARD_FRAMERATES) {
                val base = StreamingConstants.defaultMatrixKbps(res, fps)
                val scaled = ((base * factor) / 100.0).roundToInt() * 100
                val clamped = scaled.coerceIn(1, StreamingConstants.BITRATE_CEILING)
                if (clamped != base) {
                    matrixOverrides["${res}_${fps}"] = clamped
                }
            }
        }
        rebuildMatrixEditor()
        updateCappedWarning()
        syncActionButtons()
    }

    private fun resetMatrixOverrides() {
        if (saving) return
        syncing = true
        matrixOverrides.clear()
        matrixScaleSeek.progress = 50
        matrixScaleLabel.text = act.getString(R.string.admin_streaming_matrix_scale, 100)
        syncing = false
        rebuildMatrixEditor()
        updateCappedWarning()
        syncActionButtons()
    }

    private fun rebuildMatrixEditor() {
        matrixRowsContainer.removeAllViews()
        matrixInputs.clear()
        val numericRes = StreamingConstants.STANDARD_RESOLUTIONS.filter { it.toString() in allowedResolutions }
        val sortedFps = StreamingConstants.STANDARD_FRAMERATES.filter { it in allowedFramerates }
        if (numericRes.isEmpty() || sortedFps.isEmpty()) return

        val maxKbps = maxBitrateInput.text.toString().trim().toIntOrNull() ?: Int.MAX_VALUE
        numericRes.forEachIndexed { rIdx, res ->
            matrixRowsContainer.addView(
                txt(resolutionLabel(res.toString()), 12.5f, C_SOFT, true),
                lp(if (rIdx == 0) 0 else 10, 6),
            )
            sortedFps.chunked(2).forEachIndexed { rowIdx, fpsPair ->
                val row = LinearLayout(act).apply { orientation = HORIZONTAL }
                fpsPair.forEachIndexed { cIdx, fps ->
                    val key = "${res}_${fps}"
                    val defaultVal = StreamingConstants.defaultMatrixKbps(res, fps)
                    val currentVal = matrixOverrides[key] ?: defaultVal
                    val cell = LinearLayout(act).apply {
                        orientation = VERTICAL
                        val label = txt("${fps}fps", 11.5f, C_MUTED, true)
                        val input = numberField(defaultVal.toString()).apply {
                            setText(currentVal.toString())
                            isEnabled = !saving
                            background = matrixInputBg(currentVal, defaultVal, maxKbps)
                            addTextChangedListener(object : TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                                override fun afterTextChanged(s: Editable?) {
                                    if (syncing) return
                                    val parsed = s?.toString()?.trim()?.toIntOrNull()
                                    if (parsed == null || parsed == defaultVal) {
                                        matrixOverrides.remove(key)
                                    } else {
                                        matrixOverrides[key] = parsed
                                    }
                                    val curMax = maxBitrateInput.text.toString().trim().toIntOrNull() ?: Int.MAX_VALUE
                                    background = matrixInputBg(parsed ?: defaultVal, defaultVal, curMax)
                                    updateCappedWarning()
                                    syncActionButtons()
                                }
                            })
                        }
                        matrixInputs[key] = input
                        addView(label)
                        addView(input, lp(4, 0))
                    }
                    row.addView(cell, LayoutParams(0, -2, 1f).apply {
                        if (cIdx > 0) marginStart = dp(8)
                    })
                }
                if (fpsPair.size == 1) {
                    row.addView(View(act), LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
                }
                matrixRowsContainer.addView(row, lp(if (rowIdx == 0) 0 else 6, 0))
            }
        }
    }

    private fun matrixInputBg(value: Int, defaultVal: Int, maxKbps: Int): GradientDrawable {
        val stroke = when {
            value > maxKbps -> C_WARN
            value != defaultVal -> C_ACCENT
            else -> C_BORDER
        }
        return box(C_CARD, 10, stroke)
    }

    private fun renderOptionPills() {
        resPills.forEach { (key, view) ->
            val on = key in allowedResolutions
            val label = resolutionLabel(key)
            view.isSelected = on
            view.isEnabled = !saving
            view.contentDescription = if (on) act.getString(R.string.common_selected_a11y, label) else label
            view.background = box(if (on) C_ACTIVE else C_CARD, 10, if (on) C_SOFT else C_BORDER)
            view.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        fpsPills.forEach { (fps, view) ->
            val on = fps in allowedFramerates
            val label = "${fps}fps"
            view.isSelected = on
            view.isEnabled = !saving
            view.contentDescription = if (on) act.getString(R.string.common_selected_a11y, label) else label
            view.background = box(if (on) C_ACTIVE else C_CARD, 10, if (on) C_SOFT else C_BORDER)
            view.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        val hasHighRes = allowedResolutions.any {
            it == "native" || (it.toIntOrNull() ?: 0) >= StreamingConstants.HIGH_END_RESOLUTION_THRESHOLD
        }
        val hasHighFps = allowedFramerates.any { it >= StreamingConstants.HIGH_END_FRAMERATE_THRESHOLD }
        highEndWarning.visibility = if (hasHighRes || hasHighFps) VISIBLE else GONE
    }

    private fun updateBitrateReadouts() {
        val minVal = minBitrateInput.text.toString().trim().toIntOrNull()
        val maxVal = maxBitrateInput.text.toString().trim().toIntOrNull()
        val stepVal = stepBitrateInput.text.toString().trim().toIntOrNull()
        minBitratePreview.text = minVal?.let(::formatKbps).orEmpty()
        maxBitratePreview.text = maxVal?.let(::formatKbps).orEmpty()
        stepBitratePreview.text = stepVal?.let(::formatKbps).orEmpty()
        stepPresetPills.forEach { (preset, pill) ->
            val on = stepVal == preset
            pill.isSelected = on
            pill.background = box(if (on) C_ACTIVE else C_CARD, 9, if (on) C_SOFT else C_BORDER)
            pill.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        // Update matrix cell borders against current maxBitrate
        val curMax = maxVal ?: Int.MAX_VALUE
        matrixInputs.forEach { (key, edit) ->
            val parts = key.split('_')
            val res = parts.getOrNull(0)?.toIntOrNull() ?: return@forEach
            val fps = parts.getOrNull(1)?.toIntOrNull() ?: return@forEach
            val defVal = StreamingConstants.defaultMatrixKbps(res, fps)
            val curVal = edit.text.toString().trim().toIntOrNull() ?: defVal
            edit.background = matrixInputBg(curVal, defVal, curMax)
        }
    }

    private fun updateCappedWarning() {
        val maxKbps = maxBitrateInput.text.toString().trim().toIntOrNull()
        if (maxKbps == null) {
            cappedWarning.visibility = GONE
            return
        }
        val numericRes = StreamingConstants.STANDARD_RESOLUTIONS.filter { it.toString() in allowedResolutions }
        val sortedFps = StreamingConstants.STANDARD_FRAMERATES.filter { it in allowedFramerates }
        var anyCapped = false
        for (res in numericRes) {
            for (fps in sortedFps) {
                val eff = matrixOverrides["${res}_${fps}"] ?: StreamingConstants.defaultMatrixKbps(res, fps)
                if (eff > maxKbps) {
                    anyCapped = true
                    break
                }
            }
            if (anyCapped) break
        }
        if (anyCapped) {
            cappedWarning.text = act.getString(R.string.admin_streaming_matrix_capped_warning, formatKbps(maxKbps))
            cappedWarning.visibility = VISIBLE
        } else {
            cappedWarning.visibility = GONE
        }
    }

    private fun hasUnsavedChanges(): Boolean {
        val base = loaded ?: return false
        if (customBitrateSwitch.isChecked != base.allowCustomBitrate) return true
        if (minBitrateInput.text.toString().trim().toIntOrNull() != base.minBitrateKbps) return true
        if (maxBitrateInput.text.toString().trim().toIntOrNull() != base.maxBitrateKbps) return true
        if (stepBitrateInput.text.toString().trim().toIntOrNull() != base.bitrateStepKbps) return true
        if (allowedResolutions.toSet() != base.allowedResolutions.toSet()) return true
        if (allowedFramerates.toSet() != base.allowedFramerates.toSet()) return true
        val cleanCur = cleanedOverrides()
        val baseOverrides = base.bitrateMatrixOverrides.orEmpty()
        if (cleanCur != baseOverrides) return true
        return false
    }

    private fun cleanedOverrides(): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (res in StreamingConstants.STANDARD_RESOLUTIONS) {
            for (fps in StreamingConstants.STANDARD_FRAMERATES) {
                val k = "${res}_${fps}"
                val v = matrixOverrides[k] ?: continue
                if (v != StreamingConstants.defaultMatrixKbps(res, fps)) {
                    out[k] = v
                }
            }
        }
        return out
    }

    private fun syncActionButtons() {
        val ready = loaded != null && !saving
        customBitrateSwitch.isEnabled = ready
        minBitrateInput.isEnabled = ready
        maxBitrateInput.isEnabled = ready
        stepBitrateInput.isEnabled = ready
        matrixScaleSeek.isEnabled = ready
        resetMatrixBtn.isEnabled = ready && matrixOverrides.isNotEmpty()
        resetMatrixBtn.alpha = if (resetMatrixBtn.isEnabled) 1f else 0.45f
        stepPresetPills.values.forEach { it.isEnabled = ready }
        matrixInputs.values.forEach { it.isEnabled = ready }
        resPills.values.forEach { it.isEnabled = ready }
        fpsPills.values.forEach { it.isEnabled = ready }

        val dirty = hasUnsavedChanges()
        resetBtn.isEnabled = ready && dirty
        resetBtn.alpha = if (resetBtn.isEnabled) 1f else 0.45f
        saveBtn.isEnabled = ready && dirty
        saveBtn.alpha = if (saveBtn.isEnabled) 1f else 0.5f
        saveBtn.text = act.getString(if (saving) R.string.common_saving else R.string.common_save)
    }

    private fun saveLimits() {
        val auth = token ?: return
        if (saving || loaded == null) return
        errorBanner.visibility = GONE

        val minKbps = minBitrateInput.text.toString().trim().toIntOrNull()
        val maxKbps = maxBitrateInput.text.toString().trim().toIntOrNull()
        val stepKbps = stepBitrateInput.text.toString().trim().toIntOrNull()

        if (minKbps == null || minKbps !in StreamingConstants.MIN_BITRATE_FLOOR..StreamingConstants.BITRATE_CEILING) {
            showError(act.getString(R.string.admin_streaming_err_min_range)); return
        }
        if (maxKbps == null || maxKbps !in StreamingConstants.MAX_BITRATE_FLOOR..StreamingConstants.BITRATE_CEILING) {
            showError(act.getString(R.string.admin_streaming_err_max_range)); return
        }
        if (minKbps >= maxKbps) {
            showError(act.getString(R.string.admin_streaming_err_min_below_max)); return
        }
        if (stepKbps == null || stepKbps !in StreamingConstants.MIN_STEP_KBPS..StreamingConstants.MAX_STEP_KBPS) {
            showError(act.getString(R.string.admin_streaming_err_step_range)); return
        }
        if (allowedResolutions.isEmpty()) {
            showError(act.getString(R.string.admin_streaming_err_res_empty)); return
        }
        if (allowedFramerates.isEmpty()) {
            showError(act.getString(R.string.admin_streaming_err_fps_empty)); return
        }

        // Validate visible matrix inputs explicitly so invalid blank/0/overflow entries are caught before PATCH.
        val finalOverrides = LinkedHashMap<String, Int>()
        for ((k, v) in cleanedOverrides()) {
            if (v !in 1..StreamingConstants.BITRATE_CEILING) {
                showError(act.getString(R.string.admin_streaming_err_matrix_value, k)); return
            }
            finalOverrides[k] = v
        }
        matrixInputs.forEach { (key, edit) ->
            val raw = edit.text.toString().trim().toIntOrNull()
            if (raw == null || raw !in 1..StreamingConstants.BITRATE_CEILING) {
                showError(act.getString(R.string.admin_streaming_err_matrix_value, key)); return
            }
        }

        val sortedNumericRes = allowedResolutions.mapNotNull { it.toIntOrNull() }.sorted()
        val resJson = JSONArray().apply {
            sortedNumericRes.forEach { put(it) }
            if ("native" in allowedResolutions) put("native")
        }
        val sortedFps = allowedFramerates.sorted()
        val fpsJson = JSONArray().apply { sortedFps.forEach { put(it) } }
        val maxRes = sortedNumericRes.maxOrNull() ?: loaded?.maxResolution?.takeIf { it in StreamingConstants.STANDARD_RESOLUTIONS } ?: 1080
        val maxFps = sortedFps.maxOrNull() ?: 60

        val payload = JSONObject()
            .put("minBitrateKbps", minKbps)
            .put("maxBitrateKbps", maxKbps)
            .put("bitrateStepKbps", stepKbps)
            .put("allowedResolutions", resJson)
            .put("allowedFramerates", fpsJson)
            .put("maxResolution", maxRes)
            .put("maxFramerate", maxFps)
            .put("allowCustomBitrate", customBitrateSwitch.isChecked)

        if (finalOverrides.isEmpty()) {
            payload.put("bitrateMatrixOverrides", JSONObject.NULL)
        } else {
            val mapObj = JSONObject()
            finalOverrides.forEach { (k, v) -> mapObj.put(k, v) }
            payload.put("bitrateMatrixOverrides", mapObj)
        }

        val req = ++reqId
        saving = true
        syncActionButtons()
        act.lifecycleScope.launch {
            val res = runCatching { BackspaceApi.updateStreamingLimits(auth, payload) }
            if (req != reqId || token != auth) return@launch
            saving = false
            res.onSuccess { updated ->
                loaded = updated
                bindLimits(updated)
                Toast.makeText(act, act.getString(R.string.admin_streaming_saved), Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                showError(err.message ?: act.getString(R.string.admin_streaming_save_failed))
                syncActionButtons()
            }
        }
    }

    private fun showError(msg: String) {
        errorBanner.text = msg
        errorBanner.visibility = VISIBLE
    }

    private fun resolutionLabel(key: String): String = when (key) {
        "native" -> act.getString(R.string.admin_streaming_res_native)
        "2160" -> "4K"
        else -> "${key}p"
    }

    private fun formatKbps(kbps: Int): String {
        val nf = NumberFormat.getIntegerInstance(Locale.US)
        return if (kbps >= 1000) {
            val mbps = kbps / 1000.0
            val mbpsStr = if (kbps % 1000 == 0) "${kbps / 1000}" else String.format(Locale.US, "%.1f", mbps)
            "${nf.format(kbps)} kbps ($mbpsStr Mbps)"
        } else {
            "${nf.format(kbps)} kbps"
        }
    }

    private fun labelRow(label: String, preview: TextView) = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(txt(label, 12f, C_MUTED, true), LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        addView(preview, LayoutParams(-2, -2))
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
                addView(txt(title, 14f, C_TEXT, true))
                addView(txt(desc, 12f, C_MUTED), lp(2, 0))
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

    private fun numberField(hintText: String) = EditText(act).apply {
        hint = hintText
        setTextColor(C_TEXT)
        setHintTextColor(C_MUTED)
        textSize = 14f
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_NUMBER
        background = box(C_CARD, 10, C_BORDER)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        filters = arrayOf(InputFilter.LengthFilter(7))
    }

    private fun btn(label: String, fill: Int, stroke: Int = 0, click: () -> Unit) = Button(act).apply {
        text = label
        isAllCaps = false
        minHeight = dp(44)
        setTextColor(C_TEXT)
        background = box(fill, 12, stroke)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { click() }
    }

    private fun divider() = View(act).apply {
        setBackgroundColor(C_BORDER)
        layoutParams = LayoutParams(-1, dp(1).coerceAtLeast(1))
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
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt()
        val C_ERR = 0xFFFDA4AF.toInt(); val C_ERR_BG = 0xFF2B1A22.toInt(); val C_ERR_BORDER = 0xFF66303E.toInt()
        val C_WARN = 0xFFFBBF24.toInt(); val C_WARN_BG = 0xFF2D2518.toInt()
    }
}

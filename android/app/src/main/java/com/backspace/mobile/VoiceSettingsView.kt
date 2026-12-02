package com.backspace.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.data.AppSettings
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.voice.VoicePhase
import com.backspace.mobile.voice.VoiceSessionService
import com.backspace.mobile.voice.VoiceStateStore
import com.backspace.mobile.voice.VoiceUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class VoiceSettingsView(
    private val act: AppCompatActivity,
    private val onRequestMicPermission: () -> Unit,
) : LinearLayout(act) {
    private val store = AppSettingsStore(act)
    private var syncing = false
    private var stateJob: Job? = null
    private var meterJob: Job? = null
    private var testToneJob: Job? = null

    private val micPermBanner = LinearLayout(act).apply {
        orientation = VERTICAL
        background = box(C_ACTIVE, 12, C_ACCENT)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
        addView(txt("마이크 접근 권한이 없어요.", 13f, C_TEXT, true))
        addView(txt("음성 채널에서 말하려면 마이크 권한을 허용하세요.", 12f, C_SOFT), lpTop(3, 8))
        addView(btn("마이크 접근 허용", C_ACCENT, C_TEXT) { onRequestMicPermission() })
    }

    private val inputVolValue = txt("100%", 12f, C_SOFT, true)
    private val inputVolSeek = purpleSeekBar { percent ->
        inputVolValue.text = "${percent}%"
        updateSettings { it.copy(inputVolumePercent = percent) }
    }
    private val meterBars = ArrayList<View>(METER_BAR_COUNT)
    private val meterHint = txt("음성 채널에 참가하면 입력 레벨 미터가 활성화돼요.", 12f, C_MUTED)

    private val routeButtons = LinkedHashMap<String, TextView>()
    private val activeOutputView = txt("", 12f, C_SOFT).apply { visibility = GONE }
    private val outputVolValue = txt("100%", 12f, C_SOFT, true)
    private val outputVolSeek = purpleSeekBar { percent ->
        outputVolValue.text = "${percent}%"
        updateSettings { it.copy(outputVolumePercent = percent) }
    }
    private val testSoundBtn = btn("테스트 소리 재생", C_ACTIVE, C_TEXT, C_ACCENT) { playTestTone() }

    private val noiseSuppressionSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(noiseSuppression = enabled) }
    }
    private val echoCancellationSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(echoCancellation = enabled) }
    }
    private val autoGainSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(autoGainControl = enabled) }
    }

    init {
        orientation = VERTICAL
        visibility = GONE

        addView(txt("입력 장치", 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
            addView(micPermBanner, lpTop(0, 12))
            addView(sliderHeader("마이크 음량", inputVolValue))
            addView(inputVolSeek, lpTop(6))
            val meterRow = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                repeat(METER_BAR_COUNT) { idx ->
                    val bar = View(act).apply { background = box(C_BORDER, 2) }
                    meterBars.add(bar)
                    addView(bar, LayoutParams(0, dp(7), 1f).apply {
                        if (idx > 0) marginStart = dp(3)
                    })
                }
            }
            addView(meterRow, lpTop(10))
            addView(meterHint, lpTop(8))
        }, lpTop(0, 12))

        addView(txt("출력 장치", 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(txt("출력 경로", 13f, C_TEXT, true))
            val routeRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            ROUTE_LABELS.forEach { (key, label) ->
                val pill = txt(label, 13f, C_TEXT, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(42)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val updated = updateSettings { it.copy(outputRoute = key) }
                        renderRoutePills(updated.outputRoute)
                    }
                }
                routeButtons[key] = pill
                routeRow.addView(pill, LayoutParams(0, -2, 1f).apply {
                    if (routeRow.childCount > 0) marginStart = dp(6)
                })
            }
            addView(routeRow, lpTop(8))
            addView(
                txt("자동은 블루투스 · 유선 이어폰 · 스피커 순으로 출력 장치를 선택해요.", 12f, C_MUTED),
                lpTop(6),
            )
            addView(activeOutputView, lpTop(4))
            addView(divider())
            addView(sliderHeader("출력 음량", outputVolValue))
            addView(outputVolSeek, lpTop(6, 12))
            addView(testSoundBtn)
        }, lpTop(0, 12))

        addView(txt("음성 처리", 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(
                toggleRow(
                    "소음 제거",
                    "주변 배경 소음과 잡음을 줄여요. (WebRTC · 기기 소음 억제)",
                    noiseSuppressionSwitch,
                )
            )
            addView(divider())
            addView(
                toggleRow(
                    "에코 제거",
                    "스피커 소리가 마이크로 다시 들어가는 울림을 제거해요.",
                    echoCancellationSwitch,
                )
            )
            addView(divider())
            addView(
                toggleRow(
                    "마이크 음량 자동 조절",
                    "말하는 크기에 맞춰 마이크 음량을 자동으로 조절해요.",
                    autoGainSwitch,
                )
            )
        }, lpTop(0, 12))

        refresh()
    }

    fun refresh() {
        val s = store.load()
        val micGranted = ContextCompat.checkSelfPermission(act, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        micPermBanner.visibility = if (micGranted) GONE else VISIBLE

        syncing = true
        inputVolSeek.progress = s.inputVolumePercent
        inputVolValue.text = "${s.inputVolumePercent}%"
        outputVolSeek.progress = s.outputVolumePercent
        outputVolValue.text = "${s.outputVolumePercent}%"
        noiseSuppressionSwitch.isChecked = s.noiseSuppression
        echoCancellationSwitch.isChecked = s.echoCancellation
        autoGainSwitch.isChecked = s.autoGainControl
        syncing = false

        renderRoutePills(s.outputRoute)
        renderVoiceState(VoiceStateStore.state.value)
        renderMicLevel(VoiceStateStore.micLevel.value)
    }

    fun startObserving() {
        if (stateJob?.isActive == true) return
        stateJob = act.lifecycleScope.launch {
            VoiceStateStore.state.collect { renderVoiceState(it) }
        }
        meterJob = act.lifecycleScope.launch {
            VoiceStateStore.micLevel.collect { renderMicLevel(it) }
        }
    }

    fun stopObserving() {
        stateJob?.cancel(); stateJob = null
        meterJob?.cancel(); meterJob = null
        testToneJob?.cancel(); testToneJob = null
        renderMicLevel(0f)
    }

    override fun onDetachedFromWindow() {
        stopObserving()
        super.onDetachedFromWindow()
    }

    private fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings {
        val next = store.update(transform)
        VoiceSessionService.onVoiceSettingsChanged(act)
        return next
    }

    private fun renderVoiceState(state: VoiceUiState) {
        val connected = state.phase == VoicePhase.CONNECTED || state.phase == VoicePhase.RECONNECTING
        meterHint.text = when {
            !connected -> "음성 채널에 참가하면 입력 레벨 미터가 활성화돼요."
            state.muted -> "현재 음소거 상태예요. 음소거를 해제하면 입력 레벨이 표시돼요."
            else -> "실시간 마이크 입력 레벨을 표시하고 있어요."
        }
        val activeName = state.activeOutputDeviceName?.takeIf { connected && it.isNotBlank() }
        activeOutputView.visibility = if (activeName != null) VISIBLE else GONE
        if (activeName != null) activeOutputView.text = "현재 사용 중: $activeName"
    }

    private fun renderMicLevel(level: Float) {
        val activeBars = (level.coerceIn(0f, 1f) * METER_BAR_COUNT).roundToInt().coerceIn(0, METER_BAR_COUNT)
        meterBars.forEachIndexed { idx, bar ->
            bar.background = box(if (idx < activeBars) C_SPEAKING else C_BORDER, 2)
        }
    }

    private fun renderRoutePills(selectedRoute: String) = routeButtons.forEach { (key, v) ->
        val on = key == selectedRoute
        v.isSelected = on
        v.contentDescription = if (on) "${ROUTE_LABELS[key]}, 선택됨" else ROUTE_LABELS[key]
        v.background = box(if (on) C_ACTIVE else C_CARD, 12, if (on) C_SOFT else C_BORDER)
        v.setTextColor(if (on) C_TEXT else C_MUTED)
    }

    private fun playTestTone() {
        val vol = store.load().outputVolumePercent
        if (vol <= 0) {
            Toast.makeText(act, "출력 음량이 0%로 설정되어 있어요.", Toast.LENGTH_SHORT).show()
            return
        }
        testToneJob?.cancel()
        val inCall = VoiceStateStore.state.value.let {
            it.phase == VoicePhase.CONNECTED || it.phase == VoicePhase.RECONNECTING
        }
        testToneJob = act.lifecycleScope.launch(Dispatchers.IO) {
            val sampleRate = 44_100
            val firstSamples = (sampleRate * 0.13).toInt()
            val secondSamples = (sampleRate * 0.19).toInt()
            val totalSamples = firstSamples + secondSamples
            val pcm = ShortArray(totalSamples)
            val amplitude = (0.22 * (vol / 100.0)).coerceAtMost(0.95)
            val fadeSamples = (sampleRate * 0.015).toInt().coerceAtLeast(1)
            for (i in 0 until totalSamples) {
                val isFirst = i < firstSamples
                val localIdx = if (isFirst) i else i - firstSamples
                val segLen = if (isFirst) firstSamples else secondSamples
                val freq = if (isFirst) 440.0 else 554.37
                val envIn = min(1.0, localIdx.toDouble() / fadeSamples)
                val envOut = min(1.0, (segLen - 1 - localIdx).coerceAtLeast(0).toDouble() / fadeSamples)
                val sample = sin(2.0 * PI * freq * localIdx / sampleRate) * amplitude * min(envIn, envOut)
                pcm[i] = (sample * Short.MAX_VALUE).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(if (inCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(if (inCall) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            }.getOrNull() ?: return@launch
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                delay(380L)
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    private fun sliderHeader(label: String, valueView: TextView) = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(txt(label, 14f, C_TEXT, true), LayoutParams(0, -2, 1f))
        addView(valueView, LayoutParams(-2, -2))
    }

    private fun purpleSeekBar(onChanged: (Int) -> Unit) = SeekBar(act).apply {
        max = AppSettingsStore.MAX_VOLUME_PERCENT
        progressTintList = ColorStateList.valueOf(C_ACCENT)
        thumbTintList = ColorStateList.valueOf(C_SOFT)
        progressBackgroundTintList = ColorStateList.valueOf(C_BORDER)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !syncing) onChanged(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun toggleRow(title: String, desc: String, sw: SwitchCompat) = LinearLayout(act).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            LinearLayout(act).apply {
                orientation = VERTICAL
                addView(txt(title, 14f, C_TEXT, true))
                addView(txt(desc, 12f, C_MUTED), lpTop(3))
            },
            LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) },
        )
        addView(sw, LayoutParams(-2, -2))
    }

    private fun purpleSwitch(onToggle: (Boolean) -> Unit) = SwitchCompat(act).apply {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(C_SOFT, C_MUTED))
        trackTintList = ColorStateList(states, intArrayOf(C_ACCENT, C_BORDER))
        setOnCheckedChangeListener { _, checked -> if (!syncing) onToggle(checked) }
    }

    private fun divider() = View(act).apply {
        setBackgroundColor(C_BORDER)
        layoutParams = LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(12); bottomMargin = dp(12) }
    }

    private fun card() = LinearLayout(act).apply {
        orientation = VERTICAL
        background = box(C_SURF, 16, C_BORDER)
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun txt(s: String, sp: Float, c: Int, bold: Boolean = false) = TextView(act).apply {
        text = s; textSize = sp; setTextColor(c); if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun btn(label: String, fill: Int, fg: Int, stroke: Int = 0, onClick: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; minHeight = dp(46); setTextColor(fg)
        background = box(fill, 12, stroke); setPadding(dp(14), dp(10), dp(14), dp(10)); setOnClickListener { onClick() }
    }

    private fun box(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    private fun lpTop(top: Int, bottom: Int = 0) = LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private companion object {
        const val METER_BAR_COUNT = 20
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_SPEAKING = 0xFF34D399.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt()
        val ROUTE_LABELS = linkedMapOf(
            AppSettingsStore.ROUTE_AUTO to "자동",
            AppSettingsStore.ROUTE_SPEAKER to "스피커폰",
            AppSettingsStore.ROUTE_EARPIECE to "수화기",
        )
    }
}

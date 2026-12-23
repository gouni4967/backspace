package com.backspace.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.text.TextUtils
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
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
import com.backspace.mobile.voice.AppSoundPlayer
import com.backspace.mobile.voice.NoiseSuppressionMode
import com.backspace.mobile.voice.VoicePhase
import com.backspace.mobile.voice.VoiceSessionService
import com.backspace.mobile.voice.VoiceStateStore
import com.backspace.mobile.voice.VoiceUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class VoiceSettingsView(
    private val act: AppCompatActivity,
    private val onRequestMicPermission: () -> Unit,
    private val onRequestCameraPermission: () -> Unit = {},
    private val onPipSettingChanged: () -> Unit = {},
) : LinearLayout(act) {
    private data class CameraOption(
        val id: String?,
        val label: String,
        val isFront: Boolean,
        val sensorOrientation: Int = 0,
    )

    private val store = AppSettingsStore(act)
    private var syncing = false
    private var stateJob: Job? = null
    private var meterJob: Job? = null
    private var testToneJob: Job? = null

    private var cameraOptions: List<CameraOption> = emptyList()
    private val cameraOptionViews = LinkedHashMap<String?, TextView>()
    private var previewActive = false
    private var pendingStartPreview = false
    private var previewGeneration = 0
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var activeCameraSize: Size? = null
    private var activeCameraFront = true
    private var activeCameraOrientation = 0

    private val micPermBanner = LinearLayout(act).apply {
        orientation = VERTICAL
        background = box(C_ACTIVE, 12, C_ACCENT)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
        addView(txt(act.getString(R.string.voice_settings_mic_denied_title), 13f, C_TEXT, true))
        addView(txt(act.getString(R.string.voice_settings_mic_denied_desc), 12f, C_SOFT), lpTop(3, 8))
        addView(btn(act.getString(R.string.voice_settings_mic_grant_btn), C_ACCENT, C_TEXT) { onRequestMicPermission() })
    }

    private val inputVolValue = txt("100%", 12f, C_SOFT, true)
    private val inputVolSeek = purpleSeekBar { percent ->
        inputVolValue.text = "${percent}%"
        updateSettings { it.copy(inputVolumePercent = percent) }
    }
    private val meterBars = ArrayList<View>(METER_BAR_COUNT)
    private val meterHint = txt(act.getString(R.string.voice_settings_meter_idle), 12f, C_MUTED)

    private val routeButtons = LinkedHashMap<String, TextView>()
    private val activeOutputView = txt("", 12f, C_SOFT).apply { visibility = GONE }
    private val outputVolValue = txt("100%", 12f, C_SOFT, true)
    private val outputVolSeek = purpleSeekBar { percent ->
        outputVolValue.text = "${percent}%"
        updateSettings { it.copy(outputVolumePercent = percent) }
    }
    private val testSoundBtn = btn(act.getString(R.string.voice_settings_test_sound), C_ACTIVE, C_TEXT, C_ACCENT) { playTestTone() }

    private val noiseModeButtons = LinkedHashMap<NoiseSuppressionMode, TextView>()
    private val noiseModeDescView = txt("", 12f, C_MUTED)
    private val noiseModeRecommendedView = txt("", 12f, C_SOFT)
    private val echoCancellationSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(echoCancellation = enabled) }
    }
    private val autoGainSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(autoGainControl = enabled) }
    }
    private val bgStatusView = txt("", 12f, C_MUTED)
    private val bgActionBtn = btn(act.getString(R.string.voice_settings_bg_btn_request), C_ACTIVE, C_TEXT, C_ACCENT) {
        openBatteryOptimizationSettings()
    }

    private val effectVolValue = txt("100%", 12f, C_SOFT, true)
    private val effectVolSeek = purpleSeekBar { percent ->
        effectVolValue.text = "${percent}%"
        updateSettings { it.copy(soundEffectVolumePercent = percent) }
    }
    private val testEffectBtn = btn(act.getString(R.string.voice_settings_test_effect), C_ACTIVE, C_TEXT, C_ACCENT) {
        if (!AppSoundPlayer.play(act, AppSoundPlayer.SoundEffect.JOIN)) {
            Toast.makeText(act, act.getString(R.string.voice_settings_effects_zero), Toast.LENGTH_SHORT).show()
        }
    }
    private val messageSoundAllSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(messageSoundAllChannels = enabled) }
    }

    private val cameraPermBanner = LinearLayout(act).apply {
        orientation = VERTICAL
        background = box(C_ACTIVE, 12, C_ACCENT)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        visibility = GONE
        addView(txt(act.getString(R.string.voice_settings_camera_denied_title), 13f, C_TEXT, true))
        addView(txt(act.getString(R.string.voice_settings_camera_denied_desc), 12f, C_SOFT), lpTop(3, 8))
        addView(btn(act.getString(R.string.voice_settings_camera_grant_btn), C_ACCENT, C_TEXT) {
            onRequestCameraPermission()
        })
    }
    private val cameraListBox = LinearLayout(act).apply { orientation = VERTICAL }
    private val cameraEmptyHint = txt(act.getString(R.string.voice_settings_camera_none), 12f, C_MUTED).apply {
        visibility = GONE
    }
    private val previewTexture = TextureView(act).apply {
        visibility = GONE
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (previewActive) {
                    openSelectedCameraPreview(surface, width, height)
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                if (previewActive) {
                    applyPreviewTransform(width, height)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stopCameraHardwareOnly()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }
    private val previewPlaceholder = txt(act.getString(R.string.voice_settings_preview_off), 12.5f, C_MUTED).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }
    private val previewFrame = FrameLayout(act).apply {
        background = box(C_VIDEO_BG, 14, C_BORDER)
        clipToOutline = true
        addView(previewTexture, FrameLayout.LayoutParams(-1, -1))
        addView(previewPlaceholder, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
    }
    private val previewToggleBtn = btn(act.getString(R.string.voice_settings_preview_start), C_ACTIVE, C_TEXT, C_ACCENT) {
        if (previewActive) {
            stopCameraPreview()
        } else {
            requestStartCameraPreview()
        }
    }

    private val pipSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        act.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private val pipSwitch = purpleSwitch { enabled ->
        updateSettings { it.copy(pipEnabled = enabled) }
        onPipSettingChanged()
    }

    init {
        orientation = VERTICAL
        visibility = GONE

        addView(txt(act.getString(R.string.voice_settings_input_section), 12f, C_MUTED, true), lpTop(2, 6))
        addView(card().apply {
            addView(micPermBanner, lpTop(0, 12))
            addView(sliderHeader(act.getString(R.string.voice_settings_input_volume), inputVolValue))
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

        addView(txt(act.getString(R.string.voice_settings_output_section), 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(txt(act.getString(R.string.voice_settings_output_route), 13f, C_TEXT, true))
            val routeRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            ROUTE_KEYS.forEach { key ->
                val pill = txt(routeLabel(key), 13f, C_TEXT, true).apply {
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
                txt(act.getString(R.string.voice_settings_route_hint), 12f, C_MUTED),
                lpTop(6),
            )
            addView(activeOutputView, lpTop(4))
            addView(divider())
            addView(sliderHeader(act.getString(R.string.voice_settings_output_volume), outputVolValue))
            addView(outputVolSeek, lpTop(6, 12))
            addView(testSoundBtn)
        }, lpTop(0, 12))

        addView(txt(act.getString(R.string.voice_settings_processing_section), 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(txt(act.getString(R.string.voice_settings_noise_title), 14f, C_TEXT, true))
            val noiseRow = LinearLayout(act).apply { orientation = HORIZONTAL }
            NOISE_MODES.forEach { mode ->
                val pill = txt(noiseModeLabel(mode), 12.5f, C_TEXT, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(42)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val updated = updateSettings {
                            it.copy(
                                noiseSuppression = mode.usesAiSuppressor,
                                noiseSuppressionMode = mode,
                            )
                        }
                        renderNoiseModePills(updated.noiseSuppressionMode)
                    }
                }
                noiseModeButtons[mode] = pill
                noiseRow.addView(pill, LayoutParams(0, -2, 1f).apply {
                    if (noiseRow.childCount > 0) marginStart = dp(6)
                })
            }
            addView(noiseRow, lpTop(8))
            addView(noiseModeDescView, lpTop(6))
            addView(noiseModeRecommendedView, lpTop(4))
            addView(divider())
            addView(
                toggleRow(
                    act.getString(R.string.voice_settings_echo_title),
                    act.getString(R.string.voice_settings_echo_desc),
                    echoCancellationSwitch,
                )
            )
            addView(divider())
            addView(
                toggleRow(
                    act.getString(R.string.voice_settings_agc_title),
                    act.getString(R.string.voice_settings_agc_desc),
                    autoGainSwitch,
                )
            )
        }, lpTop(0, 12))

        addView(txt(act.getString(R.string.voice_settings_effects_section), 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(sliderHeader(act.getString(R.string.voice_settings_effects_volume), effectVolValue))
            addView(txt(act.getString(R.string.voice_settings_effects_desc), 12f, C_MUTED), lpTop(4))
            addView(effectVolSeek, lpTop(6, 10))
            addView(testEffectBtn)
            addView(divider())
            addView(
                toggleRow(
                    act.getString(R.string.voice_settings_msg_sound_title),
                    act.getString(R.string.voice_settings_msg_sound_desc),
                    messageSoundAllSwitch,
                )
            )
        }, lpTop(0, 12))

        addView(txt(act.getString(R.string.voice_settings_video_section), 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(cameraPermBanner, lpTop(0, 12))
            addView(txt(act.getString(R.string.voice_settings_camera_label), 13f, C_TEXT, true))
            addView(cameraListBox, lpTop(8))
            addView(cameraEmptyHint, lpTop(6))
            addView(previewFrame, LayoutParams(-1, dp(196)).apply { topMargin = dp(12); bottomMargin = dp(10) })
            addView(previewToggleBtn)
        }, lpTop(0, 12))

        if (pipSupported) {
            addView(txt(act.getString(R.string.voice_settings_pip_section), 12f, C_MUTED, true), lpTop(4, 6))
            addView(card().apply {
                addView(
                    toggleRow(
                        act.getString(R.string.voice_settings_pip_title),
                        act.getString(R.string.voice_settings_pip_desc),
                        pipSwitch,
                    )
                )
            }, lpTop(0, 12))
        }

        addView(txt(act.getString(R.string.voice_settings_bg_section), 12f, C_MUTED, true), lpTop(4, 6))
        addView(card().apply {
            addView(txt(act.getString(R.string.voice_settings_bg_title), 14f, C_TEXT, true))
            addView(bgStatusView, lpTop(4, 10))
            addView(bgActionBtn)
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
        echoCancellationSwitch.isChecked = s.echoCancellation
        autoGainSwitch.isChecked = s.autoGainControl
        effectVolSeek.progress = s.soundEffectVolumePercent
        effectVolValue.text = "${s.soundEffectVolumePercent}%"
        messageSoundAllSwitch.isChecked = s.messageSoundAllChannels
        if (pipSupported) pipSwitch.isChecked = s.pipEnabled
        syncing = false

        renderNoiseModePills(s.noiseSuppressionMode)
        refreshBatteryStatus()
        renderRoutePills(s.outputRoute)
        refreshCameraOptions(s.cameraDeviceId)
        renderVoiceState(VoiceStateStore.state.value)
        renderMicLevel(VoiceStateStore.micLevel.value)
    }

    fun onCameraPermissionResult(granted: Boolean) {
        val shouldStart = pendingStartPreview
        pendingStartPreview = false
        refreshCameraOptions(store.load().cameraDeviceId)
        if (granted) {
            cameraPermBanner.visibility = GONE
            if (shouldStart && visibility == VISIBLE) {
                startCameraPreview()
            }
        } else {
            cameraPermBanner.visibility = VISIBLE
            Toast.makeText(act, act.getString(R.string.voice_settings_camera_denied_toast), Toast.LENGTH_SHORT).show()
        }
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
        pendingStartPreview = false
        stopCameraPreview()
        renderMicLevel(0f)
    }

    fun onHostStop() {
        pendingStartPreview = false
        stopCameraPreview()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && visibility == VISIBLE) {
            refreshBatteryStatus()
        }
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

    private fun refreshCameraOptions(selectedId: String?) {
        val detected = enumerateCameras()
        val hasHardware = detected.isNotEmpty()
        cameraOptions = if (hasHardware) {
            listOf(CameraOption(id = null, label = act.getString(R.string.voice_settings_camera_auto), isFront = true)) + detected
        } else {
            emptyList()
        }
        val effectiveSelected = if (selectedId != null && detected.any { it.id == selectedId }) selectedId else null
        if (selectedId != null && effectiveSelected == null && hasHardware) {
            store.update { it.copy(cameraDeviceId = null) }
        }

        val camGranted = ContextCompat.checkSelfPermission(act, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        cameraPermBanner.visibility = if (!hasHardware || camGranted) GONE else VISIBLE

        cameraListBox.removeAllViews()
        cameraOptionViews.clear()
        if (!hasHardware) {
            cameraEmptyHint.visibility = VISIBLE
            previewToggleBtn.isEnabled = false
            previewToggleBtn.alpha = 0.5f
            if (previewActive) stopCameraPreview()
            return
        }
        cameraEmptyHint.visibility = GONE
        previewToggleBtn.isEnabled = true
        previewToggleBtn.alpha = 1f

        cameraOptions.forEachIndexed { idx, opt ->
            val pill = txt(opt.label, 13f, C_TEXT, true).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = dp(42)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val prev = store.load().cameraDeviceId
                    val updated = updateSettings { it.copy(cameraDeviceId = opt.id) }
                    renderCameraPills(updated.cameraDeviceId)
                    if (previewActive && prev != updated.cameraDeviceId) {
                        restartCameraPreview()
                    }
                }
            }
            cameraOptionViews[opt.id] = pill
            cameraListBox.addView(pill, lpTop(if (idx == 0) 0 else 6))
        }
        renderCameraPills(effectiveSelected)
    }

    private fun renderCameraPills(selectedId: String?) {
        cameraOptionViews.forEach { (id, view) ->
            val selected = id == selectedId
            val label = view.text.toString()
            view.isSelected = selected
            view.contentDescription = if (selected) act.getString(R.string.common_selected_a11y, label) else label
            view.background = box(if (selected) C_ACTIVE else C_CARD, 12, if (selected) C_SOFT else C_BORDER)
            view.setTextColor(if (selected) C_TEXT else C_MUTED)
        }
    }

    private fun enumerateCameras(): List<CameraOption> {
        val manager = act.getSystemService(CameraManager::class.java) ?: return emptyList()
        val ids = runCatching { manager.cameraIdList }.getOrNull().orEmpty()
        if (ids.isEmpty()) return emptyList()

        data class RawCam(val id: String, val facing: Int, val orientation: Int)
        val raw = ids.mapNotNull { id ->
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
                val orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                RawCam(id, facing, orient)
            }.getOrNull()
        }
        val frontCount = raw.count { it.facing == CameraCharacteristics.LENS_FACING_FRONT }
        val backCount = raw.count { it.facing == CameraCharacteristics.LENS_FACING_BACK }
        val extCount = raw.count { it.facing != CameraCharacteristics.LENS_FACING_FRONT && it.facing != CameraCharacteristics.LENS_FACING_BACK }

        var frontIdx = 0
        var backIdx = 0
        var extIdx = 0
        val sorted = raw.sortedBy {
            when (it.facing) {
                CameraCharacteristics.LENS_FACING_FRONT -> 0
                CameraCharacteristics.LENS_FACING_BACK -> 1
                else -> 2
            }
        }
        return sorted.map { cam ->
            val label = when (cam.facing) {
                CameraCharacteristics.LENS_FACING_FRONT -> {
                    frontIdx++
                    if (frontCount > 1) act.getString(R.string.voice_settings_camera_front_n, frontIdx)
                    else act.getString(R.string.voice_settings_camera_front)
                }
                CameraCharacteristics.LENS_FACING_BACK -> {
                    backIdx++
                    if (backCount > 1) act.getString(R.string.voice_settings_camera_back_n, backIdx)
                    else act.getString(R.string.voice_settings_camera_back)
                }
                else -> {
                    extIdx++
                    if (extCount > 1) act.getString(R.string.voice_settings_camera_external_n, extIdx)
                    else act.getString(R.string.voice_settings_camera_external)
                }
            }
            CameraOption(
                id = cam.id,
                label = label,
                isFront = cam.facing == CameraCharacteristics.LENS_FACING_FRONT,
                sensorOrientation = cam.orientation,
            )
        }
    }

    private fun resolveTargetCamera(): CameraOption? {
        val selectedId = store.load().cameraDeviceId
        val hardware = cameraOptions.filter { it.id != null }
        if (hardware.isEmpty()) return null
        if (selectedId != null) {
            hardware.firstOrNull { it.id == selectedId }?.let { return it }
        }
        return hardware.firstOrNull { it.isFront } ?: hardware.first()
    }

    private fun requestStartCameraPreview() {
        if (cameraOptions.none { it.id != null }) return
        val granted = ContextCompat.checkSelfPermission(act, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingStartPreview = true
            cameraPermBanner.visibility = VISIBLE
            onRequestCameraPermission()
            return
        }
        startCameraPreview()
    }

    private fun startCameraPreview() {
        val target = resolveTargetCamera()
        if (target?.id == null) {
            showPreviewError(act.getString(R.string.voice_settings_camera_none))
            return
        }
        previewActive = true
        previewToggleBtn.text = act.getString(R.string.voice_settings_preview_stop)
        previewToggleBtn.background = box(C_DANGER, 12, 0)
        previewPlaceholder.text = act.getString(R.string.voice_settings_preview_starting)
        previewPlaceholder.setTextColor(C_MUTED)
        previewPlaceholder.visibility = VISIBLE
        previewTexture.visibility = VISIBLE

        if (previewTexture.isAvailable) {
            openSelectedCameraPreview(previewTexture.surfaceTexture ?: return, previewTexture.width, previewTexture.height)
        }
    }

    private fun restartCameraPreview() {
        stopCameraHardwareOnly()
        if (!previewActive) return
        previewPlaceholder.text = act.getString(R.string.voice_settings_preview_starting)
        previewPlaceholder.setTextColor(C_MUTED)
        previewPlaceholder.visibility = VISIBLE
        if (previewTexture.isAvailable) {
            openSelectedCameraPreview(previewTexture.surfaceTexture ?: return, previewTexture.width, previewTexture.height)
        }
    }

    private fun stopCameraPreview() {
        previewActive = false
        stopCameraHardwareOnly()
        previewTexture.visibility = GONE
        previewPlaceholder.text = act.getString(R.string.voice_settings_preview_off)
        previewPlaceholder.setTextColor(C_MUTED)
        previewPlaceholder.visibility = VISIBLE
        previewToggleBtn.text = act.getString(R.string.voice_settings_preview_start)
        previewToggleBtn.background = box(C_ACTIVE, 12, C_ACCENT)
    }

    private fun stopCameraHardwareOnly() {
        previewGeneration++
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openSelectedCameraPreview(surfaceTexture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        if (ContextCompat.checkSelfPermission(act, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            stopCameraPreview()
            cameraPermBanner.visibility = VISIBLE
            return
        }
        val target = resolveTargetCamera()
        val camId = target?.id
        if (camId == null) {
            showPreviewError(act.getString(R.string.voice_settings_camera_none))
            return
        }
        val manager = act.getSystemService(CameraManager::class.java)
        if (manager == null) {
            showPreviewError(act.getString(R.string.voice_settings_preview_failed))
            return
        }

        stopCameraHardwareOnly()
        val gen = ++previewGeneration
        val thread = HandlerThread("BackspaceCamPreview").also { it.start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        val chosenSize = runCatching {
            val chars = manager.getCameraCharacteristics(camId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.filterNotNull().orEmpty()
            pickPreviewSize(sizes, viewWidth, viewHeight)
        }.getOrNull() ?: Size(640, 480)

        activeCameraSize = chosenSize
        activeCameraFront = target.isFront
        activeCameraOrientation = target.sensorOrientation
        surfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
        post { applyPreviewTransform(viewWidth, viewHeight) }

        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (gen != previewGeneration || !previewActive) {
                    runCatching { camera.close() }
                    return
                }
                cameraDevice = camera
                val surface = Surface(surfaceTexture)
                previewSurface = surface
                runCatching {
                    val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(
                        listOf(surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (gen != previewGeneration || !previewActive || cameraDevice !== camera) {
                                    runCatching { session.close() }
                                    return
                                }
                                captureSession = session
                                runCatching {
                                    session.setRepeatingRequest(reqBuilder.build(), null, handler)
                                    post {
                                        if (gen == previewGeneration && previewActive) {
                                            previewPlaceholder.visibility = GONE
                                        }
                                    }
                                }.onFailure {
                                    post {
                                        if (gen == previewGeneration) {
                                            showPreviewError(act.getString(R.string.voice_settings_preview_failed))
                                        }
                                    }
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                post {
                                    if (gen == previewGeneration) {
                                        showPreviewError(act.getString(R.string.voice_settings_preview_failed))
                                    }
                                }
                            }
                        },
                        handler,
                    )
                }.onFailure {
                    post {
                        if (gen == previewGeneration) {
                            showPreviewError(act.getString(R.string.voice_settings_preview_failed))
                        }
                    }
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                runCatching { camera.close() }
                post {
                    if (gen == previewGeneration && previewActive) {
                        stopCameraPreview()
                    }
                }
            }

            override fun onError(camera: CameraDevice, error: Int) {
                runCatching { camera.close() }
                val msg = if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) {
                    act.getString(R.string.voice_settings_preview_in_use)
                } else {
                    act.getString(R.string.voice_settings_preview_failed)
                }
                post {
                    if (gen == previewGeneration) {
                        showPreviewError(msg)
                    }
                }
            }
        }

        runCatching {
            manager.openCamera(camId, stateCallback, handler)
        }.onFailure { err ->
            val msg = if (err is SecurityException) {
                cameraPermBanner.visibility = VISIBLE
                act.getString(R.string.voice_settings_camera_denied_title)
            } else {
                act.getString(R.string.voice_settings_preview_failed)
            }
            showPreviewError(msg)
        }
    }

    private fun showPreviewError(message: String) {
        previewActive = false
        stopCameraHardwareOnly()
        previewTexture.visibility = GONE
        previewPlaceholder.text = message
        previewPlaceholder.setTextColor(C_ERR)
        previewPlaceholder.visibility = VISIBLE
        previewToggleBtn.text = act.getString(R.string.voice_settings_preview_start)
        previewToggleBtn.background = box(C_ACTIVE, 12, C_ACCENT)
    }

    private fun pickPreviewSize(sizes: List<Size>, viewWidth: Int, viewHeight: Int): Size {
        if (sizes.isEmpty()) return Size(640, 480)
        val candidates = sizes.filter { it.width <= 1280 && it.height <= 960 }.ifEmpty { sizes }
        val targetW = viewWidth.coerceAtLeast(320)
        val targetH = viewHeight.coerceAtLeast(180)
        val targetRatio = max(targetW, targetH).toFloat() / min(targetW, targetH).toFloat()
        return candidates.minByOrNull { s ->
            val ratio = max(s.width, s.height).toFloat() / min(s.width, s.height).coerceAtLeast(1).toFloat()
            val ratioPenalty = abs(ratio - targetRatio) * 1000f
            val sizePenalty = abs(max(s.width, s.height) - 720)
            ratioPenalty + sizePenalty
        } ?: candidates.first()
    }

    private fun applyPreviewTransform(viewWidth: Int, viewHeight: Int) {
        val size = activeCameraSize ?: return
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            act.display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            act.windowManager.defaultDisplay.rotation
        }
        val matrix = Matrix()
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f

        val rotated = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        val bufferW = if (rotated) size.width.toFloat() else size.height.toFloat()
        val bufferH = if (rotated) size.height.toFloat() else size.width.toFloat()
        val scale = max(viewWidth / bufferW, viewHeight / bufferH)
        val sx = (bufferW * scale) / viewWidth
        val sy = (bufferH * scale) / viewHeight
        matrix.setScale(sx, sy, cx, cy)

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val angle = 90f * (rotation - 2)
            matrix.postRotate(angle, cx, cy)
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, cx, cy)
        }
        if (activeCameraFront) {
            matrix.postScale(-1f, 1f, cx, cy)
        }
        previewTexture.setTransform(matrix)
    }

    private fun renderVoiceState(state: VoiceUiState) {
        val connected = state.phase == VoicePhase.CONNECTED || state.phase == VoicePhase.RECONNECTING
        meterHint.text = when {
            !connected -> act.getString(R.string.voice_settings_meter_idle)
            state.muted -> act.getString(R.string.voice_settings_meter_muted)
            else -> act.getString(R.string.voice_settings_meter_live)
        }
        val activeName = state.activeOutputDeviceName?.takeIf { connected && it.isNotBlank() }
        activeOutputView.visibility = if (activeName != null) VISIBLE else GONE
        if (activeName != null) activeOutputView.text = act.getString(R.string.voice_settings_currently_using, activeName)
    }

    private fun renderMicLevel(level: Float) {
        val activeBars = (level.coerceIn(0f, 1f) * METER_BAR_COUNT).roundToInt().coerceIn(0, METER_BAR_COUNT)
        meterBars.forEachIndexed { idx, bar ->
            bar.background = box(if (idx < activeBars) C_SPEAKING else C_BORDER, 2)
        }
    }

    private fun renderNoiseModePills(selectedMode: NoiseSuppressionMode) {
        noiseModeButtons.forEach { (mode, v) ->
            val on = mode == selectedMode
            val label = noiseModeLabel(mode)
            v.isSelected = on
            v.contentDescription = if (on) act.getString(R.string.common_selected_a11y, label) else label
            v.background = box(if (on) C_ACTIVE else C_CARD, 12, if (on) C_SOFT else C_BORDER)
            v.setTextColor(if (on) C_TEXT else C_MUTED)
        }
        noiseModeDescView.text = when (selectedMode) {
            NoiseSuppressionMode.OFF -> act.getString(R.string.voice_settings_noise_desc_off)
            NoiseSuppressionMode.RNNOISE -> act.getString(R.string.voice_settings_noise_desc_rnnoise)
            NoiseSuppressionMode.DEEPFILTER -> act.getString(R.string.voice_settings_noise_desc_deepfilter)
        }
        noiseModeRecommendedView.text = when (store.recommendedNoiseSuppressionMode()) {
            NoiseSuppressionMode.RNNOISE -> act.getString(R.string.voice_settings_noise_recommended_rnnoise)
            else -> act.getString(R.string.voice_settings_noise_recommended_deepfilter)
        }
    }

    private fun noiseModeLabel(mode: NoiseSuppressionMode): String = when (mode) {
        NoiseSuppressionMode.OFF -> act.getString(R.string.voice_settings_noise_mode_off)
        NoiseSuppressionMode.RNNOISE -> act.getString(R.string.voice_settings_noise_mode_rnnoise)
        NoiseSuppressionMode.DEEPFILTER -> act.getString(R.string.voice_settings_noise_mode_deepfilter)
    }

    private fun refreshBatteryStatus() {
        val pm = act.getSystemService(PowerManager::class.java)
        val exempt = runCatching { pm?.isIgnoringBatteryOptimizations(act.packageName) == true }.getOrDefault(false)
        bgStatusView.text = act.getString(
            if (exempt) R.string.voice_settings_bg_status_exempt else R.string.voice_settings_bg_status_restricted,
        )
        bgStatusView.setTextColor(if (exempt) C_SPEAKING else C_MUTED)
        bgActionBtn.text = act.getString(
            if (exempt) R.string.voice_settings_bg_btn_exempt else R.string.voice_settings_bg_btn_request,
        )
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        val pm = act.getSystemService(PowerManager::class.java)
        val exempt = runCatching { pm?.isIgnoringBatteryOptimizations(act.packageName) == true }.getOrDefault(false)
        val candidates = buildList {
            if (!exempt) {
                add(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${act.packageName}")
                    },
                )
            }
            add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            add(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${act.packageName}")
                },
            )
        }
        for (intent in candidates) {
            val started = runCatching {
                act.startActivity(intent)
                true
            }.getOrDefault(false)
            if (started) return
        }
    }

    private fun renderRoutePills(selectedRoute: String) = routeButtons.forEach { (key, v) ->
        val on = key == selectedRoute
        val label = routeLabel(key)
        v.isSelected = on
        v.contentDescription = if (on) act.getString(R.string.common_selected_a11y, label) else label
        v.background = box(if (on) C_ACTIVE else C_CARD, 12, if (on) C_SOFT else C_BORDER)
        v.setTextColor(if (on) C_TEXT else C_MUTED)
    }

    private fun routeLabel(key: String): String = when (key) {
        AppSettingsStore.ROUTE_SPEAKER -> act.getString(R.string.voice_settings_route_speaker)
        AppSettingsStore.ROUTE_EARPIECE -> act.getString(R.string.voice_settings_route_earpiece)
        else -> act.getString(R.string.voice_settings_route_auto)
    }

    private fun playTestTone() {
        val vol = store.load().outputVolumePercent
        if (vol <= 0) {
            Toast.makeText(act, act.getString(R.string.voice_settings_output_zero), Toast.LENGTH_SHORT).show()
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
        val C_VIDEO_BG = Color.parseColor("#0B0B10")
        val C_CARD = 0xFF1A1A23.toInt(); val C_SURF = 0xFF252530.toInt(); val C_BORDER = 0xFF343440.toInt()
        val C_ACCENT = 0xFF7C6CF6.toInt(); val C_SOFT = 0xFFC4B5FD.toInt(); val C_ACTIVE = 0xFF3B3165.toInt()
        val C_SPEAKING = 0xFF34D399.toInt(); val C_DANGER = 0xFFC93B4B.toInt(); val C_ERR = 0xFFFDA4AF.toInt()
        val C_TEXT = 0xFFEFEFEF.toInt(); val C_MUTED = 0xFFA0A0AA.toInt()
        val NOISE_MODES = listOf(
            NoiseSuppressionMode.OFF,
            NoiseSuppressionMode.RNNOISE,
            NoiseSuppressionMode.DEEPFILTER,
        )
        val ROUTE_KEYS = listOf(
            AppSettingsStore.ROUTE_AUTO,
            AppSettingsStore.ROUTE_SPEAKER,
            AppSettingsStore.ROUTE_EARPIECE,
        )
    }
}

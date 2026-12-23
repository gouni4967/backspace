package com.backspace.mobile.data

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.LocaleList
import com.backspace.mobile.voice.NoiseSuppressionMode
import com.backspace.mobile.voice.ScreenShareQualityPreset
import java.util.Locale
import kotlin.math.roundToInt

data class AppSettings(
    val language: String = AppSettingsStore.DEFAULT_LANGUAGE,
    val interfaceScalePercent: Int = AppSettingsStore.DEFAULT_INTERFACE_SCALE,
    val inputVolumePercent: Int = AppSettingsStore.DEFAULT_VOLUME_PERCENT,
    val outputVolumePercent: Int = AppSettingsStore.DEFAULT_VOLUME_PERCENT,
    val outputRoute: String = AppSettingsStore.ROUTE_AUTO,
    val noiseSuppression: Boolean = true,
    val noiseSuppressionMode: NoiseSuppressionMode = NoiseSuppressionMode.DEEPFILTER,
    val echoCancellation: Boolean = true,
    val autoGainControl: Boolean = true,
    val soundEffectVolumePercent: Int = AppSettingsStore.DEFAULT_VOLUME_PERCENT,
    val messageSoundAllChannels: Boolean = false,
    val cameraDeviceId: String? = null,
    val pipEnabled: Boolean = true,
    val screenShareQualityPreset: String = AppSettingsStore.DEFAULT_SCREEN_SHARE_QUALITY_PRESET,
)

class AppSettingsStore internal constructor(
    private val prefs: SharedPreferences,
    private val defaultNoiseSuppressionMode: NoiseSuppressionMode = NoiseSuppressionMode.DEEPFILTER,
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        defaultNoiseSuppressionMode = NoiseSuppressionMode.defaultForContext(context),
    )

    fun load(): AppSettings {
        val legacyNoiseSuppression = prefs.getBoolean(KEY_NOISE_SUPPRESSION, true)
        val resolvedNoiseMode = NoiseSuppressionMode.resolve(
            storedMode = prefs.getString(KEY_NOISE_SUPPRESSION_MODE, null),
            legacyNoiseSuppression = legacyNoiseSuppression,
            defaultAiMode = defaultNoiseSuppressionMode,
        )
        return AppSettings(
            language = normalizeLanguage(prefs.getString(KEY_LANGUAGE, DEFAULT_LANGUAGE)),
            interfaceScalePercent = normalizeInterfaceScale(prefs.getInt(KEY_INTERFACE_SCALE, DEFAULT_INTERFACE_SCALE)),
            inputVolumePercent = normalizeVolume(prefs.getInt(KEY_INPUT_VOLUME, DEFAULT_VOLUME_PERCENT)),
            outputVolumePercent = normalizeVolume(prefs.getInt(KEY_OUTPUT_VOLUME, DEFAULT_VOLUME_PERCENT)),
            outputRoute = normalizeOutputRoute(prefs.getString(KEY_OUTPUT_ROUTE, ROUTE_AUTO)),
            noiseSuppression = resolvedNoiseMode.usesAiSuppressor,
            noiseSuppressionMode = resolvedNoiseMode,
            echoCancellation = prefs.getBoolean(KEY_ECHO_CANCELLATION, true),
            autoGainControl = prefs.getBoolean(KEY_AUTO_GAIN_CONTROL, true),
            soundEffectVolumePercent = normalizeVolume(prefs.getInt(KEY_SOUND_EFFECT_VOLUME, DEFAULT_VOLUME_PERCENT)),
            messageSoundAllChannels = prefs.getBoolean(KEY_MESSAGE_SOUND_ALL_CHANNELS, false),
            cameraDeviceId = normalizeCameraDeviceId(prefs.getString(KEY_CAMERA_DEVICE_ID, null)),
            pipEnabled = prefs.getBoolean(KEY_PIP_ENABLED, true),
            screenShareQualityPreset = normalizeScreenShareQualityPreset(
                prefs.getString(KEY_SCREEN_SHARE_QUALITY_PRESET, null),
            ),
        )
    }

    fun hasExplicitNoiseSuppressionMode(): Boolean =
        NoiseSuppressionMode.fromStorageValueOrNull(
            prefs.getString(KEY_NOISE_SUPPRESSION_MODE, null),
        ) != null

    fun recommendedNoiseSuppressionMode(): NoiseSuppressionMode = defaultNoiseSuppressionMode

    fun hasExplicitScreenShareQualityPreset(): Boolean =
        ScreenShareQualityPreset.fromStorageValueOrNull(
            prefs.getString(KEY_SCREEN_SHARE_QUALITY_PRESET, null),
        ) != null

    fun saveScreenShareQualityPreset(preset: ScreenShareQualityPreset): AppSettings {
        prefs.edit()
            .putString(KEY_SCREEN_SHARE_QUALITY_PRESET, preset.storageValue)
            .apply()
        return load()
    }

    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val current = load()
        val hasStoredPreset = hasExplicitScreenShareQualityPreset()
        val hasStoredNoiseMode = hasExplicitNoiseSuppressionMode()
        val raw = transform(current)
        val normalizedPreset = normalizeScreenShareQualityPreset(raw.screenShareQualityPreset)
        val presetChanged = normalizedPreset != current.screenShareQualityPreset
        val resolvedNoiseMode = when {
            raw.noiseSuppressionMode != current.noiseSuppressionMode -> raw.noiseSuppressionMode
            raw.noiseSuppression != current.noiseSuppression ->
                if (raw.noiseSuppression) defaultNoiseSuppressionMode else NoiseSuppressionMode.OFF
            else -> current.noiseSuppressionMode
        }
        val noiseModeChanged = resolvedNoiseMode != current.noiseSuppressionMode
        val next = raw.copy(
            language = normalizeLanguage(raw.language),
            interfaceScalePercent = normalizeInterfaceScale(raw.interfaceScalePercent),
            inputVolumePercent = normalizeVolume(raw.inputVolumePercent),
            outputVolumePercent = normalizeVolume(raw.outputVolumePercent),
            outputRoute = normalizeOutputRoute(raw.outputRoute),
            noiseSuppression = resolvedNoiseMode.usesAiSuppressor,
            noiseSuppressionMode = resolvedNoiseMode,
            soundEffectVolumePercent = normalizeVolume(raw.soundEffectVolumePercent),
            cameraDeviceId = normalizeCameraDeviceId(raw.cameraDeviceId),
            screenShareQualityPreset = normalizedPreset,
        )
        val editor = prefs.edit()
            .putString(KEY_LANGUAGE, next.language)
            .putInt(KEY_INTERFACE_SCALE, next.interfaceScalePercent)
            .putInt(KEY_INPUT_VOLUME, next.inputVolumePercent)
            .putInt(KEY_OUTPUT_VOLUME, next.outputVolumePercent)
            .putString(KEY_OUTPUT_ROUTE, next.outputRoute)
            .putBoolean(KEY_NOISE_SUPPRESSION, next.noiseSuppression)
            .putBoolean(KEY_ECHO_CANCELLATION, next.echoCancellation)
            .putBoolean(KEY_AUTO_GAIN_CONTROL, next.autoGainControl)
            .putInt(KEY_SOUND_EFFECT_VOLUME, next.soundEffectVolumePercent)
            .putBoolean(KEY_MESSAGE_SOUND_ALL_CHANNELS, next.messageSoundAllChannels)
            .putString(KEY_CAMERA_DEVICE_ID, next.cameraDeviceId)
            .putBoolean(KEY_PIP_ENABLED, next.pipEnabled)
        if (hasStoredNoiseMode || noiseModeChanged) {
            editor.putString(KEY_NOISE_SUPPRESSION_MODE, next.noiseSuppressionMode.storageValue)
        }
        if (hasStoredPreset || presetChanged) {
            editor.putString(KEY_SCREEN_SHARE_QUALITY_PRESET, next.screenShareQualityPreset)
        }
        editor.apply()
        return next
    }

    companion object {
        private const val PREFS_NAME = "backspace_app_settings"
        private const val KEY_LANGUAGE = "app_language"
        private const val KEY_INTERFACE_SCALE = "interface_scale_percent"
        private const val KEY_INPUT_VOLUME = "voice_input_volume_percent"
        private const val KEY_OUTPUT_VOLUME = "voice_output_volume_percent"
        private const val KEY_OUTPUT_ROUTE = "voice_output_route"
        private const val KEY_NOISE_SUPPRESSION = "voice_noise_suppression"
        internal const val KEY_NOISE_SUPPRESSION_MODE = "voice_noise_suppression_mode"
        private const val KEY_ECHO_CANCELLATION = "voice_echo_cancellation"
        private const val KEY_AUTO_GAIN_CONTROL = "voice_auto_gain_control"
        private const val KEY_SOUND_EFFECT_VOLUME = "voice_sound_effect_volume_percent"
        private const val KEY_MESSAGE_SOUND_ALL_CHANNELS = "message_sound_all_channels"
        private const val KEY_CAMERA_DEVICE_ID = "video_camera_device_id"
        private const val KEY_PIP_ENABLED = "video_pip_enabled"
        internal const val KEY_SCREEN_SHARE_QUALITY_PRESET = "screen_share_quality_preset"

        const val DEFAULT_SCREEN_SHARE_QUALITY_PRESET = "low"

        const val LANG_KO = "ko"
        const val LANG_EN = "en"
        const val DEFAULT_LANGUAGE = LANG_KO
        val SUPPORTED_LANGUAGES = listOf(LANG_KO, LANG_EN)

        const val DEFAULT_INTERFACE_SCALE = 100
        val INTERFACE_SCALES = listOf(75, 85, 100, 115, 125, 140)

        const val MIN_VOLUME_PERCENT = 0
        const val DEFAULT_VOLUME_PERCENT = 100
        const val MAX_VOLUME_PERCENT = 200

        const val ROUTE_AUTO = "auto"
        const val ROUTE_SPEAKER = "speaker"
        const val ROUTE_EARPIECE = "earpiece"

        fun normalizeLanguage(value: String?): String = when (value?.trim()?.lowercase(Locale.ROOT)) {
            LANG_EN -> LANG_EN
            else -> LANG_KO
        }

        fun localeFor(language: String?): Locale = when (normalizeLanguage(language)) {
            LANG_EN -> Locale.ENGLISH
            else -> Locale.KOREAN
        }

        fun currentLanguage(context: Context): String = normalizeLanguage(
            (context.applicationContext ?: context)
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANGUAGE, DEFAULT_LANGUAGE)
        )

        fun currentLocale(context: Context): Locale = localeFor(currentLanguage(context))

        fun normalizeInterfaceScale(value: Int): Int =
            if (value in INTERFACE_SCALES) value else DEFAULT_INTERFACE_SCALE

        fun normalizeVolume(value: Int): Int =
            value.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT)

        fun normalizeOutputRoute(value: String?): String = when (value) {
            ROUTE_SPEAKER, ROUTE_EARPIECE -> value
            else -> ROUTE_AUTO
        }

        fun normalizeCameraDeviceId(value: String?): String? =
            value?.trim()?.takeIf { it.isNotEmpty() }

        fun normalizeScreenShareQualityPreset(value: String?): String =
            ScreenShareQualityPreset.fromStorageValue(value).storageValue

        fun localizedContext(base: Context): Context {
            val locale = currentLocale(base)
            Locale.setDefault(locale)
            val config = Configuration(base.resources.configuration)
            config.setLocales(LocaleList(locale))
            return base.createConfigurationContext(config)
        }

        fun applyAppConfig(base: Context): Context {
            val prefs = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val locale = localeFor(prefs.getString(KEY_LANGUAGE, DEFAULT_LANGUAGE))
            Locale.setDefault(locale)
            val scale = normalizeInterfaceScale(prefs.getInt(KEY_INTERFACE_SCALE, DEFAULT_INTERFACE_SCALE))
            val config = Configuration(base.resources.configuration)
            config.setLocales(LocaleList(locale))
            if (scale != DEFAULT_INTERFACE_SCALE) {
                val baseDpi = if (config.densityDpi > 0 && config.densityDpi != Configuration.DENSITY_DPI_UNDEFINED) {
                    config.densityDpi
                } else {
                    base.resources.displayMetrics.densityDpi
                }
                if (baseDpi > 0) {
                    config.densityDpi = (baseDpi * scale / 100f).roundToInt().coerceAtLeast(120)
                }
            }
            return base.createConfigurationContext(config)
        }

        fun applyDisplayScale(base: Context): Context = applyAppConfig(base)
    }
}

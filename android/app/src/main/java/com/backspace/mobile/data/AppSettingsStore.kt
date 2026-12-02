package com.backspace.mobile.data

import android.content.Context
import android.content.res.Configuration
import kotlin.math.roundToInt

data class AppSettings(
    val interfaceScalePercent: Int = AppSettingsStore.DEFAULT_INTERFACE_SCALE,
    val inputVolumePercent: Int = AppSettingsStore.DEFAULT_VOLUME_PERCENT,
    val outputVolumePercent: Int = AppSettingsStore.DEFAULT_VOLUME_PERCENT,
    val outputRoute: String = AppSettingsStore.ROUTE_AUTO,
    val noiseSuppression: Boolean = true,
    val echoCancellation: Boolean = true,
    val autoGainControl: Boolean = true,
)

class AppSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings = AppSettings(
        interfaceScalePercent = normalizeInterfaceScale(prefs.getInt(KEY_INTERFACE_SCALE, DEFAULT_INTERFACE_SCALE)),
        inputVolumePercent = normalizeVolume(prefs.getInt(KEY_INPUT_VOLUME, DEFAULT_VOLUME_PERCENT)),
        outputVolumePercent = normalizeVolume(prefs.getInt(KEY_OUTPUT_VOLUME, DEFAULT_VOLUME_PERCENT)),
        outputRoute = normalizeOutputRoute(prefs.getString(KEY_OUTPUT_ROUTE, ROUTE_AUTO)),
        noiseSuppression = prefs.getBoolean(KEY_NOISE_SUPPRESSION, true),
        echoCancellation = prefs.getBoolean(KEY_ECHO_CANCELLATION, true),
        autoGainControl = prefs.getBoolean(KEY_AUTO_GAIN_CONTROL, true),
    )

    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val raw = transform(load())
        val next = raw.copy(
            interfaceScalePercent = normalizeInterfaceScale(raw.interfaceScalePercent),
            inputVolumePercent = normalizeVolume(raw.inputVolumePercent),
            outputVolumePercent = normalizeVolume(raw.outputVolumePercent),
            outputRoute = normalizeOutputRoute(raw.outputRoute),
        )
        prefs.edit()
            .putInt(KEY_INTERFACE_SCALE, next.interfaceScalePercent)
            .putInt(KEY_INPUT_VOLUME, next.inputVolumePercent)
            .putInt(KEY_OUTPUT_VOLUME, next.outputVolumePercent)
            .putString(KEY_OUTPUT_ROUTE, next.outputRoute)
            .putBoolean(KEY_NOISE_SUPPRESSION, next.noiseSuppression)
            .putBoolean(KEY_ECHO_CANCELLATION, next.echoCancellation)
            .putBoolean(KEY_AUTO_GAIN_CONTROL, next.autoGainControl)
            .apply()
        return next
    }

    companion object {
        private const val PREFS_NAME = "backspace_app_settings"
        private const val KEY_INTERFACE_SCALE = "interface_scale_percent"
        private const val KEY_INPUT_VOLUME = "voice_input_volume_percent"
        private const val KEY_OUTPUT_VOLUME = "voice_output_volume_percent"
        private const val KEY_OUTPUT_ROUTE = "voice_output_route"
        private const val KEY_NOISE_SUPPRESSION = "voice_noise_suppression"
        private const val KEY_ECHO_CANCELLATION = "voice_echo_cancellation"
        private const val KEY_AUTO_GAIN_CONTROL = "voice_auto_gain_control"

        const val DEFAULT_INTERFACE_SCALE = 100
        val INTERFACE_SCALES = listOf(75, 85, 100, 115, 125, 140)

        const val MIN_VOLUME_PERCENT = 0
        const val DEFAULT_VOLUME_PERCENT = 100
        const val MAX_VOLUME_PERCENT = 200

        const val ROUTE_AUTO = "auto"
        const val ROUTE_SPEAKER = "speaker"
        const val ROUTE_EARPIECE = "earpiece"

        fun normalizeInterfaceScale(value: Int): Int =
            if (value in INTERFACE_SCALES) value else DEFAULT_INTERFACE_SCALE

        fun normalizeVolume(value: Int): Int =
            value.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT)

        fun normalizeOutputRoute(value: String?): String = when (value) {
            ROUTE_SPEAKER, ROUTE_EARPIECE -> value
            else -> ROUTE_AUTO
        }

        fun applyDisplayScale(base: Context): Context {
            val scale = normalizeInterfaceScale(
                base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getInt(KEY_INTERFACE_SCALE, DEFAULT_INTERFACE_SCALE)
            )
            if (scale == DEFAULT_INTERFACE_SCALE) return base
            val config = Configuration(base.resources.configuration)
            val baseDpi = if (config.densityDpi > 0 && config.densityDpi != Configuration.DENSITY_DPI_UNDEFINED) {
                config.densityDpi
            } else {
                base.resources.displayMetrics.densityDpi
            }
            if (baseDpi <= 0) return base
            config.densityDpi = (baseDpi * scale / 100f).roundToInt().coerceAtLeast(120)
            return base.createConfigurationContext(config)
        }
    }
}

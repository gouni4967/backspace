package com.backspace.mobile.voice

import android.app.ActivityManager
import android.content.Context
import java.util.Locale

enum class NoiseSuppressionMode(val storageValue: String) {
    OFF("off"),
    RNNOISE("rnnoise"),
    DEEPFILTER("deepfilter");

    val usesAiSuppressor: Boolean
        get() = this != OFF

    companion object {
        /**
         * Devices at or below ~4.5 GB physical RAM (e.g. 3 GB / 4 GB phones such as Redmi 9)
         * default to ultra-lightweight RNNoise (~100 KB, <1% CPU) instead of DeepFilterNet3
         * to keep RAM pressure low and avoid background LMKD kills.
         */
        const val LOW_RAM_THRESHOLD_BYTES: Long = 4_500_000_000L

        fun defaultForDevice(totalRamBytes: Long?, isLowRamDevice: Boolean): NoiseSuppressionMode {
            if (isLowRamDevice) return RNNOISE
            if (totalRamBytes != null && totalRamBytes in 1L..LOW_RAM_THRESHOLD_BYTES) return RNNOISE
            return DEEPFILTER
        }

        fun defaultForContext(context: Context): NoiseSuppressionMode = runCatching {
            val am = context.applicationContext.getSystemService(ActivityManager::class.java)
            if (am == null) return@runCatching RNNOISE
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            defaultForDevice(info.totalMem, am.isLowRamDevice)
        }.getOrDefault(RNNOISE)

        fun fromStorageValueOrNull(value: String?): NoiseSuppressionMode? = when (value?.trim()?.lowercase(Locale.ROOT)) {
            "off", "none", "disabled" -> OFF
            "rnnoise", "light", "lite" -> RNNOISE
            "deepfilter", "deepfilternet", "strong", "high" -> DEEPFILTER
            else -> null
        }

        fun resolve(
            storedMode: String?,
            legacyNoiseSuppression: Boolean,
            defaultAiMode: NoiseSuppressionMode,
        ): NoiseSuppressionMode {
            fromStorageValueOrNull(storedMode)?.let { return it }
            return if (legacyNoiseSuppression) defaultAiMode else OFF
        }
    }
}

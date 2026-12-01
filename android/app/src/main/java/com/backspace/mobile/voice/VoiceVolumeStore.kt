package com.backspace.mobile.voice

import android.content.Context

class VoiceVolumeStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val transientMixes = HashMap<Pair<String, RemoteAudioTrackType>, RemoteAudioMix>()

    fun get(volumeKey: String, type: RemoteAudioTrackType): RemoteAudioMix {
        if (volumeKey.isBlank()) return RemoteAudioMix()
        if (!isPersistableKey(volumeKey)) {
            return transientMixes[volumeKey to type] ?: RemoteAudioMix()
        }
        val volume = prefs.getInt(volumePrefKey(volumeKey, type), RemoteAudioMix.DEFAULT_VOLUME_PERCENT)
            .coerceIn(RemoteAudioMix.MIN_VOLUME_PERCENT, RemoteAudioMix.MAX_VOLUME_PERCENT)
        val muted = prefs.getBoolean(mutePrefKey(volumeKey, type), false)
        return RemoteAudioMix(volumePercent = volume, muted = muted)
    }

    fun set(volumeKey: String, type: RemoteAudioTrackType, mix: RemoteAudioMix): RemoteAudioMix {
        val normalized = RemoteAudioMix(
            volumePercent = mix.volumePercent.coerceIn(RemoteAudioMix.MIN_VOLUME_PERCENT, RemoteAudioMix.MAX_VOLUME_PERCENT),
            muted = mix.muted,
        )
        if (volumeKey.isBlank()) return normalized
        if (!isPersistableKey(volumeKey)) {
            if (normalized.volumePercent == RemoteAudioMix.DEFAULT_VOLUME_PERCENT && !normalized.muted) {
                transientMixes.remove(volumeKey to type)
            } else {
                transientMixes[volumeKey to type] = normalized
            }
            return normalized
        }
        val volKey = volumePrefKey(volumeKey, type)
        val muteKey = mutePrefKey(volumeKey, type)
        prefs.edit().apply {
            if (normalized.volumePercent == RemoteAudioMix.DEFAULT_VOLUME_PERCENT && !normalized.muted) {
                remove(volKey)
                remove(muteKey)
            } else {
                putInt(volKey, normalized.volumePercent)
                putBoolean(muteKey, normalized.muted)
            }
        }.apply()
        return normalized
    }

    fun clearAll() {
        transientMixes.clear()
        prefs.edit().clear().apply()
    }

    private fun volumePrefKey(volumeKey: String, type: RemoteAudioTrackType): String = when (type) {
        RemoteAudioTrackType.MICROPHONE -> "mic_vol:$volumeKey"
        RemoteAudioTrackType.SCREEN_SHARE_AUDIO -> "share_vol:$volumeKey"
    }

    private fun mutePrefKey(volumeKey: String, type: RemoteAudioTrackType): String = when (type) {
        RemoteAudioTrackType.MICROPHONE -> "mic_mute:$volumeKey"
        RemoteAudioTrackType.SCREEN_SHARE_AUDIO -> "share_mute:$volumeKey"
    }

    companion object {
        private const val PREFS_NAME = "backspace_voice_volumes"

        fun volumeKeyFor(userId: String?, rawIdentity: String, sid: String): String {
            userId?.trim()?.takeIf { it.isNotEmpty() }?.let { return "uid:$it" }
            rawIdentity.trim().takeIf { it.isNotEmpty() }?.let { return "id:$it" }
            return "sid:${sid.trim()}"
        }

        fun isPersistableKey(volumeKey: String): Boolean =
            volumeKey.startsWith("uid:") || volumeKey.startsWith("id:")
    }
}

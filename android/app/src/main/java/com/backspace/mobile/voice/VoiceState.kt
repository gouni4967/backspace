package com.backspace.mobile.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class VoicePhase {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

enum class RemoteAudioTrackType {
    MICROPHONE,
    SCREEN_SHARE_AUDIO,
}

enum class ScreenShareVideoState {
    NOT_WATCHING,
    LIVE,
    CONNECTING,
    MUTED,
    PAUSED,
    UNSUPPORTED,
}

enum class LocalScreenSharePhase {
    IDLE,
    STARTING,
    ACTIVE,
}

enum class LocalScreenShareAudioPhase {
    OFF,
    STARTING,
    ACTIVE,
    UNAVAILABLE,
}

data class LocalScreenShareState(
    val phase: LocalScreenSharePhase = LocalScreenSharePhase.IDLE,
    val trackSid: String? = null,
    val canShare: Boolean = true,
    val statusMessage: String? = null,
    val isError: Boolean = false,
    val qualityPreset: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT,
    val audioPhase: LocalScreenShareAudioPhase = LocalScreenShareAudioPhase.OFF,
    val audioTrackSid: String? = null,
    val audioStatusMessage: String? = null,
) {
    val isActive: Boolean get() = phase == LocalScreenSharePhase.ACTIVE
    val isStarting: Boolean get() = phase == LocalScreenSharePhase.STARTING
    val isAudioActive: Boolean get() = audioPhase == LocalScreenShareAudioPhase.ACTIVE
    val isAudioStarting: Boolean get() = audioPhase == LocalScreenShareAudioPhase.STARTING
}

data class RemoteAudioMix(
    val volumePercent: Int = DEFAULT_VOLUME_PERCENT,
    val muted: Boolean = false,
) {
    val isEffectivelyMuted: Boolean
        get() = muted || volumePercent.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT) <= 0

    fun effectiveGain(): Double {
        val clamped = volumePercent.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT)
        return if (muted || clamped <= 0) 0.0 else clamped / 100.0
    }

    fun effectiveOutputGain(
        trackType: RemoteAudioTrackType,
        masterGain: Double,
        remoteMicsMuted: Boolean = false,
    ): Double {
        if (remoteMicsMuted && trackType == RemoteAudioTrackType.MICROPHONE) return 0.0
        val safeMaster = masterGain.coerceAtLeast(0.0)
        return (effectiveGain() * safeMaster).coerceIn(0.0, MAX_OUTPUT_GAIN)
    }

    fun toggleMute(): RemoteAudioMix {
        val clamped = volumePercent.coerceIn(MIN_VOLUME_PERCENT, MAX_VOLUME_PERCENT)
        return if (muted || clamped <= 0) {
            RemoteAudioMix(
                volumePercent = if (clamped <= 0) DEFAULT_VOLUME_PERCENT else clamped,
                muted = false,
            )
        } else {
            RemoteAudioMix(volumePercent = clamped, muted = true)
        }
    }

    companion object {
        const val MIN_VOLUME_PERCENT = 0
        const val DEFAULT_VOLUME_PERCENT = 100
        const val MAX_VOLUME_PERCENT = 200
        const val MAX_OUTPUT_GAIN = 4.0
    }
}

data class VoiceParticipant(
    val identity: String,
    val userId: String?,
    val volumeKey: String = "",
    val name: String,
    val isLocal: Boolean,
    val isMuted: Boolean,
    val isSpeaking: Boolean,
    val hasMicTrack: Boolean = false,
    val micVolumePercent: Int = RemoteAudioMix.DEFAULT_VOLUME_PERCENT,
    val micMutedLocally: Boolean = false,
    val hasUnsupportedAudioTrack: Boolean = false,
)

data class VoiceScreenShareTile(
    val key: String,
    val participantIdentity: String,
    val userId: String?,
    val volumeKey: String,
    val ownerName: String,
    val videoTrackSid: String?,
    val audioTrackSid: String?,
    val isWatching: Boolean = false,
    val videoState: ScreenShareVideoState,
    val videoStatusMessage: String? = null,
    val isCamera: Boolean = false,
    val hasAudioTrack: Boolean = false,
    val audioSubscribed: Boolean = false,
    val audioMutedByPublisher: Boolean = false,
    val audioVolumePercent: Int = RemoteAudioMix.DEFAULT_VOLUME_PERCENT,
    val audioMutedLocally: Boolean = false,
    val audioStatusMessage: String? = null,
)

data class VoiceUiState(
    val sessionId: Long = 0L,
    val phase: VoicePhase = VoicePhase.IDLE,
    val channelId: String? = null,
    val channelName: String? = null,
    val muted: Boolean = false,
    val remoteMicsMuted: Boolean = false,
    val cameraEnabled: Boolean = false,
    val cameraChanging: Boolean = false,
    val wsReady: Boolean = false,
    val participants: List<String> = emptyList(),
    val participantTiles: List<VoiceParticipant> = emptyList(),
    val screenShareTiles: List<VoiceScreenShareTile> = emptyList(),
    val localScreenShare: LocalScreenShareState = LocalScreenShareState(),
    val message: String? = null,
    val activeOutputDeviceName: String? = null,
)

object VoiceStateStore {
    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    fun update(transform: (VoiceUiState) -> VoiceUiState) {
        _state.update(transform)
    }

    fun setMicLevel(level: Float) {
        _micLevel.value = level.coerceIn(0f, 1f)
    }

    fun reset() {
        _micLevel.value = 0f
        _state.value = VoiceUiState()
    }
}

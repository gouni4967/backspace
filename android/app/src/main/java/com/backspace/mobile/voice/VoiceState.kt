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

data class VoiceUiState(
    val phase: VoicePhase = VoicePhase.IDLE,
    val channelId: String? = null,
    val channelName: String? = null,
    val muted: Boolean = false,
    val wsReady: Boolean = false,
    val participants: List<String> = emptyList(),
    val message: String? = null,
)

object VoiceStateStore {
    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    fun update(transform: (VoiceUiState) -> VoiceUiState) {
        _state.update(transform)
    }

    fun reset() {
        _state.value = VoiceUiState()
    }
}

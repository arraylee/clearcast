package com.clearcast.lancast.sender

import com.clearcast.lancast.protocol.AudioMode
import com.clearcast.lancast.protocol.QualityPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CastConnectionState {
    IDLE,
    CONNECTING,
    CASTING,
    ERROR
}

data class SenderUiState(
    val state: CastConnectionState = CastConnectionState.IDLE,
    val receiverName: String = "",
    val receiverIp: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val codecLabel: String = "H.264",
    val targetFps: Int = 30,
    val actualFps: Int = 0,
    val actualBitrateMbps: Float = 0f,
    val rttMs: Long = 0L,
    val preset: QualityPreset = QualityPreset.CLASS_CRISP,
    val audioMode: AudioMode = AudioMode.SYSTEM_INTERNAL,
    val audioActive: Boolean = false,
    val audioLevel: Int = 0, // 0..100
    val silentAudioWarning: Boolean = false,
    val droppedFrames: Int = 0,
    val statusText: String = "未连接",
    val errorMessage: String? = null
)

object CastSessionBus {
    private val _state = MutableStateFlow(SenderUiState())
    val state: StateFlow<SenderUiState> = _state.asStateFlow()

    fun update(transform: (SenderUiState) -> SenderUiState) {
        _state.value = transform(_state.value)
    }

    fun reset() {
        _state.value = SenderUiState()
    }
}

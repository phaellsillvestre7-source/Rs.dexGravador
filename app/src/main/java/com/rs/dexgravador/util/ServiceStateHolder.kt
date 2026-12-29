package com.rs.dexgravador.util

import android.net.Uri
import com.rs.dexgravador.model.RecordingPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class OverlayUiState(
    val isServiceRunning: Boolean = false,
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val elapsedMs: Long = 0L,
    val countdownRemaining: Int = 0,
    val activeDisplayId: Int = 0,
    val activeDisplayLabel: String = "",
    val lastSavedUri: Uri? = null,
    val lastError: String? = null,
    val recordingCountTrigger: Int = 0
)

object ServiceStateHolder {

    private val _state = MutableStateFlow(OverlayUiState())
    val state: StateFlow<OverlayUiState> = _state.asStateFlow()

    fun update(transform: (OverlayUiState) -> OverlayUiState) {
        _state.update(transform)
    }

    fun notifyRecordingSaved(uri: Uri) {
        _state.update {
            it.copy(
                lastSavedUri = uri,
                lastError = null,
                recordingCountTrigger = it.recordingCountTrigger + 1
            )
        }
    }

    fun notifyError(message: String) {
        _state.update { it.copy(lastError = message) }
    }

    fun clearError() {
        _state.update { it.copy(lastError = null) }
    }
}

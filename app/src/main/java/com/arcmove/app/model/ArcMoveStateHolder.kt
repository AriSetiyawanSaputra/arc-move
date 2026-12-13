package com.arcmove.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single Source of Truth for synchronizing state across MainActivity,
 * FloatingBubbleService, ScreenCaptureService, and ArcMoveAccessibilityService.
 */
object ArcMoveStateHolder {

    private val _uiState = MutableStateFlow(ArcMoveUiState())
    val uiState: StateFlow<ArcMoveUiState> = _uiState.asStateFlow()

    /**
     * Dedicated low-latency signal for anti-self-occlusion: ScreenCaptureService sets this
     * to true before acquiring a board frame and false immediately after, while
     * FloatingBubbleService observes it on Main to toggle ArrowOverlayView visibility.
     */
    private val _arrowsTemporarilyHidden = MutableStateFlow(false)
    val arrowsTemporarilyHidden: StateFlow<Boolean> = _arrowsTemporarilyHidden.asStateFlow()

    val currentState: ArcMoveUiState
        get() = _uiState.value

    fun setArrowsTemporarilyHidden(hidden: Boolean) {
        _arrowsTemporarilyHidden.value = hidden
    }

    fun setCaptureRunning(running: Boolean) {
        _uiState.update { state ->
            if (!running) {
                state.copy(
                    isCaptureRunning = false,
                    isAnalysisEnabled = false
                )
            } else {
                state.copy(isCaptureRunning = true)
            }
        }
    }

    fun setTemplateCalibrated(calibrated: Boolean) {
        _uiState.update { it.copy(isTemplateCalibrated = calibrated) }
    }

    fun setServiceRunning(running: Boolean) {
        _uiState.update { state ->
            if (!running) {
                state.copy(
                    isServiceRunning = false,
                    isAnalysisEnabled = false,
                    isAutoMovePaused = false
                )
            } else {
                state.copy(isServiceRunning = true)
            }
        }
    }

    fun setAnalysisEnabled(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                isAnalysisEnabled = enabled,
                isAutoMovePaused = if (!enabled) false else state.isAutoMovePaused
            )
        }
    }

    fun setActiveMode(mode: AssistMode) {
        _uiState.update { state ->
            state.copy(
                activeMode = mode,
                isAutoMovePaused = false
            )
        }
    }

    fun setPlayerSide(side: PlayerSide) {
        _uiState.update { it.copy(playerSide = side) }
    }

    fun setSpeedPreset(preset: AnalysisSpeedPreset) {
        _uiState.update { it.copy(speedPreset = preset) }
    }

    fun setCalibration(calibration: BoardCalibration?) {
        _uiState.update { it.copy(calibration = calibration) }
    }

    fun setLatestResult(result: EngineAnalysisResult?) {
        _uiState.update { state ->
            state.copy(
                latestResult = result,
                tacticalExplanation = null,
                isExplanationLoading = false
            )
        }
    }

    fun setClockThresholdSeconds(seconds: Int) {
        _uiState.update { it.copy(clockThresholdSeconds = seconds.coerceAtLeast(1)) }
    }

    fun setAutoMovePaused(paused: Boolean) {
        _uiState.update { it.copy(isAutoMovePaused = paused) }
    }

    fun setTacticalExplanation(explanation: String?, loading: Boolean = false) {
        _uiState.update {
            it.copy(
                tacticalExplanation = explanation,
                isExplanationLoading = loading
            )
        }
    }

    fun triggerAutoMoveKillSwitch() {
        _uiState.update { state ->
            if (state.activeMode == AssistMode.AUTO_MOVE) {
                state.copy(
                    isAnalysisEnabled = false,
                    isAutoMovePaused = true
                )
            } else {
                state
            }
        }
    }
}

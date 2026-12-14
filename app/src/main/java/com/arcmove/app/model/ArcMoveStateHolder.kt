package com.arcmove.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single Source of Truth for synchronizing state across MainActivity,
 * FloatingBubbleService, and ScreenCaptureService.
 */
object ArcMoveStateHolder {

    private val _uiState = MutableStateFlow(ArcMoveUiState())
    val uiState: StateFlow<ArcMoveUiState> = _uiState.asStateFlow()

    /**
     * Dedicated low-latency signal for anti-self-occlusion: ScreenCaptureService sets this
     * to true before acquiring a clean board frame and false immediately after, while
     * FloatingBubbleService observes it on Main to toggle ArrowOverlayView visibility.
     */
    private val _arrowsTemporarilyHidden = MutableStateFlow(false)
    val arrowsTemporarilyHidden: StateFlow<Boolean> = _arrowsTemporarilyHidden.asStateFlow()

    /**
     * Tracks whether the 260dp floating quick-menu popup is currently attached on screen so
     * ScreenCaptureService pauses board-diff watching while the popup occludes the board.
     */
    private val _isPopupMenuOpen = MutableStateFlow(false)
    val isPopupMenuOpen: StateFlow<Boolean> = _isPopupMenuOpen.asStateFlow()

    val currentState: ArcMoveUiState
        get() = _uiState.value

    fun setArrowsTemporarilyHidden(hidden: Boolean) {
        _arrowsTemporarilyHidden.value = hidden
    }

    fun setPopupMenuOpen(open: Boolean) {
        _isPopupMenuOpen.value = open
    }

    fun setCaptureRunning(running: Boolean) {
        _uiState.update { state ->
            if (!running) {
                state.copy(
                    isCaptureRunning = false,
                    isAnalysisEnabled = false
                )
            } else {
                state.copy(
                    isCaptureRunning = true,
                    overlayStatus = if (state.overlayStatus == OverlayStatus.PROJECTION_STOPPED) {
                        OverlayStatus.READY
                    } else {
                        state.overlayStatus
                    },
                    overlayStatusMessage = if (state.overlayStatus == OverlayStatus.PROJECTION_STOPPED) {
                        null
                    } else {
                        state.overlayStatusMessage
                    }
                )
            }
        }
    }

    fun setTemplateCalibrated(calibrated: Boolean) {
        _uiState.update { it.copy(isTemplateCalibrated = calibrated) }
    }

    fun setServiceRunning(running: Boolean) {
        if (!running) {
            _isPopupMenuOpen.value = false
        }
        _uiState.update { state ->
            if (!running) {
                state.copy(
                    isServiceRunning = false,
                    isAnalysisEnabled = false,
                    latestResult = null,
                    overlayStatus = OverlayStatus.READY,
                    overlayStatusMessage = null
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
                overlayStatus = if (!enabled && state.overlayStatus != OverlayStatus.PROJECTION_STOPPED) {
                    OverlayStatus.READY
                } else {
                    state.overlayStatus
                }
            )
        }
    }

    fun setActiveMode(mode: AssistMode) {
        _uiState.update { state ->
            state.copy(activeMode = mode)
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
                overlayStatus = if (result != null && result.candidates.isNotEmpty()) {
                    OverlayStatus.READY
                } else {
                    state.overlayStatus
                },
                overlayStatusMessage = if (result != null && result.candidates.isNotEmpty()) {
                    null
                } else {
                    state.overlayStatusMessage
                }
            )
        }
    }

    fun setClockThresholdSeconds(seconds: Int) {
        _uiState.update { it.copy(clockThresholdSeconds = seconds.coerceAtLeast(1)) }
    }

    fun setOverlayStatus(status: OverlayStatus, customMessage: String? = null) {
        _uiState.update { state ->
            state.copy(
                overlayStatus = status,
                overlayStatusMessage = customMessage
            )
        }
    }
}

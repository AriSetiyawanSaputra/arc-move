package com.arcmove.app.model

import android.graphics.Rect

enum class AssistMode {
    EVERY_TURN,
    ON_DEMAND_CLOCK,
    AUTO_MOVE
}

enum class PlayerSide {
    WHITE,
    BLACK
}

data class BoardCalibration(
    val boardRect: Rect,
    val clockRect: Rect? = null,
    val screenWidth: Int,
    val screenHeight: Int
)

data class MoveCandidate(
    val rank: Int,
    val uciMove: String,
    val scoreCp: Int?,
    val mateIn: Int?,
    val winProbabilityPercent: Int,
    val pvLine: String
)

data class EngineAnalysisResult(
    val fen: String,
    val candidates: List<MoveCandidate>,
    val depth: Int,
    val timestampMs: Long
)

data class ArcMoveUiState(
    val isServiceRunning: Boolean = false,
    val isCaptureRunning: Boolean = false,
    val isAnalysisEnabled: Boolean = false,
    val isTemplateCalibrated: Boolean = false,
    val activeMode: AssistMode = AssistMode.EVERY_TURN,
    val playerSide: PlayerSide = PlayerSide.WHITE,
    val calibration: BoardCalibration? = null,
    val latestResult: EngineAnalysisResult? = null,
    val clockThresholdSeconds: Int = 30,
    val isAutoMovePaused: Boolean = false,
    val tacticalExplanation: String? = null,
    val isExplanationLoading: Boolean = false
)

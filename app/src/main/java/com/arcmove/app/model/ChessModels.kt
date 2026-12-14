package com.arcmove.app.model

import android.graphics.Rect
import java.util.concurrent.atomic.AtomicLong

enum class AssistMode {
    /** Mode 1 (Auto-Detect): continuously monitors the 8x8 board and updates Sticky Arrows on player turns. */
    EVERY_TURN,

    /** Mode 2 (Manual Scan): 1-tap scan on demand (+ optional clock threshold) with Force Reset. */
    ON_DEMAND_CLOCK
}

enum class PlayerSide {
    WHITE,
    BLACK
}

/**
 * Stockfish analysis speed preset balancing move latency (for 1-minute Bullet) vs search depth.
 */
enum class AnalysisSpeedPreset(val moveTimeMs: Long) {
    BULLET(150L),
    BLITZ(300L),
    RAPID(500L)
}

/**
 * Concise operational state rendered on the floating status pill so the user always knows
 * what ArcMove is doing (and immediately sees recoverable warnings like projection revocation).
 */
enum class OverlayStatus(val defaultLabel: String) {
    READY("Siap"),
    CALIBRATING("Kalibrasi…"),
    SCANNING("Memindai…"),
    ANALYZING("Menganalisis…"),
    BOARD_UNREADABLE("Papan tidak terbaca — ketuk ulang"),
    PROJECTION_STOPPED("Rekam layar terputus — ketuk ulang")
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
    val timestampMs: Long,
    val analysisId: Long = nextAnalysisId()
) {
    companion object {
        private val idSequence = AtomicLong(0L)

        fun nextAnalysisId(): Long = idSequence.incrementAndGet()
    }
}

data class ArcMoveUiState(
    val isServiceRunning: Boolean = false,
    val isCaptureRunning: Boolean = false,
    val isAnalysisEnabled: Boolean = false,
    val isTemplateCalibrated: Boolean = false,
    val activeMode: AssistMode = AssistMode.ON_DEMAND_CLOCK,
    val playerSide: PlayerSide = PlayerSide.WHITE,
    val speedPreset: AnalysisSpeedPreset = AnalysisSpeedPreset.BLITZ,
    val calibration: BoardCalibration? = null,
    val latestResult: EngineAnalysisResult? = null,
    val clockThresholdSeconds: Int = 30,
    val overlayStatus: OverlayStatus = OverlayStatus.READY,
    val overlayStatusMessage: String? = null
)

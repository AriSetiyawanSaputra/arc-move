package com.arcmove.app.util

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import com.arcmove.app.model.AnalysisSpeedPreset
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.BoardCalibration
import com.arcmove.app.model.PlayerSide

/**
 * Persistent storage manager backed by SharedPreferences for board calibration,
 * user preferences, and Mode 1 / Mode 2 usage guide acknowledgement flags.
 */
class PrefsManager(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun saveCalibration(calibration: BoardCalibration) {
        prefs.edit().apply {
            putBoolean(KEY_HAS_CALIBRATION, true)
            putInt(KEY_BOARD_LEFT, calibration.boardRect.left)
            putInt(KEY_BOARD_TOP, calibration.boardRect.top)
            putInt(KEY_BOARD_RIGHT, calibration.boardRect.right)
            putInt(KEY_BOARD_BOTTOM, calibration.boardRect.bottom)
            putInt(KEY_SCREEN_WIDTH, calibration.screenWidth)
            putInt(KEY_SCREEN_HEIGHT, calibration.screenHeight)

            val clock = calibration.clockRect
            if (clock != null && clock.width() > 0 && clock.height() > 0) {
                putBoolean(KEY_HAS_CLOCK_RECT, true)
                putInt(KEY_CLOCK_LEFT, clock.left)
                putInt(KEY_CLOCK_TOP, clock.top)
                putInt(KEY_CLOCK_RIGHT, clock.right)
                putInt(KEY_CLOCK_BOTTOM, clock.bottom)
            } else {
                putBoolean(KEY_HAS_CLOCK_RECT, false)
                remove(KEY_CLOCK_LEFT)
                remove(KEY_CLOCK_TOP)
                remove(KEY_CLOCK_RIGHT)
                remove(KEY_CLOCK_BOTTOM)
            }
            apply()
        }
    }

    fun loadCalibration(): BoardCalibration? {
        if (!prefs.getBoolean(KEY_HAS_CALIBRATION, false)) return null

        val boardRect = Rect(
            prefs.getInt(KEY_BOARD_LEFT, 0),
            prefs.getInt(KEY_BOARD_TOP, 0),
            prefs.getInt(KEY_BOARD_RIGHT, 0),
            prefs.getInt(KEY_BOARD_BOTTOM, 0)
        )
        if (boardRect.width() <= 0 || boardRect.height() <= 0) return null

        val clockRect = if (prefs.getBoolean(KEY_HAS_CLOCK_RECT, false)) {
            Rect(
                prefs.getInt(KEY_CLOCK_LEFT, 0),
                prefs.getInt(KEY_CLOCK_TOP, 0),
                prefs.getInt(KEY_CLOCK_RIGHT, 0),
                prefs.getInt(KEY_CLOCK_BOTTOM, 0)
            ).takeIf { it.width() > 0 && it.height() > 0 }
        } else {
            null
        }

        val screenWidth = prefs.getInt(KEY_SCREEN_WIDTH, 0)
        val screenHeight = prefs.getInt(KEY_SCREEN_HEIGHT, 0)

        return BoardCalibration(
            boardRect = boardRect,
            clockRect = clockRect,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
    }

    fun clearCalibration() {
        prefs.edit()
            .putBoolean(KEY_HAS_CALIBRATION, false)
            .putBoolean(KEY_HAS_CLOCK_RECT, false)
            .remove(KEY_BOARD_LEFT)
            .remove(KEY_BOARD_TOP)
            .remove(KEY_BOARD_RIGHT)
            .remove(KEY_BOARD_BOTTOM)
            .remove(KEY_CLOCK_LEFT)
            .remove(KEY_CLOCK_TOP)
            .remove(KEY_CLOCK_RIGHT)
            .remove(KEY_CLOCK_BOTTOM)
            .apply()
    }

    fun savePlayerSide(side: PlayerSide) {
        prefs.edit().putString(KEY_PLAYER_SIDE, side.name).apply()
    }

    fun loadPlayerSide(): PlayerSide {
        val raw = prefs.getString(KEY_PLAYER_SIDE, PlayerSide.WHITE.name)
        return runCatching { PlayerSide.valueOf(raw ?: PlayerSide.WHITE.name) }
            .getOrDefault(PlayerSide.WHITE)
    }

    fun saveSpeedPreset(preset: AnalysisSpeedPreset) {
        prefs.edit().putString(KEY_SPEED_PRESET, preset.name).apply()
    }

    fun loadSpeedPreset(): AnalysisSpeedPreset {
        val raw = prefs.getString(KEY_SPEED_PRESET, AnalysisSpeedPreset.BLITZ.name)
        return runCatching { AnalysisSpeedPreset.valueOf(raw ?: AnalysisSpeedPreset.BLITZ.name) }
            .getOrDefault(AnalysisSpeedPreset.BLITZ)
    }

    fun saveClockThresholdSeconds(seconds: Int) {
        prefs.edit().putInt(KEY_CLOCK_THRESHOLD_SEC, seconds.coerceIn(5, 300)).apply()
    }

    fun loadClockThresholdSeconds(): Int {
        return prefs.getInt(KEY_CLOCK_THRESHOLD_SEC, DEFAULT_CLOCK_THRESHOLD_SEC).coerceIn(5, 300)
    }

    fun hasSeenModeGuide(mode: AssistMode): Boolean {
        val key = when (mode) {
            AssistMode.EVERY_TURN -> KEY_SEEN_GUIDE_MODE_1
            AssistMode.ON_DEMAND_CLOCK -> KEY_SEEN_GUIDE_MODE_2
        }
        return prefs.getBoolean(key, false)
    }

    fun markModeGuideSeen(mode: AssistMode) {
        val key = when (mode) {
            AssistMode.EVERY_TURN -> KEY_SEEN_GUIDE_MODE_1
            AssistMode.ON_DEMAND_CLOCK -> KEY_SEEN_GUIDE_MODE_2
        }
        prefs.edit().putBoolean(key, true).apply()
    }

    companion object {
        private const val PREFS_NAME = "arcmove_prefs"
        private const val DEFAULT_CLOCK_THRESHOLD_SEC = 30
        private const val KEY_HAS_CALIBRATION = "has_calibration"
        private const val KEY_BOARD_LEFT = "board_left"
        private const val KEY_BOARD_TOP = "board_top"
        private const val KEY_BOARD_RIGHT = "board_right"
        private const val KEY_BOARD_BOTTOM = "board_bottom"
        private const val KEY_HAS_CLOCK_RECT = "has_clock_rect"
        private const val KEY_CLOCK_LEFT = "clock_left"
        private const val KEY_CLOCK_TOP = "clock_top"
        private const val KEY_CLOCK_RIGHT = "clock_right"
        private const val KEY_CLOCK_BOTTOM = "clock_bottom"
        private const val KEY_SCREEN_WIDTH = "screen_width"
        private const val KEY_SCREEN_HEIGHT = "screen_height"
        private const val KEY_PLAYER_SIDE = "player_side"
        private const val KEY_SPEED_PRESET = "speed_preset"
        private const val KEY_CLOCK_THRESHOLD_SEC = "clock_threshold_sec"
        private const val KEY_SEEN_GUIDE_MODE_1 = "seen_guide_mode_1"
        private const val KEY_SEEN_GUIDE_MODE_2 = "seen_guide_mode_2"
    }
}

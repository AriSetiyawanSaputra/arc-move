package com.arcmove.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.arcmove.app.R
import com.arcmove.app.engine.StockfishEngine
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.BoardCalibration
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.ui.MainActivity
import com.arcmove.app.util.PrefsManager
import com.arcmove.app.vision.AdaptiveTemplateClassifier
import com.arcmove.app.vision.BoardAutoLocator
import com.arcmove.app.vision.BoardStateTracker
import com.arcmove.app.vision.BoardUpdateResult
import com.arcmove.app.vision.CapturedCrops
import com.arcmove.app.vision.ClockOcrReader
import com.arcmove.app.vision.OnnxBoardClassifier
import com.arcmove.app.vision.PieceType
import com.arcmove.app.vision.PixelDiffGate
import com.arcmove.app.vision.ScreenCaptureManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Android 14+ compliant Foreground Service (`mediaProjection`) orchestrating:
 * - Zero-flicker two-stage board monitoring (watches raw frames while arrows are visible so
 *   arrows NEVER blink on a static board; clears/hides arrows only when a move occurs)
 * - Hybrid piece classification (`OnnxBoardClassifier` -> `AdaptiveTemplateClassifier` fallback)
 * - `BoardStateTracker` (2-frame stability debounce + full chess legality + 2-ply fast-reply support)
 * - Mode 1 (`EVERY_TURN`) continuous monitoring
 * - Mode 2 (`ON_DEMAND_CLOCK`) 1 FPS ML Kit clock OCR + manual one-shot scan + 6s auto-hide
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val captureMutex = Mutex()

    private lateinit var notificationManager: NotificationManager
    private lateinit var prefsManager: PrefsManager
    private lateinit var captureManager: ScreenCaptureManager
    private lateinit var adaptiveClassifier: AdaptiveTemplateClassifier
    private lateinit var pieceClassifier: OnnxBoardClassifier
    private lateinit var stockfishEngine: StockfishEngine
    private lateinit var clockOcrReader: ClockOcrReader

    private val boardStateTracker = BoardStateTracker()
    private val cleanBoardDiffGate = PixelDiffGate(maxSquareDiffThreshold = 9.0f)
    private val mode1VisibleArrowDiffGate = PixelDiffGate(maxSquareDiffThreshold = 13.0f)
    private val mode2VisibleArrowDiffGate = PixelDiffGate(maxSquareDiffThreshold = 13.0f)

    private var monitorJob: Job? = null
    private var mode2AutoHideJob: Job? = null

    private var hasShownTemplateHint = false
    private var hasShownRejectHint = false
    private var hasShownBlackScreenHint = false
    private var consecutiveRejectedFrames = 0
    private var movesObservedThisSession = 0
    private var lastAutoRelocateAttemptMs = 0L
    private var lastMode2ClockTriggerMs = 0L
    private var lastToastMessage: String? = null
    private var lastToastAtMs: Long = 0L
    private var lastStepWasStabilizing: Boolean = false

    @Volatile
    private var lastAnalyzedFen: String? = null

    @Volatile
    private var mode1ArrowsBaselineReady: Boolean = false

    @Volatile
    private var mode1ArrowsShownAtMs: Long = 0L

    @Volatile
    private var mode1ArrowsShownFrameSeq: Long = 0L

    @Volatile
    private var mode2ArrowsShownAtMs: Long = 0L

    @Volatile
    private var isOneShotScanRunning: Boolean = false

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        prefsManager = PrefsManager(applicationContext)
        captureManager = ScreenCaptureManager(applicationContext)
        adaptiveClassifier = AdaptiveTemplateClassifier(applicationContext)
        pieceClassifier = OnnxBoardClassifier(applicationContext, adaptiveClassifier)
        stockfishEngine = StockfishEngine(applicationContext)
        clockOcrReader = ClockOcrReader()

        createNotificationChannel()
        ArcMoveStateHolder.setTemplateCalibrated(pieceClassifier.isReady)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CAPTURE -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_LEARN_STARTING_BOARD -> {
                if (captureManager.isRunning) {
                    serviceScope.launch {
                        delay(POST_POPUP_CLOSE_DELAY_MS)
                        performLearnStartingBoard()
                    }
                } else {
                    Toast.makeText(this, getString(R.string.toast_capture_not_running), Toast.LENGTH_SHORT).show()
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_SCAN_NOW -> {
                if (captureManager.isRunning) {
                    serviceScope.launch {
                        delay(POST_POPUP_CLOSE_DELAY_MS)
                        performOneShotScan(triggerReason = "Manual")
                    }
                } else {
                    Toast.makeText(this, getString(R.string.toast_capture_not_running), Toast.LENGTH_SHORT).show()
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_START_CAPTURE -> {
                // MANDATORY Android 14+ ordering: enter foreground with MEDIA_PROJECTION type
                // BEFORE invoking MediaProjectionManager.getMediaProjection().
                startForegroundSafely()

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = extractResultDataIntent(intent)
                val pendingAction = intent.getStringExtra(EXTRA_PENDING_ACTION)

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.e(TAG, "Missing MediaProjection token; stopping ScreenCaptureService.")
                    if (activeInstance === this) {
                        ArcMoveStateHolder.setCaptureRunning(false)
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                val projectionManager =
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = try {
                    projectionManager.getMediaProjection(resultCode, resultData)
                } catch (e: Exception) {
                    Log.e(TAG, "getMediaProjection failed: ${e.message}")
                    null
                }

                if (projection == null) {
                    if (activeInstance === this) {
                        ArcMoveStateHolder.setCaptureRunning(false)
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                val started = captureManager.start(projection) {
                    if (activeInstance === this) {
                        ArcMoveStateHolder.setCaptureRunning(false)
                        ArcMoveStateHolder.setLatestResult(null)
                    }
                    stopSelf()
                }

                if (!started) {
                    if (activeInstance === this) {
                        ArcMoveStateHolder.setCaptureRunning(false)
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                ArcMoveStateHolder.setCaptureRunning(true)
                resetSessionTrackers()
                startMonitoringLoop()

                if (pendingAction == ACTION_LEARN_STARTING_BOARD) {
                    serviceScope.launch {
                        delay(POST_PERMISSION_DIALOG_DELAY_MS)
                        waitForFirstFrame()
                        performLearnStartingBoard()
                    }
                } else if (pendingAction == ACTION_SCAN_NOW) {
                    serviceScope.launch {
                        delay(POST_PERMISSION_DIALOG_DELAY_MS)
                        waitForFirstFrame()
                        performOneShotScan(triggerReason = "Manual")
                    }
                }

                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        mode2AutoHideJob?.cancel()
        serviceScope.cancel()
        ArcMoveStateHolder.setArrowsTemporarilyHidden(false)
        captureManager.stop()
        clockOcrReader.close()
        pieceClassifier.close()
        stockfishEngine.shutdownAsync()
        // Guard against stale service onDestroy() resetting a newly started instance's state.
        if (activeInstance === this) {
            activeInstance = null
            ArcMoveStateHolder.setCaptureRunning(false)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun resetSessionTrackers() {
        boardStateTracker.clear()
        cleanBoardDiffGate.reset()
        mode1VisibleArrowDiffGate.reset()
        mode2VisibleArrowDiffGate.reset()
        lastAnalyzedFen = null
        mode1ArrowsBaselineReady = false
        mode1ArrowsShownAtMs = 0L
        mode2ArrowsShownAtMs = 0L
        hasShownTemplateHint = false
        hasShownRejectHint = false
        hasShownBlackScreenHint = false
        consecutiveRejectedFrames = 0
        movesObservedThisSession = 0
        lastStepWasStabilizing = false
        lastAutoRelocateAttemptMs = 0L
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            var lastMode: AssistMode? = null
            var lastSide: PlayerSide? = null
            var wasEnabled = false
            var forceClassifyNextFrame = true
            var lastClockPollMs = 0L

            waitForFirstFrame()

            while (isActive && captureManager.isRunning) {
                val state = ArcMoveStateHolder.currentState
                val calibration = state.calibration
                    ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }

                if (!state.isAnalysisEnabled || calibration == null) {
                    wasEnabled = false
                    delay(IDLE_POLL_MS)
                    continue
                }

                // Reset diff gate & re-analyze trigger whenever analysis turns ON or mode/side changes.
                if (!wasEnabled || state.activeMode != lastMode || state.playerSide != lastSide) {
                    wasEnabled = true
                    lastMode = state.activeMode
                    lastSide = state.playerSide
                    cleanBoardDiffGate.reset()
                    mode1VisibleArrowDiffGate.reset()
                    mode1ArrowsBaselineReady = false
                    lastAnalyzedFen = null
                    forceClassifyNextFrame = true
                    hasShownRejectHint = false
                    consecutiveRejectedFrames = 0
                    mode2AutoHideJob?.cancel()
                    if (state.activeMode == AssistMode.ON_DEMAND_CLOCK) {
                        ArcMoveStateHolder.setLatestResult(null)
                    }
                }

                when (state.activeMode) {
                    AssistMode.EVERY_TURN, AssistMode.AUTO_MOVE -> {
                        if (state.activeMode == AssistMode.AUTO_MOVE) {
                            if (!ArcMoveAccessibilityService.isServiceConnected) {
                                showToast(getString(R.string.toast_accessibility_required))
                                ArcMoveStateHolder.setAnalysisEnabled(false)
                                delay(IDLE_POLL_MS)
                                continue
                            }

                            // Pause vision while Mode 3 is tapping/dragging (and for 450ms after)
                            // so we NEVER capture mid-gesture legal-move dots or half-moved pieces.
                            val nowMs = SystemClock.elapsedRealtime()
                            val gestureBusy = ArcMoveAccessibilityService.isExecutingGesture ||
                                (nowMs - ArcMoveAccessibilityService.lastGestureFinishedAtMs < MODE3_POST_GESTURE_SETTLE_MS)
                            if (gestureBusy) {
                                forceClassifyNextFrame = true
                                cleanBoardDiffGate.reset()
                                delay(150L)
                                continue
                            }
                        }

                        val arrowsVisible = state.latestResult != null &&
                            state.latestResult.candidates.isNotEmpty()
                        forceClassifyNextFrame = runTurnBasedStep(
                            calibration = calibration,
                            playerSide = state.playerSide,
                            activeMode = state.activeMode,
                            forceClassify = forceClassifyNextFrame
                        )
                        val stillShowingArrows = ArcMoveStateHolder.currentState.let {
                            it.latestResult != null && it.latestResult.candidates.isNotEmpty()
                        }
                        val loopDelay = when {
                            consecutiveRejectedFrames >= REJECT_IDLE_BACKOFF_THRESHOLD -> REJECT_BACKOFF_INTERVAL_MS
                            lastStepWasStabilizing -> STABILIZING_RETRY_INTERVAL_MS
                            arrowsVisible && stillShowingArrows -> ARROW_WATCH_INTERVAL_MS
                            else -> MODE1_INTERVAL_MS
                        }
                        delay(loopDelay)
                    }

                    AssistMode.ON_DEMAND_CLOCK -> {
                        val now = SystemClock.elapsedRealtime()
                        val arrowsVisible = state.latestResult != null &&
                            state.latestResult.candidates.isNotEmpty()

                        // Zero-flicker move watcher: reads raw board WITHOUT hiding arrows.
                        if (!isOneShotScanRunning &&
                            arrowsVisible &&
                            now - mode2ArrowsShownAtMs >= MODE2_MOVE_GRACE_MS
                        ) {
                            checkMode2MoveCompletionWithoutFlicker(calibration)
                        }

                        // Poll player clock ROI at 1 FPS (1000ms) when calibrated.
                        val clockRect = calibration.clockRect
                        if (!isOneShotScanRunning &&
                            clockRect != null &&
                            now - lastClockPollMs >= MODE2_CLOCK_OCR_INTERVAL_MS
                        ) {
                            lastClockPollMs = now
                            runMode2ClockCheck(
                                calibration = calibration,
                                clockRect = clockRect,
                                thresholdSeconds = state.clockThresholdSeconds
                            )
                        }

                        val stillShowingArrows = ArcMoveStateHolder.currentState.let {
                            it.latestResult != null && it.latestResult.candidates.isNotEmpty()
                        }
                        delay(if (stillShowingArrows) ARROW_WATCH_INTERVAL_MS else MODE2_LOOP_TICK_MS)
                    }
                }
            }
        }
    }

    /**
     * Zero-flicker Mode 1 step:
     * - Stage 1 (when arrows are visible): watches raw board frames WITHOUT hiding arrows.
     *   If board pixels are static, arrows stay 100% solid with zero blinking.
     *   The instant the player moves a piece, clears arrows immediately so Stage 2 reads clean frames.
     * - Stage 2 (when arrows are hidden/cleared): captures clean board frames, runs 2-frame debounce
     *   + Stockfish when turn enters [playerSide], then baselines Stage 1.
     */
    private suspend fun runTurnBasedStep(
        calibration: BoardCalibration,
        playerSide: PlayerSide,
        activeMode: AssistMode,
        forceClassify: Boolean
    ): Boolean {
        if (!pieceClassifier.isReady) {
            if (!hasShownTemplateHint) {
                hasShownTemplateHint = true
                showToast(getString(R.string.toast_learn_board_needed))
            }
            return true
        }

        val currentState = ArcMoveStateHolder.currentState
        val arrowsAreVisible = currentState.isAnalysisEnabled &&
            currentState.latestResult != null &&
            currentState.latestResult.candidates.isNotEmpty()

        // STAGE 1: Zero-flicker watch while arrows are displayed.
        if (arrowsAreVisible && !forceClassify) {
            lastStepWasStabilizing = false
            val now = SystemClock.elapsedRealtime()
            val elapsedSinceShown = now - mode1ArrowsShownAtMs
            if (!mode1ArrowsBaselineReady) {
                // Wait until ArrowOverlayView has drawn AND ScreenCaptureManager has decoded at
                // least one fresh frame AFTER arrows became visible (so baseline NEVER captures a
                // stale pre-arrow frame that would make the arrows trigger their own clear/blink).
                val freshFrameReady = captureManager.frameSequence > mode1ArrowsShownFrameSeq
                if (elapsedSinceShown < ARROW_RENDER_SETTLE_MS ||
                    (!freshFrameReady && elapsedSinceShown < ARROW_BASELINE_MAX_WAIT_MS)
                ) {
                    return false
                }
            }

            val rawCrops = captureBoardRawNoHide(calibration, includeClock = false) ?: return false
            val rawBitmap = rawCrops.boardBitmap
            if (rawBitmap == null) {
                rawCrops.recycleAll()
                return false
            }

            val boardChanged = try {
                if (!mode1ArrowsBaselineReady) {
                    mode1VisibleArrowDiffGate.setBaseline(rawBitmap)
                    mode1ArrowsBaselineReady = true
                    false
                } else {
                    mode1VisibleArrowDiffGate.hasSignificantChange(rawBitmap)
                }
            } finally {
                rawCrops.recycleAll()
            }

            if (!boardChanged) {
                // Board + arrows are completely static -> keep arrows rock-solid (zero flicker!).
                return false
            }

            // Player (or opponent) moved on the board! Clear old arrows immediately and wait for a
            // fresh post-move frame before Stage 2 classifies.
            // Keep `lastAnalyzedFen` intact so if the user is mid-tap/mid-animation and Stage 2
            // temporarily sees Unchanged, old arrows will NEVER re-flash back on screen.
            Log.d(TAG, "Mode 1 detected move while arrows visible; clearing arrows for clean scan.")
            val seqBeforeClear = captureManager.frameSequence
            mode1ArrowsBaselineReady = false
            ArcMoveStateHolder.setLatestResult(null)
            cleanBoardDiffGate.reset()
            waitForNextFrameAfter(
                previousSeq = seqBeforeClear,
                minWaitMs = MOVE_ANIMATION_SETTLE_MS,
                maxWaitMs = MOVE_ANIMATION_MAX_WAIT_MS
            )
            return true
        }

        // STAGE 2: Arrows are cleared (or forced scan) -> capture clean board & classify.
        val crops = captureBoardCleanly(calibration, includeClock = false) ?: return true
        val boardBitmap = crops.boardBitmap
        if (boardBitmap == null) {
            crops.recycleAll()
            return true
        }

        val updateResult: BoardUpdateResult
        var effectiveSide = playerSide
        try {
            val changed = cleanBoardDiffGate.hasSignificantChange(boardBitmap)
            if (!forceClassify && !changed) {
                return false
            }

            // Auto-detect orientation (WHITE vs BLACK) when a starting board appears (e.g., new online match).
            val detectedStartSide = adaptiveClassifier.detectStartingBoardOrientation(boardBitmap)
            if (detectedStartSide != null && detectedStartSide != effectiveSide) {
                effectiveSide = detectedStartSide
                prefsManager.savePlayerSide(detectedStartSide)
                ArcMoveStateHolder.setPlayerSide(detectedStartSide)
                val sideName = if (detectedStartSide == PlayerSide.WHITE) "Putih" else "Hitam"
                showToast("Orientasi papan otomatis: $sideName")
            }

            boardStateTracker.setDefaultActiveColorIfEmpty(effectiveSide)
            val matrix = pieceClassifier.classifyBoard(boardBitmap, effectiveSide)
            updateResult = boardStateTracker.onFrame(matrix)
        } finally {
            crops.recycleAll()
        }

        return when (updateResult) {
            is BoardUpdateResult.Rejected -> {
                lastStepWasStabilizing = false
                consecutiveRejectedFrames++
                Log.d(TAG, "Turn-based ($activeMode) frame rejected (#$consecutiveRejectedFrames): ${updateResult.reason}")

                // When the board shifts vertically (e.g., Bot screen -> Online match screen),
                // try auto-relocation once after 3 rejects.
                if (consecutiveRejectedFrames == AUTO_RELOCATE_REJECT_THRESHOLD) {
                    val relocated = tryAutoRelocateBoard(calibration, effectiveSide)
                    if (relocated) {
                        return true
                    }
                }

                if (consecutiveRejectedFrames >= REJECT_HINT_THRESHOLD && !hasShownRejectHint) {
                    hasShownRejectHint = true
                    showToast("Deteksi papan gagal: ${updateResult.reason}")
                }

                // If an active match was already underway (at least 1 move observed) and the board
                // suddenly becomes obscured/invalid for 4 consecutive frames (~1s, e.g., Game Over
                // modal covering the board on Chess.com / Lichess), cleanly release MediaProjection &
                // VirtualDisplay and stop Mode 3 gestures so the OS compositor stays 100% responsive.
                if (movesObservedThisSession >= 1 &&
                    consecutiveRejectedFrames >= GAME_OVER_MODAL_REJECT_THRESHOLD
                ) {
                    handleGameOverSafeStop("Pertandingan selesai — analisis dijeda otomatis.")
                    return false
                }

                // After 4 consecutive rejects before any move, stop bypassing PixelDiffGate so CPU
                // drops to ~0% until the user opens a clean chess board.
                consecutiveRejectedFrames < REJECT_IDLE_BACKOFF_THRESHOLD
            }

            is BoardUpdateResult.Stabilizing -> {
                lastStepWasStabilizing = true
                consecutiveRejectedFrames = 0
                hasShownRejectHint = false
                true
            }

            is BoardUpdateResult.Unchanged -> {
                lastStepWasStabilizing = false
                consecutiveRejectedFrames = 0
                hasShownRejectHint = false
                if (updateResult.activeColor == effectiveSide && updateResult.fen != lastAnalyzedFen) {
                    analyzeAndPublishTurnMove(updateResult.fen, calibration, effectiveSide, activeMode)
                }
                false
            }

            is BoardUpdateResult.Updated -> {
                lastStepWasStabilizing = false
                consecutiveRejectedFrames = 0
                hasShownRejectHint = false
                if (!updateResult.isStartingPosition) {
                    movesObservedThisSession++
                }
                Log.d(
                    TAG,
                    "Turn-based ($activeMode) stable FEN updated (turn=${updateResult.activeColor}, player=$effectiveSide): ${updateResult.fen}"
                )
                if (updateResult.activeColor == effectiveSide) {
                    analyzeAndPublishTurnMove(updateResult.fen, calibration, effectiveSide, activeMode)
                } else {
                    lastAnalyzedFen = null
                    mode1ArrowsBaselineReady = false
                    ArcMoveAccessibilityService.cancelPendingGestureOnly()
                    ArcMoveAccessibilityService.resetLastExecutedFen()
                    ArcMoveStateHolder.setLatestResult(null)
                }
                false
            }
        }
    }

    private suspend fun analyzeAndPublishTurnMove(
        fen: String,
        calibration: BoardCalibration,
        playerSide: PlayerSide,
        expectedMode: AssistMode
    ) {
        val moveTimeMs = ArcMoveStateHolder.currentState.speedPreset.moveTimeMs
        val analysis = stockfishEngine.analyzeFen(fen, moveTimeMs)
        val liveState = ArcMoveStateHolder.currentState
        // Always mark this FEN as analyzed (including checkmate/stalemate with 0 legal moves)
        // so Game Over positions never trigger an infinite Stockfish re-analysis loop.
        lastAnalyzedFen = fen

        if (analysis.candidates.isNotEmpty() &&
            liveState.isAnalysisEnabled &&
            liveState.activeMode == expectedMode
        ) {
            mode1ArrowsBaselineReady = false
            mode1ArrowsShownAtMs = SystemClock.elapsedRealtime()
            mode1ArrowsShownFrameSeq = captureManager.frameSequence
            ArcMoveStateHolder.setLatestResult(analysis)

            if (expectedMode == AssistMode.AUTO_MOVE && !liveState.isAutoMovePaused) {
                val rank1 = analysis.candidates.first()
                val gestureConfig = prefsManager.loadHumanizedGestureConfig()
                ArcMoveAccessibilityService.scheduleMove(
                    fen = fen,
                    uciMove = rank1.uciMove,
                    calibration = calibration,
                    playerSide = playerSide,
                    config = gestureConfig
                )
            }
        } else if (analysis.candidates.isEmpty()) {
            Log.i(TAG, "Stockfish returned no legal moves (checkmate/stalemate) for $expectedMode FEN: $fen")
            mode1ArrowsBaselineReady = false
            ArcMoveStateHolder.setLatestResult(null)
            // When Stockfish confirms 0 legal moves (checkmate/stalemate) on a live board,
            // release VirtualDisplay & stop Mode 3 cleanly before Game Over animations kick in.
            val engineErr = stockfishEngine.lastError.value.orEmpty()
            val isTerminalPosition = engineErr.contains("Tidak ada langkah legal", ignoreCase = true) ||
                engineErr.isBlank()
            if (isTerminalPosition && liveState.isAnalysisEnabled) {
                handleGameOverSafeStop("Pertandingan selesai (Skakmat/Remis) — analisis dihentikan otomatis.")
            }
        }
    }

    /**
     * Immediately stops Mode 3 gestures, clears the arrow overlay (setting it GONE), and releases
     * MediaProjection / VirtualDisplay / ImageReader when a match finishes so Chrome Game Over
     * animations & modals never contend with SurfaceFlinger or InputDispatcher.
     */
    private suspend fun handleGameOverSafeStop(toastMessage: String) {
        Log.i(TAG, "Game Over safe-stop triggered: $toastMessage")
        ArcMoveAccessibilityService.cancelAllGesturesInstant()
        mode1ArrowsBaselineReady = false
        lastAnalyzedFen = null
        ArcMoveStateHolder.setLatestResult(null)
        ArcMoveStateHolder.setAnalysisEnabled(false)
        showToast(toastMessage)
        stopSelf()
    }

    private suspend fun runMode2ClockCheck(
        calibration: BoardCalibration,
        clockRect: Rect,
        thresholdSeconds: Int
    ) {
        if (!pieceClassifier.isReady) return

        val crops = captureMutex.withLock {
            captureManager.captureCrops(
                boardRect = null,
                clockRect = clockRect,
                calibrationScreenWidth = calibration.screenWidth,
                calibrationScreenHeight = calibration.screenHeight
            )
        } ?: return

        val clockBitmap = crops.clockBitmap
        if (clockBitmap == null) {
            crops.recycleAll()
            return
        }

        val remainingSeconds = try {
            clockOcrReader.readClockSeconds(clockBitmap)
        } finally {
            crops.recycleAll()
        }

        if (remainingSeconds != null) {
            Log.d(TAG, "Mode 2 Clock OCR: ${remainingSeconds}s (threshold=${thresholdSeconds}s)")
            val now = SystemClock.elapsedRealtime()
            val cooldownElapsed = now - lastMode2ClockTriggerMs >= MODE2_AUTO_TRIGGER_COOLDOWN_MS
            val arrowsCurrentlyHidden = ArcMoveStateHolder.currentState.latestResult == null

            if (remainingSeconds <= thresholdSeconds && arrowsCurrentlyHidden && cooldownElapsed) {
                lastMode2ClockTriggerMs = now
                performOneShotScan(triggerReason = "Jam ${remainingSeconds}d")
            }
        }
    }

    /**
     * Zero-flicker Mode 2 move completion watcher: compares raw frames WITHOUT hiding arrows.
     */
    private suspend fun checkMode2MoveCompletionWithoutFlicker(calibration: BoardCalibration) {
        val crops = captureBoardRawNoHide(calibration, includeClock = false) ?: return
        val boardBitmap = crops.boardBitmap
        if (boardBitmap == null) {
            crops.recycleAll()
            return
        }

        val moved = try {
            mode2VisibleArrowDiffGate.hasSignificantChange(boardBitmap)
        } finally {
            crops.recycleAll()
        }

        if (moved) {
            Log.d(TAG, "Mode 2 board change detected after arrows shown; clearing arrows.")
            mode2AutoHideJob?.cancel()
            ArcMoveStateHolder.setLatestResult(null)
        }
    }

    /**
     * One-shot board capture + classification + Stockfish analysis for Mode 2
     * (manual "Pindai Sekarang" / bubble tap or automatic clock threshold trigger).
     */
    private suspend fun performOneShotScan(triggerReason: String) {
        if (isOneShotScanRunning) return
        isOneShotScanRunning = true
        try {
            val state = ArcMoveStateHolder.currentState
            val calibration = state.calibration
                ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }

            if (calibration == null) {
                showToast(getString(R.string.toast_calibrate_first))
                return
            }

            if (!pieceClassifier.isReady) {
                showToast(getString(R.string.toast_learn_board_needed))
                return
            }

            waitForFirstFrame()

            var stableFen: String? = null
            var stableMatrix: Array<Array<PieceType>>? = null
            var lastRejectReason: String? = null
            var activeCal: BoardCalibration = calibration
            var effectiveSide = state.playerSide

            for (attempt in 0 until 4) {
                val crops = captureBoardCleanly(activeCal, includeClock = false)
                val boardBitmap = crops?.boardBitmap
                if (crops == null || boardBitmap == null) {
                    crops?.recycleAll()
                    lastRejectReason = "Frame layar belum siap"
                    delay(120L)
                    continue
                }

                var currentMatrix: Array<Array<PieceType>>? = null
                val result = try {
                    val detectedStartSide = adaptiveClassifier.detectStartingBoardOrientation(boardBitmap)
                    if (detectedStartSide != null && detectedStartSide != effectiveSide) {
                        effectiveSide = detectedStartSide
                        prefsManager.savePlayerSide(detectedStartSide)
                        ArcMoveStateHolder.setPlayerSide(detectedStartSide)
                    }
                    boardStateTracker.setDefaultActiveColorIfEmpty(effectiveSide)
                    val matrix = pieceClassifier.classifyBoard(boardBitmap, effectiveSide)
                    currentMatrix = matrix
                    boardStateTracker.onFrame(matrix)
                } finally {
                    crops.recycleAll()
                }

                when (result) {
                    is BoardUpdateResult.Updated -> {
                        stableFen = result.fen
                        stableMatrix = currentMatrix
                        break
                    }
                    is BoardUpdateResult.Unchanged -> {
                        stableFen = result.fen
                        stableMatrix = currentMatrix
                        break
                    }
                    is BoardUpdateResult.Stabilizing -> {
                        delay(STABILIZING_RETRY_INTERVAL_MS)
                    }
                    is BoardUpdateResult.Rejected -> {
                        lastRejectReason = result.reason
                        Log.d(TAG, "One-shot scan ($triggerReason) attempt $attempt rejected: ${result.reason}")
                        // On first rejection, check if the board shifted vertically (e.g., online match layout).
                        if (attempt == 0 && tryAutoRelocateBoard(activeCal, effectiveSide)) {
                            activeCal = ArcMoveStateHolder.currentState.calibration ?: activeCal
                        } else {
                            delay(STABILIZING_RETRY_INTERVAL_MS)
                        }
                    }
                }
            }

            if (stableFen == null || stableMatrix == null) {
                val detail = lastRejectReason?.let { " ($it)" }.orEmpty()
                showToast("${getString(R.string.toast_scan_invalid_board)}$detail")
                return
            }

            // Only force activeColor to effectiveSide if doing so does not leave the opponent's king
            // illegally in check (which would crash Stockfish).
            val opponentSide = if (effectiveSide == PlayerSide.WHITE) PlayerSide.BLACK else PlayerSide.WHITE
            val opponentInCheck = BoardStateTracker.isKingAttacked(stableMatrix, opponentSide)
            val fenToAnalyze = if (opponentInCheck) {
                stableFen
            } else {
                forceFenActiveColor(stableFen, effectiveSide)
            }

            val moveTimeMs = ArcMoveStateHolder.currentState.speedPreset.moveTimeMs
            val analysis = stockfishEngine.analyzeFen(fenToAnalyze, moveTimeMs)
            if (analysis.candidates.isEmpty()) {
                showToast(stockfishEngine.lastError.value ?: getString(R.string.toast_scan_no_moves))
                return
            }

            val seqBeforeArrows = captureManager.frameSequence
            mode2ArrowsShownAtMs = SystemClock.elapsedRealtime()
            ArcMoveStateHolder.setLatestResult(analysis)
            ArcMoveStateHolder.setAnalysisEnabled(true)

            // Wait for arrows to draw AND at least one fresh decoded frame before locking baseline.
            waitForNextFrameAfter(
                previousSeq = seqBeforeArrows,
                minWaitMs = ARROW_RENDER_SETTLE_MS,
                maxWaitMs = ARROW_BASELINE_MAX_WAIT_MS
            )
            captureBoardRawNoHide(calibration, includeClock = false)?.let { baseline ->
                try {
                    baseline.boardBitmap?.let { mode2VisibleArrowDiffGate.setBaseline(it) }
                } finally {
                    baseline.recycleAll()
                }
            }
            mode2ArrowsShownAtMs = SystemClock.elapsedRealtime()

            if (ArcMoveStateHolder.currentState.activeMode == AssistMode.ON_DEMAND_CLOCK) {
                mode2AutoHideJob?.cancel()
                mode2AutoHideJob = serviceScope.launch {
                    delay(MODE2_AUTO_HIDE_TIMEOUT_MS)
                    if (ArcMoveStateHolder.currentState.activeMode == AssistMode.ON_DEMAND_CLOCK) {
                        ArcMoveStateHolder.setLatestResult(null)
                    }
                }
            }
        } finally {
            isOneShotScanRunning = false
        }
    }

    private suspend fun performLearnStartingBoard() {
        val state = ArcMoveStateHolder.currentState
        val calibration = state.calibration
            ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }

        if (calibration == null) {
            showToast(getString(R.string.toast_calibrate_first))
            return
        }

        waitForFirstFrame()

        val lumaCheck = captureMutex.withLock {
            captureManager.captureDownscaledLumaFrame(downscaleFactor = 4)
        }
        if (lumaCheck != null && BoardAutoLocator.isMostlyBlackFrame(lumaCheck)) {
            showToast("Layar game diblokir oleh FLAG_SECURE Android (frame hitam). Coba main lewat browser Chrome (chess.com/lichess.org) atau aplikasi Lichess.")
            return
        }

        val crops = captureBoardCleanly(calibration, includeClock = false)
        val boardBitmap = crops?.boardBitmap
        if (crops == null || boardBitmap == null) {
            crops?.recycleAll()
            showToast(getString(R.string.toast_learn_board_failed))
            return
        }

        val calResult = try {
            adaptiveClassifier.calibrateFromStartingBoard(boardBitmap, state.playerSide)
        } finally {
            crops.recycleAll()
        }

        if (calResult.success) {
            boardStateTracker.resetToStartingPosition()
            cleanBoardDiffGate.reset()
            mode1VisibleArrowDiffGate.reset()
            mode1ArrowsBaselineReady = false
            lastAnalyzedFen = null
            hasShownTemplateHint = false
            hasShownRejectHint = false
            consecutiveRejectedFrames = 0
            ArcMoveStateHolder.setTemplateCalibrated(true)
            showToast(calResult.message)
        } else {
            showToast(calResult.message)
        }
    }

    /**
     * Attempts to automatically locate a vertically shifted 8x8 chess board on screen
     * (common when switching from Bot mode to Online match mode on Chess.com / Lichess),
     * verifies that the located board passes full chess legality (`WK=1, BK=1`), and updates
     * [ArcMoveStateHolder] calibration in real time so both vision and arrows align seamlessly.
     */
    private suspend fun tryAutoRelocateBoard(
        currentCal: BoardCalibration,
        playerSide: PlayerSide
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoRelocateAttemptMs < AUTO_RELOCATE_COOLDOWN_MS) {
            return false
        }
        lastAutoRelocateAttemptMs = now

        val lumaFrame = captureMutex.withLock {
            captureManager.captureDownscaledLumaFrame(downscaleFactor = 4)
        } ?: return false

        if (BoardAutoLocator.isMostlyBlackFrame(lumaFrame)) {
            if (!hasShownBlackScreenHint) {
                hasShownBlackScreenHint = true
                showToast("Layar game diblokir FLAG_SECURE Android (hitam). Gunakan browser Chrome (chess.com/lichess.org) atau aplikasi Lichess.")
            }
            return false
        }

        val located = BoardAutoLocator.locateBoardVertically(
            frame = lumaFrame,
            calibratedLeftFull = currentCal.boardRect.left,
            calibratedSizeFull = currentCal.boardRect.width()
        ) ?: return false

        val deltaY = located.top - currentCal.boardRect.top
        val deltaSize = located.size - currentCal.boardRect.width()
        if (kotlin.math.abs(deltaY) < 10 && kotlin.math.abs(deltaSize) < 10) {
            return false
        }

        val shiftedBoardRect = Rect(
            located.left,
            located.top,
            located.left + located.size,
            located.top + located.size
        )
        val shiftedClockRect = currentCal.clockRect?.let { oldClock ->
            val newTop = (oldClock.top + deltaY).coerceIn(0, (lumaFrame.fullHeight - oldClock.height()).coerceAtLeast(0))
            Rect(oldClock.left, newTop, oldClock.right, newTop + oldClock.height())
        }

        val candidateCal = BoardCalibration(
            boardRect = shiftedBoardRect,
            clockRect = shiftedClockRect,
            screenWidth = lumaFrame.fullWidth,
            screenHeight = lumaFrame.fullHeight
        )

        // Verify the shifted rectangle actually classifies into a legal chess board before adopting it.
        val verifyCrops = captureBoardRawNoHide(candidateCal, includeClock = false) ?: return false
        val verifyBitmap = verifyCrops.boardBitmap
        if (verifyBitmap == null) {
            verifyCrops.recycleAll()
            return false
        }

        val isLegalBoard = try {
            val detectedSide = adaptiveClassifier.detectStartingBoardOrientation(verifyBitmap) ?: playerSide
            val matrix = pieceClassifier.classifyBoard(verifyBitmap, detectedSide)
            val probeTracker = BoardStateTracker(requiredStableFrames = 1)
            probeTracker.setDefaultActiveColorIfEmpty(detectedSide)
            val probeResult = probeTracker.onFrame(matrix)
            if (probeResult is BoardUpdateResult.Updated) {
                if (detectedSide != playerSide) {
                    prefsManager.savePlayerSide(detectedSide)
                    ArcMoveStateHolder.setPlayerSide(detectedSide)
                }
                true
            } else {
                false
            }
        } finally {
            verifyCrops.recycleAll()
        }

        if (!isLegalBoard) {
            Log.d(TAG, "Auto-relocate candidate at top=${located.top} (conf=${located.confidence}) failed legality check.")
            return false
        }

        Log.i(
            TAG,
            "Auto-relocated board for online layout: top ${currentCal.boardRect.top} -> ${located.top} (size=${located.size}, conf=${located.confidence})"
        )
        ArcMoveStateHolder.setCalibration(candidateCal)
        boardStateTracker.clear()
        cleanBoardDiffGate.reset()
        mode1VisibleArrowDiffGate.reset()
        mode1ArrowsBaselineReady = false
        lastAnalyzedFen = null
        consecutiveRejectedFrames = 0
        hasShownRejectHint = false
        showToast("Posisi papan otomatis disesuaikan dengan tata letak layar!")
        return true
    }

    private suspend fun waitForFirstFrame() {
        var waitedMs = 0L
        while (captureManager.isRunning && captureManager.frameSequence == 0L && waitedMs < FIRST_FRAME_WAIT_MAX_MS) {
            delay(25L)
            waitedMs += 25L
        }
    }

    /**
     * Waits at least [minWaitMs] and until [ScreenCaptureManager.frameSequence] advances past
     * [previousSeq] (capped at [maxWaitMs]) so subsequent reads never observe a stale pre-change
     * frame from the 200ms capture throttle buffer.
     */
    private suspend fun waitForNextFrameAfter(
        previousSeq: Long,
        minWaitMs: Long,
        maxWaitMs: Long
    ) {
        delay(minWaitMs)
        var waitedMs = minWaitMs
        while (captureManager.isRunning &&
            captureManager.frameSequence <= previousSeq &&
            waitedMs < maxWaitMs
        ) {
            delay(25L)
            waitedMs += 25L
        }
    }

    /**
     * Captures the current board crop WITHOUT hiding arrows — used for zero-flicker change watching.
     */
    private suspend fun captureBoardRawNoHide(
        calibration: BoardCalibration,
        includeClock: Boolean
    ): CapturedCrops? {
        return captureMutex.withLock {
            captureManager.captureCrops(
                boardRect = calibration.boardRect,
                clockRect = if (includeClock) calibration.clockRect else null,
                calibrationScreenWidth = calibration.screenWidth,
                calibrationScreenHeight = calibration.screenHeight
            )
        }
    }

    /**
     * Anti-Self-Occlusion capture used ONLY when classifying the board:
     * hides ArrowOverlayView if currently visible, waits for post-hide frame (~25-85ms),
     * captures the clean board crop, and ALWAYS restores visibility in `finally`.
     */
    private suspend fun captureBoardCleanly(
        calibration: BoardCalibration,
        includeClock: Boolean
    ): CapturedCrops? {
        return captureMutex.withLock {
            val state = ArcMoveStateHolder.currentState
            val arrowsWereVisible = state.isAnalysisEnabled &&
                state.latestResult != null &&
                state.latestResult.candidates.isNotEmpty()

            if (!arrowsWereVisible) {
                return@withLock captureManager.captureCrops(
                    boardRect = calibration.boardRect,
                    clockRect = if (includeClock) calibration.clockRect else null,
                    calibrationScreenWidth = calibration.screenWidth,
                    calibrationScreenHeight = calibration.screenHeight
                )
            }

            val seqBeforeHide = captureManager.frameSequence
            ArcMoveStateHolder.setArrowsTemporarilyHidden(true)
            try {
                delay(ANTI_OCCLUSION_DELAY_MS)
                var extraWait = 0L
                while (captureManager.frameSequence == seqBeforeHide && extraWait < ANTI_OCCLUSION_EXTRA_MAX_MS) {
                    delay(15L)
                    extraWait += 15L
                }
                captureManager.captureCrops(
                    boardRect = calibration.boardRect,
                    clockRect = if (includeClock) calibration.clockRect else null,
                    calibrationScreenWidth = calibration.screenWidth,
                    calibrationScreenHeight = calibration.screenHeight
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                ArcMoveStateHolder.setArrowsTemporarilyHidden(false)
            }
        }
    }

    private fun forceFenActiveColor(fen: String, side: PlayerSide): String {
        val parts = fen.split(' ').toMutableList()
        if (parts.size >= 2) {
            parts[1] = if (side == PlayerSide.WHITE) "w" else "b"
            return parts.joinToString(" ")
        }
        return fen
    }

    private suspend fun showToast(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (message == lastToastMessage && now - lastToastAtMs < TOAST_DEDUPE_MS) {
            return
        }
        lastToastMessage = message
        lastToastAtMs = now
        withContext(Dispatchers.Main.immediate) {
            Toast.makeText(this@ScreenCaptureService, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startForegroundSafely() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val openDashboardIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            10,
            openDashboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP_CAPTURE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            11,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_arcmove_logo)
            .setContentTitle(getString(R.string.notif_capture_title))
            .setContentText(getString(R.string.notif_capture_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopPendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_capture_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_capture_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    @Suppress("DEPRECATION")
    private fun extractResultDataIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "arcmove_screen_capture"
        private const val NOTIFICATION_ID = 1002

        @Volatile
        private var activeInstance: ScreenCaptureService? = null

        const val ACTION_START_CAPTURE = "com.arcmove.app.action.START_SCREEN_CAPTURE"
        const val ACTION_STOP_CAPTURE = "com.arcmove.app.action.STOP_SCREEN_CAPTURE"
        const val ACTION_LEARN_STARTING_BOARD = "com.arcmove.app.action.LEARN_STARTING_BOARD"
        const val ACTION_SCAN_NOW = "com.arcmove.app.action.SCAN_NOW"

        private const val EXTRA_RESULT_CODE = "com.arcmove.app.extra.RESULT_CODE"
        private const val EXTRA_RESULT_DATA = "com.arcmove.app.extra.RESULT_DATA"
        private const val EXTRA_PENDING_ACTION = "com.arcmove.app.extra.PENDING_ACTION"

        private const val POST_POPUP_CLOSE_DELAY_MS = 160L
        private const val POST_PERMISSION_DIALOG_DELAY_MS = 750L
        private const val FIRST_FRAME_WAIT_MAX_MS = 600L
        private const val ARROW_RENDER_SETTLE_MS = 130L
        private const val ARROW_BASELINE_MAX_WAIT_MS = 280L
        private const val MOVE_ANIMATION_SETTLE_MS = 120L
        private const val MOVE_ANIMATION_MAX_WAIT_MS = 260L
        private const val ANTI_OCCLUSION_DELAY_MS = 25L
        private const val ANTI_OCCLUSION_EXTRA_MAX_MS = 180L
        private const val ARROW_WATCH_INTERVAL_MS = 80L
        private const val STABILIZING_RETRY_INTERVAL_MS = 100L
        private const val MODE1_INTERVAL_MS = 110L
        private const val MODE2_CLOCK_OCR_INTERVAL_MS = 1000L
        private const val MODE2_LOOP_TICK_MS = 300L
        private const val MODE2_MOVE_GRACE_MS = 180L
        private const val MODE3_POST_GESTURE_SETTLE_MS = 600L
        private const val MODE2_AUTO_HIDE_TIMEOUT_MS = 6000L
        private const val MODE2_AUTO_TRIGGER_COOLDOWN_MS = 7000L
        private const val AUTO_RELOCATE_REJECT_THRESHOLD = 3
        private const val REJECT_IDLE_BACKOFF_THRESHOLD = 4
        private const val GAME_OVER_MODAL_REJECT_THRESHOLD = 4
        private const val REJECT_BACKOFF_INTERVAL_MS = 700L
        private const val AUTO_RELOCATE_COOLDOWN_MS = 5000L
        private const val REJECT_HINT_THRESHOLD = 7
        private const val TOAST_DEDUPE_MS = 3000L
        private const val IDLE_POLL_MS = 400L

        fun startWithProjection(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            pendingAction: String? = null
        ) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START_CAPTURE
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                if (pendingAction != null) {
                    putExtra(EXTRA_PENDING_ACTION, pendingAction)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }

        fun requestLearnStartingBoard(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_LEARN_STARTING_BOARD
            }
            context.startService(intent)
        }

        fun requestScanNow(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_SCAN_NOW
            }
            context.startService(intent)
        }
    }
}

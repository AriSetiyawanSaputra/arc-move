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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import com.arcmove.app.engine.FenSanityValidator
import com.arcmove.app.engine.FenValidationResult
import com.arcmove.app.engine.StockfishEngine
import com.arcmove.app.license.LicenseManager
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.BoardCalibration
import com.arcmove.app.model.OverlayStatus
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.ui.MainActivity
import com.arcmove.app.util.PrefsManager
import com.arcmove.app.vision.AdaptiveTemplateClassifier
import com.arcmove.app.vision.BoardAutoLocator
import com.arcmove.app.vision.BoardStateTracker
import com.arcmove.app.vision.BoardUpdateResult
import com.arcmove.app.vision.CalibrationGeometryResult
import com.arcmove.app.vision.CapturedCrops
import com.arcmove.app.vision.ClockOcrReader
import com.arcmove.app.vision.OnnxBoardClassifier
import com.arcmove.app.vision.PieceType
import com.arcmove.app.vision.PixelDiffGate
import com.arcmove.app.vision.ScreenCaptureManager
import com.arcmove.app.vision.StickyArrowDecision
import com.arcmove.app.vision.StickyArrowStateMachine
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
 * Android 14+ compliant Foreground Service (`mediaProjection`) hardened for **Chess.com on Firefox**:
 * - **Sticky Arrows & Strict 8x8 ROI Masking:** Arrows remain solid until a valid DIFFERENT FEN
 *   is confirmed stable across >= 2 consecutive frames, or until explicit Force Reset / Recalibrate / Stop.
 * - **FEN Sanity Validator & Smart Auto-Retry (2x):** Rejects invalid FENs and retries up to 2x
 *   (300ms delay) on mid-animation captures or `bestmove (none)`.
 * - **Mode 2 Force Reset:** Every manual scan tap immediately clears old arrows, sends `stop` to
 *   Stockfish, clears stale tracker state, and captures the live board fresh.
 * - **Hardened Auto-Calibration (3x retry):** Detects Chess.com 8x8 grids across all themes and
 *   Firefox top/bottom toolbar offsets with strict aspect-ratio (0.92..1.08) & width (>=55%) validation.
 * - **Lifecycle Resilience:** Isolated per-iteration error handling, strict `Image`/`Bitmap` cleanup,
 *   Stockfish 3.5s watchdog + auto-restart, and clear warning status on `MediaProjection.Callback.onStop()`.
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val captureMutex = Mutex()

    private lateinit var notificationManager: NotificationManager
    private var notificationLargeIcon: Bitmap? = null
    private lateinit var prefsManager: PrefsManager
    private lateinit var captureManager: ScreenCaptureManager
    private lateinit var adaptiveClassifier: AdaptiveTemplateClassifier
    private lateinit var pieceClassifier: OnnxBoardClassifier
    private lateinit var stockfishEngine: StockfishEngine
    private lateinit var clockOcrReader: ClockOcrReader

    private val boardStateTracker = BoardStateTracker()
    private val stickyArrows = StickyArrowStateMachine(requiredStableFrames = 2)
    private val cleanBoardDiffGate = PixelDiffGate(maxSquareDiffThreshold = 9.0f)
    private val visibleArrowDiffGate = PixelDiffGate(maxSquareDiffThreshold = 15.0f)
    private val prePublishDiffGate = PixelDiffGate(maxSquareDiffThreshold = 10.5f)
    private val displayedCleanSnapshotGate = PixelDiffGate(maxSquareDiffThreshold = 16.0f)

    private var monitorJob: Job? = null
    private var oneShotScanJob: Job? = null
    private var autoCalibrateJob: Job? = null

    private var hasShownTemplateHint = false
    private var hasShownBlackScreenHint = false
    private var consecutiveRejectedFrames = 0
    private var lastAutoRelocateAttemptMs = 0L
    private var lastMode1AutoLearnAttemptMs = 0L
    private var lastMode2ClockTriggerMs = 0L
    private var lastToastMessage: String? = null
    private var lastToastAtMs: Long = 0L
    private var lastStepWasStabilizing: Boolean = false

    @Volatile
    private var lastAnalyzedFen: String? = null

    @Volatile
    private var lastClearedPlacement: String? = null

    @Volatile
    private var arrowsBaselineReady: Boolean = false

    @Volatile
    private var arrowsShownAtMs: Long = 0L

    @Volatile
    private var arrowsShownFrameSeq: Long = 0L

    @Volatile
    private var isOneShotScanRunning: Boolean = false

    @Volatile
    private var isAutoCalibrating: Boolean = false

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
        if (intent?.action == ACTION_STOP_CAPTURE) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Mandatory Service Guard: reject capture startup/actions unless license is currently valid.
        if (!LicenseManager.getInstance(applicationContext).isLicenseCurrentlyAuthorized()) {
            Log.w(TAG, "ScreenCaptureService stopped by Service Guard: license unauthorized.")
            if (intent?.action == ACTION_START_CAPTURE) {
                startForegroundSafely()
            }
            if (activeInstance === this) {
                ArcMoveStateHolder.setCaptureRunning(false)
            }
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP_CAPTURE -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_AUTO_CALIBRATE -> {
                if (captureManager.isRunning) {
                    launchAutoCalibration(delayBeforeMs = POST_POPUP_CLOSE_DELAY_MS)
                } else {
                    Toast.makeText(this, getString(R.string.toast_capture_not_running), Toast.LENGTH_SHORT).show()
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_LEARN_STARTING_BOARD -> {
                if (captureManager.isRunning) {
                    serviceScope.launch {
                        try {
                            delay(POST_POPUP_CLOSE_DELAY_MS)
                            performLearnStartingBoard()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            Log.e(TAG, "Learn starting board error: ${e.message}")
                            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
                        }
                    }
                } else {
                    Toast.makeText(this, getString(R.string.toast_capture_not_running), Toast.LENGTH_SHORT).show()
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_SCAN_NOW -> {
                if (captureManager.isRunning) {
                    launchManualMode2Scan(delayBeforeMs = POST_POPUP_CLOSE_DELAY_MS)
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
                        stickyArrows.forceReset()
                        ArcMoveStateHolder.setCaptureRunning(false)
                        ArcMoveStateHolder.setLatestResult(null)
                        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.PROJECTION_STOPPED)
                        serviceScope.launch {
                            showToast(getString(R.string.toast_projection_stopped))
                        }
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
                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                resetSessionTrackers()
                startMonitoringLoop()

                when (pendingAction) {
                    ACTION_AUTO_CALIBRATE -> launchAutoCalibration(delayBeforeMs = POST_PERMISSION_DIALOG_DELAY_MS)
                    ACTION_LEARN_STARTING_BOARD -> {
                        serviceScope.launch {
                            try {
                                delay(POST_PERMISSION_DIALOG_DELAY_MS)
                                waitForFirstFrame()
                                performLearnStartingBoard()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                Log.e(TAG, "Pending learn board error: ${e.message}")
                            }
                        }
                    }
                    ACTION_SCAN_NOW -> launchManualMode2Scan(delayBeforeMs = POST_PERMISSION_DIALOG_DELAY_MS)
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
        oneShotScanJob?.cancel()
        autoCalibrateJob?.cancel()
        serviceScope.cancel()
        stickyArrows.forceReset()
        ArcMoveStateHolder.setArrowsTemporarilyHidden(false)
        captureManager.stop()
        clockOcrReader.close()
        pieceClassifier.close()
        stockfishEngine.shutdownAsync()
        notificationLargeIcon?.let { if (!it.isRecycled) it.recycle() }
        notificationLargeIcon = null
        // Guard against stale service onDestroy() resetting a newly started instance's state.
        if (activeInstance === this) {
            activeInstance = null
            ArcMoveStateHolder.setCaptureRunning(false)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun launchManualMode2Scan(delayBeforeMs: Long) {
        // Mode 2 Force Reset immediately on tap: clear old arrows & cancel previous scan.
        oneShotScanJob?.cancel()
        stickyArrows.forceReset()
        arrowsBaselineReady = false
        lastAnalyzedFen = null
        lastClearedPlacement = null
        ArcMoveStateHolder.setLatestResult(null)
        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.SCANNING)

        oneShotScanJob = serviceScope.launch {
            try {
                // Stop any ongoing Stockfish calculation immediately before new capture.
                stockfishEngine.stopCurrentSearch()
                delay(delayBeforeMs)
                performOneShotScan(triggerReason = "Manual")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Mode 2 manual scan error: ${e.message}")
                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
                showToast(getString(R.string.toast_scan_invalid_board))
            }
        }
    }

    private fun launchAutoCalibration(delayBeforeMs: Long) {
        autoCalibrateJob?.cancel()
        oneShotScanJob?.cancel()
        stickyArrows.forceReset()
        arrowsBaselineReady = false
        lastAnalyzedFen = null
        lastClearedPlacement = null
        // Clear old coordinates immediately so Firefox scroll offsets never linger.
        prefsManager.clearCalibration()
        ArcMoveStateHolder.setCalibration(null)
        ArcMoveStateHolder.setLatestResult(null)
        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.CALIBRATING)

        autoCalibrateJob = serviceScope.launch {
            try {
                stockfishEngine.stopCurrentSearch()
                delay(delayBeforeMs)
                performAutoCalibrationWithRetry()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Auto-calibration failed with exception: ${e.message}")
                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
                showToast(getString(R.string.toast_autocalibrate_failed))
            }
        }
    }

    private fun resetSessionTrackers() {
        boardStateTracker.clear()
        stickyArrows.forceReset()
        cleanBoardDiffGate.reset()
        visibleArrowDiffGate.reset()
        prePublishDiffGate.reset()
        displayedCleanSnapshotGate.reset()
        lastAnalyzedFen = null
        lastClearedPlacement = null
        arrowsBaselineReady = false
        arrowsShownAtMs = 0L
        arrowsShownFrameSeq = 0L
        hasShownTemplateHint = false
        hasShownBlackScreenHint = false
        consecutiveRejectedFrames = 0
        lastStepWasStabilizing = false
        lastAutoRelocateAttemptMs = 0L
        lastMode1AutoLearnAttemptMs = 0L
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            var lastMode: AssistMode? = null
            var lastSide: PlayerSide? = null
            var wasEnabled = false
            var forceClassifyNextFrame = true
            var lastClockPollMs = 0L
            var wasPopupOpen = false
            var popupClosedAtMs = 0L

            waitForFirstFrame()

            while (isActive && captureManager.isRunning) {
                // Isolated per-iteration exception boundary: one corrupt frame NEVER stops the loop.
                try {
                    val state = ArcMoveStateHolder.currentState
                    val calibration = state.calibration
                        ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }

                    if (isAutoCalibrating || !state.isAnalysisEnabled || calibration == null) {
                        wasEnabled = false
                        delay(IDLE_POLL_MS)
                        continue
                    }

                    // Pause board-diff & OCR watchers while the 260dp floating popup menu is open
                    // (and for 300ms after closing) so the popup never triggers false board changes.
                    val popupOpen = ArcMoveStateHolder.isPopupMenuOpen.value
                    if (popupOpen) {
                        wasPopupOpen = true
                        delay(ARROW_WATCH_INTERVAL_MS)
                        continue
                    }
                    if (wasPopupOpen) {
                        wasPopupOpen = false
                        popupClosedAtMs = SystemClock.elapsedRealtime()
                    }
                    if (popupClosedAtMs > 0L &&
                        SystemClock.elapsedRealtime() - popupClosedAtMs < POST_POPUP_CLOSE_SETTLE_MS
                    ) {
                        delay(ARROW_WATCH_INTERVAL_MS)
                        continue
                    }

                    // Reset trackers when analysis toggles ON or mode/side explicitly switches.
                    if (!wasEnabled || state.activeMode != lastMode || state.playerSide != lastSide) {
                        val switchedModeOrSide = (lastMode != null && state.activeMode != lastMode) ||
                            (lastSide != null && state.playerSide != lastSide)
                        wasEnabled = true
                        lastMode = state.activeMode
                        lastSide = state.playerSide
                        cleanBoardDiffGate.reset()
                        visibleArrowDiffGate.reset()
                        arrowsBaselineReady = false
                        lastAnalyzedFen = null
                        lastClearedPlacement = null
                        forceClassifyNextFrame = true
                        consecutiveRejectedFrames = 0
                        if (switchedModeOrSide) {
                            stickyArrows.forceReset()
                            ArcMoveStateHolder.setLatestResult(null)
                            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                        }
                    }

                    when (state.activeMode) {
                        AssistMode.EVERY_TURN -> {
                            val arrowsVisible = stickyArrows.hasActiveArrows &&
                                state.latestResult != null &&
                                state.latestResult.candidates.isNotEmpty()
                            forceClassifyNextFrame = runMode1Step(
                                calibration = calibration,
                                playerSide = state.playerSide,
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
                            val arrowsVisible = stickyArrows.hasActiveArrows &&
                                state.latestResult != null &&
                                state.latestResult.candidates.isNotEmpty()

                            // Sticky Arrows watcher in Mode 2: arrows stay solid until a valid
                            // DIFFERENT FEN is confirmed stable across >= 2 consecutive frames
                            // (NO premature auto-hide timer!).
                            if (!isOneShotScanRunning && arrowsVisible) {
                                watchStickyArrowsForConfirmedMove(
                                    calibration = calibration,
                                    playerSide = state.playerSide,
                                    isMode1 = false
                                )
                            }

                            // Optional Mode 2 clock OCR trigger at 1 FPS when clock ROI exists.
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
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.e(TAG, "Isolated monitor loop error (continuing cleanly): ${e.message}")
                    delay(ERROR_RECOVERY_DELAY_MS)
                }
            }
        }
    }

    /**
     * Waits until newly displayed (or restored) arrows have genuinely finished compositing onto
     * the VirtualDisplay (confirmed by differing from the clean P0 snapshot AND remaining static
     * across 2 consecutive raw frames), then locks [visibleArrowDiffGate].
     *
     * Eliminates blink loops caused by locking the baseline before `ArrowOverlayView` finishes
     * compositing on 60Hz devices.
     */
    private suspend fun waitUntilArrowsCompositedAndLockBaseline(
        calibration: BoardCalibration
    ): Boolean {
        val startedAtMs = SystemClock.elapsedRealtime()
        val stabilityProbe = PixelDiffGate(maxSquareDiffThreshold = 8.0f)
        var prevFrameHadArrows = false

        val alreadyElapsed = startedAtMs - arrowsShownAtMs
        val initialDelay = (ARROW_COMPOSITE_INITIAL_WAIT_MS - alreadyElapsed).coerceAtLeast(0L)
        if (initialDelay > 0L) {
            delay(initialDelay)
        }

        while (captureManager.isRunning &&
            SystemClock.elapsedRealtime() - startedAtMs < ARROW_BASELINE_MAX_WAIT_MS
        ) {
            val seqBefore = captureManager.frameSequence
            captureManager.requestFreshFrame()
            waitForFreshCaptureFrame(seqBefore, ARROW_COMPOSITE_POLL_MS)

            val rawCrops = captureBoardRawNoHide(calibration, includeClock = false) ?: continue
            val rawBitmap = rawCrops.boardBitmap
            if (rawBitmap == null) {
                rawCrops.recycleAll()
                continue
            }

            try {
                val changedVsClean = displayedCleanSnapshotGate.countChangedSquaresFromBaseline(
                    rawBitmap,
                    ARROW_VISIBLE_CONFIRM_DIFF
                )
                val arrowsVisibleNow = changedVsClean >= 1
                if (!arrowsVisibleNow) {
                    // Arrows haven't reached VirtualDisplay yet — keep waiting!
                    prevFrameHadArrows = false
                    stabilityProbe.reset()
                } else if (!prevFrameHadArrows) {
                    // First frame showing arrows -> record as probe baseline and verify 1 more frame.
                    stabilityProbe.setBaseline(rawBitmap)
                    prevFrameHadArrows = true
                } else if (!stabilityProbe.hasSignificantChange(rawBitmap)) {
                    // Arrows are visible AND stable across 2 consecutive frames -> lock baseline!
                    visibleArrowDiffGate.setBaseline(rawBitmap)
                    arrowsBaselineReady = true
                    return true
                } else {
                    // Still compositing / animating -> update probe and check next frame.
                    stabilityProbe.setBaseline(rawBitmap)
                }
            } finally {
                rawCrops.recycleAll()
            }

            delay(ARROW_COMPOSITE_POLL_MS)
        }

        // Fallback at timeout: lock current frame so watcher is never stuck uninitialized.
        captureBoardRawNoHide(calibration, includeClock = false)?.let { fallback ->
            try {
                fallback.boardBitmap?.let {
                    visibleArrowDiffGate.setBaseline(it)
                    arrowsBaselineReady = true
                }
            } finally {
                fallback.recycleAll()
            }
        }
        return arrowsBaselineReady
    }

    /**
     * Watches raw 8x8 ROI frames WITHOUT hiding arrows while board is static (zero flicker).
     * When strict 8x8 ROI pixel diff signals a possible change, confirms via clean 2-frame
     * FEN stability ([StickyArrowStateMachine]) or persistent >=2-square clean-pixel diff
     * before clearing arrows.
     *
     * Returns `true` if arrows were cleared because a valid new board position was confirmed.
     */
    private suspend fun watchStickyArrowsForConfirmedMove(
        calibration: BoardCalibration,
        playerSide: PlayerSide,
        isMode1: Boolean
    ): Boolean {
        if (!arrowsBaselineReady) {
            waitUntilArrowsCompositedAndLockBaseline(calibration)
            return false
        }

        val rawCrops = captureBoardRawNoHide(calibration, includeClock = false) ?: return false
        val rawBitmap = rawCrops.boardBitmap
        if (rawBitmap == null) {
            rawCrops.recycleAll()
            return false
        }

        val pixelChanged = try {
            // Non-mutating RGB check against locked `P0 + arrows` baseline so tap-select / drag
            // frames NEVER overwrite or corrupt the baseline before a move is confirmed!
            visibleArrowDiffGate.hasChangedFromBaseline(rawBitmap)
        } finally {
            rawCrops.recycleAll()
        }

        if (!pixelChanged) {
            return false
        }

        // Strict 8x8 ROI detected pixel activity — hide arrows ONCE and hold them hidden across
        // confirmation samples (NEVER toggle hide->show->hide->show between frames!).
        // CRITICAL: Call `requestFreshFrame()` BEFORE hiding arrows so SurfaceFlinger's immediate
        // arrow-free frame is NEVER dropped by ScreenCaptureManager's 100ms decode throttle!
        val displayedPlacementBeforeHide = FenSanityValidator.extractBoardPlacement(
            stickyArrows.activeResult?.fen
        )
        var confirmedCleared = false
        var lastConfirmedMatrix: Array<Array<PieceType>>? = null
        var sawPendingDifferent = false
        var cleanPixelMoveStreak = 0

        captureMutex.withLock {
            val seqBeforeHide = captureManager.frameSequence
            captureManager.requestFreshFrame()
            withContext(Dispatchers.Main.immediate) {
                ArcMoveStateHolder.setArrowsTemporarilyHidden(true)
            }
            try {
                // Wait for SurfaceFlinger to deliver the genuinely arrow-free frame after hide.
                waitForFreshCaptureFrame(seqBeforeHide, ANTI_OCCLUSION_EXTRA_MAX_MS)
                delay(ANTI_OCCLUSION_POST_HIDE_SETTLE_MS)

                var checkIdx = 0
                var maxSamples = STICKY_CONFIRM_MAX_SAMPLES
                while (checkIdx < maxSamples) {
                    if (checkIdx > 0) {
                        delay(STABILIZING_RETRY_INTERVAL_MS)
                        val seqBefore = captureManager.frameSequence
                        captureManager.requestFreshFrame()
                        waitForFreshCaptureFrame(seqBefore, ANTI_OCCLUSION_EXTRA_MAX_MS)
                    }

                    val cleanCrops = captureManager.captureCrops(
                        boardRect = calibration.boardRect,
                        clockRect = null,
                        calibrationScreenWidth = calibration.screenWidth,
                        calibrationScreenHeight = calibration.screenHeight
                    )
                    if (cleanCrops == null) {
                        checkIdx++
                        continue
                    }
                    val cleanBitmap = cleanCrops.boardBitmap
                    if (cleanBitmap == null) {
                        cleanCrops.recycleAll()
                        checkIdx++
                        continue
                    }

                    var currentMatrix: Array<Array<PieceType>>? = null
                    var changedSquaresVsCleanP0 = 0
                    val observedFen = try {
                        changedSquaresVsCleanP0 = displayedCleanSnapshotGate.countChangedSquaresFromBaseline(
                            cleanBitmap,
                            CLEAN_MOVE_SQUARE_DIFF_THRESHOLD
                        )
                        val matrix = pieceClassifier.classifyBoard(cleanBitmap, playerSide)
                        currentMatrix = matrix
                        val probe = BoardStateTracker(requiredStableFrames = 1)
                        probe.setDefaultActiveColorIfEmpty(playerSide)
                        when (val r = probe.onFrame(matrix)) {
                            is BoardUpdateResult.Updated -> r.fen
                            is BoardUpdateResult.Unchanged -> r.fen
                            else -> null
                        }
                    } finally {
                        cleanCrops.recycleAll()
                    }

                    // Track persistent >=2-square RGB clean-pixel board change against clean P0 snapshot
                    // (guarantees arrows clear permanently even on same-color pawn pushes like e2-e4
                    // or fast Bullet animations/premoves when observedFen == null).
                    if (changedSquaresVsCleanP0 >= MIN_CLEAN_MOVE_CHANGED_SQUARES) {
                        cleanPixelMoveStreak++
                    } else {
                        cleanPixelMoveStreak = 0
                    }

                    val decision = stickyArrows.onObservedFen(observedFen)
                    val clearedByCleanPixels = decision is StickyArrowDecision.KeepSticky &&
                        cleanPixelMoveStreak >= 2

                    when {
                        decision is StickyArrowDecision.ClearForConfirmedChange || clearedByCleanPixels -> {
                            Log.d(
                                TAG,
                                "Clearing Sticky Arrows (fenConfirmed=${decision is StickyArrowDecision.ClearForConfirmedChange}, cleanSquares=$changedSquaresVsCleanP0)."
                            )
                            lastClearedPlacement = displayedPlacementBeforeHide
                            stickyArrows.forceReset()
                            arrowsBaselineReady = false
                            visibleArrowDiffGate.reset()
                            cleanBoardDiffGate.reset()
                            displayedCleanSnapshotGate.reset()
                            // Clear latestResult synchronously on Main thread BEFORE finally releases
                            // arrowsTemporarilyHidden=false so ArrowOverlayView detaches with ZERO 1-frame flash.
                            withContext(Dispatchers.Main.immediate) {
                                ArcMoveStateHolder.setLatestResult(null)
                                if (!isMode1) {
                                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                                }
                            }
                            if (observedFen != null) {
                                lastConfirmedMatrix = currentMatrix
                            }
                            confirmedCleared = true
                            break
                        }

                        decision is StickyArrowDecision.KeepSticky -> {
                            // Only fast-exit when the clean board has ZERO significant square diffs
                            // against clean P0; if >=1 square changed (e.g. player tapped/dragging a
                            // piece), stay hidden through remaining samples so arrows NEVER flash back!
                            val observedPlacement = FenSanityValidator.extractBoardPlacement(observedFen)
                            if (observedPlacement != null &&
                                observedPlacement == displayedPlacementBeforeHide &&
                                changedSquaresVsCleanP0 == 0 &&
                                !sawPendingDifferent
                            ) {
                                break
                            }
                            sawPendingDifferent = true
                            if (checkIdx == maxSamples - 1 && maxSamples < STICKY_CONFIRM_DRAG_EXTENDED_SAMPLES) {
                                maxSamples = STICKY_CONFIRM_DRAG_EXTENDED_SAMPLES
                            }
                        }

                        decision is StickyArrowDecision.NoArrowsActive -> {
                            confirmedCleared = true
                            break
                        }
                    }
                    checkIdx++
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (!confirmedCleared) {
                    captureManager.requestFreshFrame()
                }
                withContext(Dispatchers.Main.immediate) {
                    ArcMoveStateHolder.setArrowsTemporarilyHidden(false)
                }
            }
        }

        if (confirmedCleared) {
            if (isMode1 && lastConfirmedMatrix != null) {
                val syncedMatrix = lastConfirmedMatrix!!
                val opponentSide = if (playerSide == PlayerSide.WHITE) PlayerSide.BLACK else PlayerSide.WHITE
                val hadPrevBoard = boardStateTracker.currentFen != null

                if (!hadPrevBoard) {
                    // Tracker had no prior board -> player just moved from displayed arrows, so lock to opponent's turn.
                    boardStateTracker.syncToBoard(syncedMatrix, opponentSide)
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                    return false
                }

                boardStateTracker.onFrame(syncedMatrix)
                val synced = boardStateTracker.onFrame(syncedMatrix)
                return when {
                    synced is BoardUpdateResult.Updated &&
                        synced.activeColor == playerSide &&
                        FenSanityValidator.extractBoardPlacement(synced.fen) != lastClearedPlacement -> {
                        // Genuine 2-ply opponent premove to a NEW position P2 -> clear guard & re-analyze P2!
                        lastAnalyzedFen = null
                        lastClearedPlacement = null
                        true
                    }
                    synced is BoardUpdateResult.Updated -> {
                        lastAnalyzedFen = null
                        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                        false
                    }
                    else -> {
                        // Minor piece-count noise on post-move frame: NEVER reset turn back to playerSide!
                        // Lock tracker to opponentSide so Mode 1 waits quietly for opponent's move.
                        boardStateTracker.syncToBoard(syncedMatrix, opponentSide)
                        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                        false
                    }
                }
            }
            // If cleared via clean RGB pixel diff (`lastConfirmedMatrix == null`), keep `lastAnalyzedFen`
            // and `lastClearedPlacement` intact so Mode 1 NEVER re-publishes P0 while P1 is settling!
            return false
        }

        // Board genuinely stayed on P0 (e.g., user tapped a piece and cancelled without moving).
        // Keep the ORIGINAL locked `visibleArrowDiffGate` baseline (`raw(P0 + arrows)`) intact
        // instead of overwriting it — if the user actually moved while arrows restored, the very
        // next tick still detects the diff against `raw(P0 + arrows)` and clears immediately!
        delay(ARROW_RESTORE_SETTLE_MS)
        return false
    }

    /**
     * Mode 1 (Auto-Detect) step:
     * - Stage 1 (arrows visible): Sticky Arrows watcher (only clears on confirmed >=2-frame FEN change).
     * - Stage 2 (no arrows): captures clean 8x8 ROI, runs 2-frame debounce + FEN sanity check +
     *   auto-retry 2x + Stockfish MultiPV=3 on player turn.
     */
    private suspend fun runMode1Step(
        calibration: BoardCalibration,
        playerSide: PlayerSide,
        forceClassify: Boolean
    ): Boolean {
        if (!pieceClassifier.isReady) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastMode1AutoLearnAttemptMs >= MODE1_AUTO_LEARN_COOLDOWN_MS) {
                lastMode1AutoLearnAttemptMs = now
                if (tryAutoLearnIfStartingBoard(calibration)) {
                    hasShownTemplateHint = false
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                    showToast(getString(R.string.toast_autocalibrate_and_learned))
                }
            }
            if (!pieceClassifier.isReady) {
                if (!hasShownTemplateHint) {
                    hasShownTemplateHint = true
                    ArcMoveStateHolder.setOverlayStatus(
                        OverlayStatus.BOARD_UNREADABLE,
                        getString(R.string.status_need_starting_board)
                    )
                    showToast(getString(R.string.toast_learn_board_need_start_pos))
                }
                return true
            }
        }

        val currentState = ArcMoveStateHolder.currentState
        val arrowsAreVisible = stickyArrows.hasActiveArrows &&
            currentState.isAnalysisEnabled &&
            currentState.latestResult != null &&
            currentState.latestResult.candidates.isNotEmpty()

        // STAGE 1: Sticky Arrows watch while recommendations are displayed.
        if (arrowsAreVisible && !forceClassify) {
            lastStepWasStabilizing = false
            val cleared = watchStickyArrowsForConfirmedMove(
                calibration = calibration,
                playerSide = playerSide,
                isMode1 = true
            )
            return cleared
        }

        // STAGE 2: Capture clean 8x8 board & classify.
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
                Log.d(TAG, "Mode 1 frame rejected (#$consecutiveRejectedFrames): ${updateResult.reason}")

                if (consecutiveRejectedFrames == AUTO_RELOCATE_REJECT_THRESHOLD) {
                    val relocated = tryAutoRelocateBoard(calibration, effectiveSide)
                    if (relocated) {
                        return true
                    }
                }

                if (consecutiveRejectedFrames >= REJECT_HINT_THRESHOLD) {
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
                }

                // Never kill ScreenCaptureService mid-game on transient board occlusion; back off gently.
                consecutiveRejectedFrames < REJECT_IDLE_BACKOFF_THRESHOLD
            }

            is BoardUpdateResult.Stabilizing -> {
                lastStepWasStabilizing = true
                consecutiveRejectedFrames = 0
                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.SCANNING)
                true
            }

            is BoardUpdateResult.Unchanged -> {
                lastStepWasStabilizing = false
                consecutiveRejectedFrames = 0
                val unchangedPlacement = FenSanityValidator.extractBoardPlacement(updateResult.fen)
                val wasJustCleared = unchangedPlacement != null && unchangedPlacement == lastClearedPlacement
                if (updateResult.activeColor == effectiveSide &&
                    updateResult.fen != lastAnalyzedFen &&
                    !wasJustCleared
                ) {
                    return analyzeAndPublishMode1WithRetry(updateResult.fen, calibration, effectiveSide)
                } else if (ArcMoveStateHolder.currentState.overlayStatus != OverlayStatus.READY) {
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                }
                false
            }

            is BoardUpdateResult.Updated -> {
                lastStepWasStabilizing = false
                consecutiveRejectedFrames = 0
                val updatedPlacement = FenSanityValidator.extractBoardPlacement(updateResult.fen)
                if (updatedPlacement != null && updatedPlacement != lastClearedPlacement) {
                    lastClearedPlacement = null
                }
                if (updateResult.activeColor == effectiveSide &&
                    (updatedPlacement == null || updatedPlacement != lastClearedPlacement)
                ) {
                    return analyzeAndPublishMode1WithRetry(updateResult.fen, calibration, effectiveSide)
                } else {
                    lastAnalyzedFen = null
                    arrowsBaselineReady = false
                    stickyArrows.forceReset()
                    ArcMoveStateHolder.setLatestResult(null)
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                }
                false
            }
        }
    }

    /**
     * Pre-publish freshness check (critical for 1-minute Bullet & premoves):
     * Captures the live arrow-free board right after Stockfish returns and verifies that the
     * player (or an opponent premove) did NOT already alter the board while Stockfish was searching.
     */
    private suspend fun isBoardStillMatchingAnalyzedFen(
        analyzedFen: String,
        calibration: BoardCalibration,
        playerSide: PlayerSide
    ): Boolean {
        val seqBefore = captureManager.frameSequence
        captureManager.requestFreshFrame()
        waitForFreshCaptureFrame(seqBefore, PRE_PUBLISH_FRESH_FRAME_MAX_WAIT_MS)

        val liveCrops = captureBoardRawNoHide(calibration, includeClock = false) ?: return true
        val liveBitmap = liveCrops.boardBitmap
        if (liveBitmap == null) {
            liveCrops.recycleAll()
            return true
        }
        return try {
            // Fast path: if the 8x8 RGB pixels didn't change at all during Stockfish search, board is 100% fresh.
            if (!prePublishDiffGate.hasChangedFromBaseline(liveBitmap)) {
                true
            } else {
                // Pixels changed during Stockfish search -> classify live board to verify move/premove.
                val matrix = pieceClassifier.classifyBoard(liveBitmap, playerSide)
                val probe = BoardStateTracker(requiredStableFrames = 1)
                probe.setDefaultActiveColorIfEmpty(playerSide)
                val liveFen = when (val r = probe.onFrame(matrix)) {
                    is BoardUpdateResult.Updated -> r.fen
                    is BoardUpdateResult.Unchanged -> r.fen
                    else -> null
                }
                if (liveFen == null) {
                    // Board is mid-move / mid-animation right now -> do NOT flash stale arrows!
                    false
                } else {
                    !StickyArrowStateMachine.isAnalysisStaleForLiveBoard(analyzedFen, liveFen)
                }
            }
        } finally {
            liveCrops.recycleAll()
        }
    }

    /**
     * Locks both [prePublishDiffGate] and [displayedCleanSnapshotGate] on the current arrow-free
     * board immediately before starting Stockfish.
     */
    private suspend fun anchorPrePublishBoardSnapshot(calibration: BoardCalibration) {
        prePublishDiffGate.reset()
        displayedCleanSnapshotGate.reset()
        captureBoardRawNoHide(calibration, includeClock = false)?.let { snap ->
            try {
                snap.boardBitmap?.let { bmp ->
                    prePublishDiffGate.setBaseline(bmp)
                    displayedCleanSnapshotGate.setBaseline(bmp)
                }
            } finally {
                snap.recycleAll()
            }
        }
    }

    /**
     * Validates FEN sanity and runs Stockfish with up to 2 automatic retries (300ms delay)
     * if Stockfish returns `bestmove (none)` or if the captured frame was mid-animation.
     *
     * Returns `true` if the board changed mid-search (stale result discarded -> caller should
     * immediately force-classify the fresh board on the next tick).
     */
    private suspend fun analyzeAndPublishMode1WithRetry(
        initialFen: String,
        calibration: BoardCalibration,
        playerSide: PlayerSide
    ): Boolean {
        var candidateFen = initialFen
        for (retry in 0..MAX_SMART_SCAN_RETRIES) {
            if (retry > 0) {
                delay(SMART_RETRY_DELAY_MS)
                val reReadFen = captureSingleValidatedFen(calibration, playerSide)
                if (reReadFen != null) {
                    candidateFen = reReadFen
                }
            }

            if (FenSanityValidator.validate(candidateFen, expectedTurn = playerSide) !is FenValidationResult.Valid) {
                continue
            }

            anchorPrePublishBoardSnapshot(calibration)
            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.ANALYZING)
            val moveTimeMs = ArcMoveStateHolder.currentState.speedPreset.moveTimeMs
            val analysis = stockfishEngine.analyzeFen(candidateFen, moveTimeMs)
            val liveState = ArcMoveStateHolder.currentState

            if (analysis.candidates.isNotEmpty() &&
                liveState.isAnalysisEnabled &&
                liveState.activeMode == AssistMode.EVERY_TURN
            ) {
                // Pre-publish Bullet/premove guard: discard stale arrows if board already changed!
                if (!isBoardStillMatchingAnalyzedFen(candidateFen, calibration, playerSide)) {
                    Log.d(TAG, "Discarded stale Mode 1 arrows: board already changed during Stockfish search.")
                    lastAnalyzedFen = null
                    arrowsBaselineReady = false
                    cleanBoardDiffGate.reset()
                    stickyArrows.forceReset()
                    ArcMoveStateHolder.setLatestResult(null)
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.SCANNING)
                    return true
                }

                lastAnalyzedFen = candidateFen
                arrowsBaselineReady = false
                arrowsShownAtMs = SystemClock.elapsedRealtime()
                arrowsShownFrameSeq = captureManager.frameSequence
                stickyArrows.onArrowsDisplayed(analysis)
                captureManager.requestFreshFrame()
                ArcMoveStateHolder.setLatestResult(analysis)
                return false
            }
        }

        // All retries exhausted without legal moves (e.g. checkmate/stalemate or unreadable board).
        lastAnalyzedFen = candidateFen
        arrowsBaselineReady = false
        stickyArrows.forceReset()
        ArcMoveStateHolder.setLatestResult(null)
        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
        return false
    }

    private suspend fun runMode2ClockCheck(
        calibration: BoardCalibration,
        clockRect: Rect,
        thresholdSeconds: Int
    ) {
        if (!pieceClassifier.isReady || isOneShotScanRunning) return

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

            if (remainingSeconds <= thresholdSeconds &&
                arrowsCurrentlyHidden &&
                cooldownElapsed &&
                !isOneShotScanRunning
            ) {
                lastMode2ClockTriggerMs = now
                performOneShotScan(triggerReason = "Jam ${remainingSeconds}d")
            }
        }
    }

    /**
     * Mode 2 (Manual Scan) Force Reset pipeline:
     * - Immediately clears old arrows, resets tracker history, and waits for a fresh post-clear frame.
     * - Auto-retries capture + FEN validation + Stockfish up to **2 times** (300ms delay) on invalid
     *   FEN or `bestmove (none)`.
     * - Displays **Sticky Arrows** (no premature auto-hide timer!) with baseline locked after >=2 fresh frames.
     */
    private suspend fun performOneShotScan(triggerReason: String) {
        isOneShotScanRunning = true
        try {
            val seqBeforeReset = captureManager.frameSequence
            lastAnalyzedFen = null
            boardStateTracker.clear()
            stickyArrows.forceReset()
            visibleArrowDiffGate.reset()
            arrowsBaselineReady = false
            ArcMoveStateHolder.setLatestResult(null)
            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.SCANNING)

            val state = ArcMoveStateHolder.currentState
            val resolvedCal: BoardCalibration = state.calibration
                ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }
                ?: run {
                    // Zero-Setup 1-Tap: automatically locate the board (and auto-learn if on start position).
                    val calibrated = performAutoCalibrationWithRetry(triggerScanAfterLearn = false)
                    val locatedCal = ArcMoveStateHolder.currentState.calibration
                    if (!calibrated || locatedCal == null) {
                        return
                    }
                    locatedCal
                }
            var activeCal: BoardCalibration = resolvedCal

            if (!pieceClassifier.isReady) {
                // Zero-Setup 1-Tap: if user is on the starting board, learn 12 pieces automatically.
                val learnedOnCurrent = tryAutoLearnIfStartingBoard(activeCal)
                if (!learnedOnCurrent) {
                    // Self-heal once in case saved calibration shifted due to Firefox scrolling.
                    val relocated = performAutoCalibrationWithRetry(triggerScanAfterLearn = false)
                    if (relocated) {
                        val updatedCal = ArcMoveStateHolder.currentState.calibration
                        if (updatedCal != null) {
                            activeCal = updatedCal
                        }
                    }
                }
                if (!pieceClassifier.isReady) {
                    ArcMoveStateHolder.setOverlayStatus(
                        OverlayStatus.BOARD_UNREADABLE,
                        getString(R.string.status_need_starting_board)
                    )
                    showToast(getString(R.string.toast_learn_board_need_start_pos))
                    return
                }
            }

            waitForFirstFrame()
            waitForNextFrameAfter(
                previousSeq = seqBeforeReset,
                minWaitMs = POST_POPUP_CLOSE_DELAY_MS,
                maxWaitMs = ARROW_BASELINE_MAX_WAIT_MS
            )

            var effectiveSide = state.playerSide
            var lastRejectReason: String? = null

            // Smart Auto-Retry: up to 2 automatic retries (3 total full attempts, 300ms apart)
            // if a frame is mid-animation, invalid FEN, or Stockfish returns `bestmove (none)`.
            for (retryAttempt in 0..MAX_SMART_SCAN_RETRIES) {
                if (retryAttempt > 0) {
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.SCANNING)
                    delay(SMART_RETRY_DELAY_MS)
                    boardStateTracker.clear()
                }

                var stableFen: String? = null
                var stableMatrix: Array<Array<PieceType>>? = null

                for (frameIdx in 0 until 4) {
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
                            Log.d(TAG, "Mode 2 scan ($triggerReason) attempt $retryAttempt/$frameIdx rejected: ${result.reason}")
                            if (retryAttempt == 0 && frameIdx == 0 && tryAutoRelocateBoard(activeCal, effectiveSide)) {
                                activeCal = ArcMoveStateHolder.currentState.calibration ?: activeCal
                            } else {
                                delay(STABILIZING_RETRY_INTERVAL_MS)
                            }
                        }
                    }
                }

                if (stableFen == null || stableMatrix == null) {
                    continue
                }

                val opponentSide = if (effectiveSide == PlayerSide.WHITE) PlayerSide.BLACK else PlayerSide.WHITE
                val opponentInCheck = BoardStateTracker.isKingAttacked(stableMatrix, opponentSide)
                val fenToAnalyze = if (opponentInCheck) {
                    stableFen
                } else {
                    forceFenActiveColor(stableFen, effectiveSide)
                }

                when (val sanity = FenSanityValidator.validate(fenToAnalyze)) {
                    is FenValidationResult.Invalid -> {
                        lastRejectReason = sanity.reason
                        continue
                    }
                    is FenValidationResult.Valid -> Unit
                }

                anchorPrePublishBoardSnapshot(activeCal)
                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.ANALYZING)
                val moveTimeMs = ArcMoveStateHolder.currentState.speedPreset.moveTimeMs
                val analysis = stockfishEngine.analyzeFen(fenToAnalyze, moveTimeMs)
                if (analysis.candidates.isEmpty()) {
                    lastRejectReason = stockfishEngine.lastError.value ?: getString(R.string.toast_scan_no_moves)
                    continue
                }

                // Pre-publish Bullet/premove guard: if player moved or opponent premoved while
                // Stockfish was searching, NEVER publish stale arrows onto the new board!
                if (!isBoardStillMatchingAnalyzedFen(fenToAnalyze, activeCal, effectiveSide)) {
                    Log.d(TAG, "Discarded stale Mode 2 arrows: board changed during Stockfish search.")
                    if (retryAttempt < MAX_SMART_SCAN_RETRIES) {
                        // Re-scan fresh board automatically if opponent premoved mid-search.
                        continue
                    }
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                    return
                }

                // Publish Sticky Arrows!
                val seqBeforeArrows = captureManager.frameSequence
                arrowsShownAtMs = SystemClock.elapsedRealtime()
                arrowsShownFrameSeq = seqBeforeArrows
                arrowsBaselineReady = false
                stickyArrows.onArrowsDisplayed(analysis)
                captureManager.requestFreshFrame()
                ArcMoveStateHolder.setAnalysisEnabled(true)
                ArcMoveStateHolder.setLatestResult(analysis)

                // Wait until arrows have genuinely composited onto VirtualDisplay before locking ROI baseline.
                waitUntilArrowsCompositedAndLockBaseline(activeCal)
                arrowsShownAtMs = SystemClock.elapsedRealtime()
                return
            }

            // Exhausted all 3 attempts (initial + 2 auto-retries).
            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
            val detail = lastRejectReason?.let { " ($it)" }.orEmpty()
            showToast("${getString(R.string.toast_scan_invalid_board)}$detail")
        } finally {
            isOneShotScanRunning = false
        }
    }

    /**
     * Hardened Auto-Calibration (up to 5 attempts, 320ms apart) specifically tuned for
     * Chess.com on Firefox Android (all web themes + top/bottom Firefox address bar offsets).
     * Strictly validates geometry (`0.92 <= w/h <= 1.08`, width >= 55% of screen width).
     *
     * Returns `true` if a valid board was located and saved.
     */
    private suspend fun performAutoCalibrationWithRetry(
        triggerScanAfterLearn: Boolean = true
    ): Boolean {
        isAutoCalibrating = true
        var succeeded = false
        var shouldTriggerImmediateScan = false
        var immediateScanReason = "Auto-Setup"

        try {
            waitForFirstFrame()

            for (attempt in 1..AUTO_CALIBRATE_MAX_ATTEMPTS) {
                if (attempt > 1) {
                    val seqBefore = captureManager.frameSequence
                    captureManager.requestFreshFrame()
                    waitForFreshCaptureFrame(seqBefore, 140L)
                }

                val lumaFrame = captureMutex.withLock {
                    captureManager.captureDownscaledLumaFrame(downscaleFactor = 2)
                }

                if (lumaFrame == null) {
                    delay(AUTO_CALIBRATE_RETRY_DELAY_MS)
                    continue
                }

                if (BoardAutoLocator.isMostlyBlackFrame(lumaFrame)) {
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
                    showToast(getString(R.string.toast_flag_secure_blocked))
                    return false
                }

                val located = BoardAutoLocator.autoLocateBoard(frame = lumaFrame)
                if (located != null) {
                    val geom = BoardAutoLocator.validateBoardGeometry(
                        left = located.left,
                        top = located.top,
                        width = located.size,
                        height = located.height,
                        screenWidth = lumaFrame.fullWidth,
                        screenHeight = lumaFrame.fullHeight
                    )
                    if (geom is CalibrationGeometryResult.Valid) {
                        val boardRect = Rect(
                            located.left,
                            located.top,
                            located.left + located.size,
                            located.top + located.height
                        )
                        val newCal = BoardCalibration(
                            boardRect = boardRect,
                            clockRect = null,
                            screenWidth = lumaFrame.fullWidth,
                            screenHeight = lumaFrame.fullHeight
                        )
                        prefsManager.saveCalibration(newCal)
                        ArcMoveStateHolder.setCalibration(newCal)
                        resetSessionTrackers()

                        // Automatically detect starting orientation and learn piece templates if starting board is visible.
                        val autoLearned = tryAutoLearnIfStartingBoard(newCal)
                        val currentState = ArcMoveStateHolder.currentState
                        val isMode2Active = currentState.isAnalysisEnabled &&
                            currentState.activeMode == AssistMode.ON_DEMAND_CLOCK

                        when {
                            autoLearned -> {
                                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                                showToast(getString(R.string.toast_autocalibrate_and_learned))
                                if (triggerScanAfterLearn && isMode2Active) {
                                    shouldTriggerImmediateScan = true
                                    immediateScanReason = "Auto-Setup"
                                }
                            }
                            pieceClassifier.isReady -> {
                                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
                                showToast(getString(R.string.toast_autocalibrate_recalibrated_ready, located.size))
                                if (triggerScanAfterLearn && isMode2Active) {
                                    shouldTriggerImmediateScan = true
                                    immediateScanReason = "Kalibrasi Ulang"
                                }
                            }
                            else -> {
                                ArcMoveStateHolder.setOverlayStatus(
                                    OverlayStatus.BOARD_UNREADABLE,
                                    getString(R.string.status_need_starting_board)
                                )
                                showToast(getString(R.string.toast_autocalibrate_need_start_board))
                            }
                        }
                        succeeded = true
                        break
                    }
                }

                Log.d(TAG, "Auto-calibration attempt $attempt/$AUTO_CALIBRATE_MAX_ATTEMPTS did not detect board.")
                if (attempt < AUTO_CALIBRATE_MAX_ATTEMPTS) {
                    delay(AUTO_CALIBRATE_RETRY_DELAY_MS)
                }
            }

            if (!succeeded) {
                ArcMoveStateHolder.setOverlayStatus(OverlayStatus.BOARD_UNREADABLE)
                showToast(getString(R.string.toast_autocalibrate_failed))
            }
        } finally {
            isAutoCalibrating = false
        }

        if (succeeded && shouldTriggerImmediateScan) {
            performOneShotScan(triggerReason = immediateScanReason)
        }
        return succeeded
    }

    private suspend fun tryAutoLearnIfStartingBoard(calibration: BoardCalibration): Boolean {
        val crops = captureBoardCleanly(calibration, includeClock = false) ?: return false
        val bitmap = crops.boardBitmap
        if (bitmap == null) {
            crops.recycleAll()
            return false
        }
        return try {
            val side = ArcMoveStateHolder.currentState.playerSide
            val result = adaptiveClassifier.calibrateFromStartingBoard(bitmap, side)
            if (result.success) {
                boardStateTracker.resetToStartingPosition()
                ArcMoveStateHolder.setTemplateCalibrated(true)
                true
            } else {
                // Also try the opposite orientation in case player is playing as Black on starting board.
                val flipped = if (side == PlayerSide.WHITE) PlayerSide.BLACK else PlayerSide.WHITE
                val flippedResult = adaptiveClassifier.calibrateFromStartingBoard(bitmap, flipped)
                if (flippedResult.success) {
                    prefsManager.savePlayerSide(flipped)
                    ArcMoveStateHolder.setPlayerSide(flipped)
                    boardStateTracker.resetToStartingPosition()
                    ArcMoveStateHolder.setTemplateCalibrated(true)
                    true
                } else {
                    false
                }
            }
        } finally {
            crops.recycleAll()
        }
    }

    private suspend fun performLearnStartingBoard() {
        val state = ArcMoveStateHolder.currentState
        var calibration = state.calibration
            ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }

        if (calibration == null) {
            // Auto-calibrate first if user hasn't calibrated yet (auto-learns & auto-scans if start board!).
            val calibrated = performAutoCalibrationWithRetry(triggerScanAfterLearn = true)
            if (!calibrated || ArcMoveStateHolder.currentState.isTemplateCalibrated) return
            calibration = ArcMoveStateHolder.currentState.calibration ?: return
        }

        waitForFirstFrame()

        val lumaCheck = captureMutex.withLock {
            captureManager.captureDownscaledLumaFrame(downscaleFactor = 2)
        }
        if (lumaCheck != null && BoardAutoLocator.isMostlyBlackFrame(lumaCheck)) {
            showToast(getString(R.string.toast_flag_secure_blocked))
            return
        }

        var calResult = attemptLearnStartingBoardOnCalibration(calibration, ArcMoveStateHolder.currentState.playerSide)

        // Self-healing fallback: if learning failed on saved calibration (e.g. Firefox scrolled),
        // automatically re-locate the live board and retry learning immediately.
        if (calResult == null || !calResult.success) {
            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.CALIBRATING)
            val relocated = performAutoCalibrationWithRetry(triggerScanAfterLearn = true)
            if (relocated && ArcMoveStateHolder.currentState.isTemplateCalibrated) {
                return
            }
            val refreshedCal = ArcMoveStateHolder.currentState.calibration
            if (relocated && refreshedCal != null) {
                calResult = attemptLearnStartingBoardOnCalibration(
                    refreshedCal,
                    ArcMoveStateHolder.currentState.playerSide
                )
            }
        }

        if (calResult != null && calResult.success) {
            boardStateTracker.resetToStartingPosition()
            cleanBoardDiffGate.reset()
            visibleArrowDiffGate.reset()
            stickyArrows.forceReset()
            arrowsBaselineReady = false
            lastAnalyzedFen = null
            lastClearedPlacement = null
            hasShownTemplateHint = false
            consecutiveRejectedFrames = 0
            ArcMoveStateHolder.setTemplateCalibrated(true)
            ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
            showToast(calResult.message)

            val liveState = ArcMoveStateHolder.currentState
            if (liveState.isAnalysisEnabled && liveState.activeMode == AssistMode.ON_DEMAND_CLOCK) {
                performOneShotScan(triggerReason = "Papan Awal")
            }
        } else {
            ArcMoveStateHolder.setOverlayStatus(
                OverlayStatus.BOARD_UNREADABLE,
                getString(R.string.status_need_starting_board)
            )
            showToast(calResult?.message ?: getString(R.string.toast_learn_board_need_start_pos))
        }
    }

    private suspend fun attemptLearnStartingBoardOnCalibration(
        calibration: BoardCalibration,
        preferredSide: PlayerSide
    ): com.arcmove.app.vision.TemplateCalibrationResult? {
        val crops = captureBoardCleanly(calibration, includeClock = false)
        val boardBitmap = crops?.boardBitmap
        if (crops == null || boardBitmap == null) {
            crops?.recycleAll()
            return null
        }

        return try {
            val primary = adaptiveClassifier.calibrateFromStartingBoard(boardBitmap, preferredSide)
            if (primary.success) {
                primary
            } else {
                val flipped = if (preferredSide == PlayerSide.WHITE) PlayerSide.BLACK else PlayerSide.WHITE
                val secondary = adaptiveClassifier.calibrateFromStartingBoard(boardBitmap, flipped)
                if (secondary.success) {
                    prefsManager.savePlayerSide(flipped)
                    ArcMoveStateHolder.setPlayerSide(flipped)
                    secondary
                } else {
                    primary
                }
            }
        } finally {
            crops.recycleAll()
        }
    }

    private suspend fun captureSingleValidatedFen(
        calibration: BoardCalibration,
        playerSide: PlayerSide
    ): String? {
        val crops = captureBoardCleanly(calibration, includeClock = false) ?: return null
        val bitmap = crops.boardBitmap
        if (bitmap == null) {
            crops.recycleAll()
            return null
        }
        return try {
            val matrix = pieceClassifier.classifyBoard(bitmap, playerSide)
            val probe = BoardStateTracker(requiredStableFrames = 1)
            probe.setDefaultActiveColorIfEmpty(playerSide)
            val fen = when (val r = probe.onFrame(matrix)) {
                is BoardUpdateResult.Updated -> r.fen
                is BoardUpdateResult.Unchanged -> r.fen
                else -> null
            } ?: return null
            val forced = forceFenActiveColor(fen, playerSide)
            if (FenSanityValidator.validate(forced, expectedTurn = playerSide) is FenValidationResult.Valid) {
                forced
            } else {
                null
            }
        } finally {
            crops.recycleAll()
        }
    }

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
            captureManager.captureDownscaledLumaFrame(downscaleFactor = 2)
        } ?: return false

        if (BoardAutoLocator.isMostlyBlackFrame(lumaFrame)) {
            if (!hasShownBlackScreenHint) {
                hasShownBlackScreenHint = true
                showToast(getString(R.string.toast_flag_secure_blocked))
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
            located.top + located.height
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
            return false
        }

        Log.i(TAG, "Auto-relocated board for Firefox layout: top ${currentCal.boardRect.top} -> ${located.top}")
        prefsManager.saveCalibration(candidateCal)
        ArcMoveStateHolder.setCalibration(candidateCal)
        resetSessionTrackers()
        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.READY)
        showToast("Posisi papan otomatis disesuaikan dengan tata letak Firefox!")
        return true
    }

    private suspend fun waitForFirstFrame() {
        var waitedMs = 0L
        while (captureManager.isRunning && captureManager.frameSequence == 0L && waitedMs < FIRST_FRAME_WAIT_MAX_MS) {
            delay(25L)
            waitedMs += 25L
        }
    }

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

    private suspend fun waitForFreshCaptureFrame(
        previousSeq: Long,
        maxWaitMs: Long
    ) {
        var waitedMs = 0L
        while (captureManager.isRunning &&
            captureManager.frameSequence <= previousSeq &&
            waitedMs < maxWaitMs
        ) {
            delay(15L)
            waitedMs += 15L
        }
    }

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
            captureManager.requestFreshFrame()
            withContext(Dispatchers.Main.immediate) {
                ArcMoveStateHolder.setArrowsTemporarilyHidden(true)
            }
            try {
                // Wait for SurfaceFlinger to deliver the arrow-free frame (never dropped by 100ms throttle).
                waitForFreshCaptureFrame(seqBeforeHide, ANTI_OCCLUSION_EXTRA_MAX_MS)
                delay(ANTI_OCCLUSION_POST_HIDE_SETTLE_MS)
                captureManager.captureCrops(
                    boardRect = calibration.boardRect,
                    clockRect = if (includeClock) calibration.clockRect else null,
                    calibrationScreenWidth = calibration.screenWidth,
                    calibrationScreenHeight = calibration.screenHeight
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                captureManager.requestFreshFrame()
                withContext(Dispatchers.Main.immediate) {
                    ArcMoveStateHolder.setArrowsTemporarilyHidden(false)
                }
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

        val largeIcon = notificationLargeIcon ?: BitmapFactory.decodeResource(
            resources,
            R.drawable.ic_arcmove_logo,
            BitmapFactory.Options().apply { inSampleSize = 4 }
        )?.also { notificationLargeIcon = it }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_arcmove_notif)
            .setLargeIcon(largeIcon)
            .setColor(ContextCompat.getColor(this, R.color.arc_blue_primary))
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
        const val ACTION_AUTO_CALIBRATE = "com.arcmove.app.action.AUTO_CALIBRATE_BOARD"
        const val ACTION_LEARN_STARTING_BOARD = "com.arcmove.app.action.LEARN_STARTING_BOARD"
        const val ACTION_SCAN_NOW = "com.arcmove.app.action.SCAN_NOW"

        private const val EXTRA_RESULT_CODE = "com.arcmove.app.extra.RESULT_CODE"
        private const val EXTRA_RESULT_DATA = "com.arcmove.app.extra.RESULT_DATA"
        private const val EXTRA_PENDING_ACTION = "com.arcmove.app.extra.PENDING_ACTION"

        private const val POST_POPUP_CLOSE_DELAY_MS = 180L
        private const val POST_POPUP_CLOSE_SETTLE_MS = 300L
        private const val POST_PERMISSION_DIALOG_DELAY_MS = 950L
        private const val FIRST_FRAME_WAIT_MAX_MS = 600L
        private const val ARROW_COMPOSITE_INITIAL_WAIT_MS = 70L
        private const val ARROW_COMPOSITE_POLL_MS = 35L
        private const val ARROW_VISIBLE_CONFIRM_DIFF = 12.0f
        private const val ARROW_BASELINE_MAX_WAIT_MS = 400L
        private const val ARROW_RESTORE_SETTLE_MS = 130L
        private const val PRE_PUBLISH_FRESH_FRAME_MAX_WAIT_MS = 110L
        private const val CLEAN_MOVE_SQUARE_DIFF_THRESHOLD = 16.0f
        private const val MIN_CLEAN_MOVE_CHANGED_SQUARES = 2
        private const val ANTI_OCCLUSION_POST_HIDE_SETTLE_MS = 55L
        private const val ANTI_OCCLUSION_EXTRA_MAX_MS = 180L
        private const val ARROW_WATCH_INTERVAL_MS = 75L
        private const val STABILIZING_RETRY_INTERVAL_MS = 95L
        private const val MODE1_INTERVAL_MS = 100L
        private const val MODE2_CLOCK_OCR_INTERVAL_MS = 1000L
        private const val MODE2_LOOP_TICK_MS = 250L
        private const val MODE2_AUTO_TRIGGER_COOLDOWN_MS = 7000L
        private const val MAX_SMART_SCAN_RETRIES = 2
        private const val SMART_RETRY_DELAY_MS = 250L
        private const val STICKY_CONFIRM_MAX_SAMPLES = 4
        private const val STICKY_CONFIRM_DRAG_EXTENDED_SAMPLES = 6
        private const val AUTO_CALIBRATE_MAX_ATTEMPTS = 5
        private const val AUTO_CALIBRATE_RETRY_DELAY_MS = 320L
        private const val MODE1_AUTO_LEARN_COOLDOWN_MS = 1500L
        private const val AUTO_RELOCATE_REJECT_THRESHOLD = 3
        private const val REJECT_IDLE_BACKOFF_THRESHOLD = 4
        private const val REJECT_BACKOFF_INTERVAL_MS = 700L
        private const val AUTO_RELOCATE_COOLDOWN_MS = 5000L
        private const val REJECT_HINT_THRESHOLD = 6
        private const val ERROR_RECOVERY_DELAY_MS = 300L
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

        fun requestAutoCalibrate(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_AUTO_CALIBRATE
            }
            context.startService(intent)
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

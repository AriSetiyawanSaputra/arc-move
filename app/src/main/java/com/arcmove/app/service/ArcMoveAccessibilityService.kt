package com.arcmove.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.arcmove.app.R
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.BoardCalibration
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.util.BoardBounds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * AccessibilityService powering Mode 3 Auto-Move gesture execution with:
 * - Zero-IPC Package Guard driven solely by `TYPE_WINDOW_STATE_CHANGED` (`canRetrieveWindowContent=false`)
 *   so Chrome/WebView NEVER enables heavy Blink Accessibility Tree serialization
 * - Instant Kill Switch (< 50ms coroutine cancellation)
 * - Bounded `dispatchGesture` watchdog timeout (never hangs InputDispatcher or `isExecutingGesture`)
 * - Humanized thinking delay + ±15% square jitter + Tap-to-Tap / Smooth Drag
 * - Safe auto-pause on 5-character pawn promotion moves
 * - Deduplication via `lastExecutedFen` with stale-move recovery if browser drops a tap
 */
class ArcMoveAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jobLock = Any()

    private var activeGestureJob: Job? = null

    @Volatile
    private var lastExecutedFen: String? = null

    @Volatile
    private var lastExecutedAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "ArcMoveAccessibilityService connected (fg=$currentForegroundPackage).")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (isIgnoredSystemPackage(pkg)) {
            return
        }

        val prevPkg = currentForegroundPackage
        currentForegroundPackage = pkg

        // Package Guard: if Mode 3 is actively running and user leaves the locked chess app,
        // immediately cancel pending gestures and shut off Mode 3.
        val state = ArcMoveStateHolder.currentState
        val lockedTarget = targetChessPackageName
        val mode3Running = state.isAnalysisEnabled &&
            state.activeMode == AssistMode.AUTO_MOVE &&
            !state.isAutoMovePaused

        if (mode3Running && lockedTarget != null && pkg != lockedTarget && pkg != prevPkg) {
            Log.w(TAG, "Package Guard tripped: left $lockedTarget for $pkg. Disabling Mode 3.")
            tripPackageGuard()
        }
    }

    override fun onInterrupt() {
        cancelAllGesturesInternal()
    }

    override fun onDestroy() {
        cancelAllGesturesInternal()
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        targetChessPackageName = null
        super.onDestroy()
    }

    private fun scheduleMoveInternal(
        fen: String,
        uciMove: String,
        calibration: BoardCalibration,
        playerSide: PlayerSide,
        config: HumanizedGestureConfig
    ) {
        val now = SystemClock.elapsedRealtime()
        val isJobRunning = synchronized(jobLock) { activeGestureJob?.isActive == true }
        if (isJobRunning) {
            return
        }
        // Enforce minimum gap between sequential gesture dispatches to keep InputDispatcher clean.
        if (now - lastGestureFinishedAtMs < MIN_INTER_GESTURE_COOLDOWN_MS) {
            return
        }
        // Prevent double-executing the same FEN while still allowing a recovery retry if a browser
        // dropped a tap and the board remained unchanged for > 4.5s.
        if (fen == lastExecutedFen && now - lastExecutedAtMs < SAME_FEN_COOLDOWN_MS) {
            return
        }

        val state = ArcMoveStateHolder.currentState
        if (!state.isAnalysisEnabled || state.activeMode != AssistMode.AUTO_MOVE || state.isAutoMovePaused) {
            return
        }

        val bounds = BoardBounds(
            left = calibration.boardRect.left.toFloat(),
            top = calibration.boardRect.top.toFloat(),
            right = calibration.boardRect.right.toFloat(),
            bottom = calibration.boardRect.bottom.toFloat()
        )
        val plan = HumanizedGesturePlanner.planMove(
            uciMove = uciMove,
            boardBounds = bounds,
            playerSide = playerSide,
            config = config
        )

        when (plan) {
            is PlannedGesture.InvalidMove -> {
                Log.w(TAG, "Skipping invalid Mode 3 move: ${plan.reason}")
                return
            }

            is PlannedGesture.PromotionAutoPause -> {
                lastExecutedFen = fen
                lastExecutedAtMs = now
                cancelAllGesturesInternal()
                ArcMoveStateHolder.setAutoMovePaused(true)
                showToast(getString(R.string.toast_promotion_auto_pause))
                return
            }

            is PlannedGesture.TapToTap, is PlannedGesture.SmoothDrag -> {
                val livePkg = currentForegroundPackage
                if (targetChessPackageName == null && livePkg != null && !isIgnoredSystemPackage(livePkg)) {
                    targetChessPackageName = livePkg
                    Log.i(TAG, "Mode 3 Package Guard locked on chess board to: $livePkg")
                }

                if (!verifyPackageGuard()) {
                    Log.w(TAG, "Package Guard blocked Mode 3 schedule (live=$livePkg, target=$targetChessPackageName)")
                    tripPackageGuard()
                    return
                }

                synchronized(jobLock) {
                    activeGestureJob?.cancel()
                    activeGestureJob = serviceScope.launch {
                        executePlannedGesture(fen, plan)
                    }
                }
            }
        }
    }

    private suspend fun executePlannedGesture(fen: String, plan: PlannedGesture) {
        try {
            val thinkDelay = when (plan) {
                is PlannedGesture.TapToTap -> plan.thinkDelayMs
                is PlannedGesture.SmoothDrag -> plan.thinkDelayMs
                else -> return
            }

            delay(thinkDelay)

            if (!canStillDispatch()) {
                return
            }
            if (!verifyPackageGuard()) {
                tripPackageGuard()
                return
            }

            lastExecutedFen = fen
            lastExecutedAtMs = SystemClock.elapsedRealtime()
            isExecutingGesture = true

            try {
                when (plan) {
                    is PlannedGesture.TapToTap -> {
                        val tap1 = HumanizedGestureExecutor.buildSingleTap(plan.fromPoint, plan.tap1DurationMs)
                        val ok1 = dispatchGestureSuspend(tap1)
                        if (!ok1) return

                        delay(plan.interTapGapMs)

                        if (!canStillDispatch()) return
                        if (!verifyPackageGuard()) {
                            tripPackageGuard()
                            return
                        }

                        val tap2 = HumanizedGestureExecutor.buildSingleTap(plan.toPoint, plan.tap2DurationMs)
                        dispatchGestureSuspend(tap2)
                    }

                    is PlannedGesture.SmoothDrag -> {
                        val drag = HumanizedGestureExecutor.buildSmoothDrag(plan)
                        dispatchGestureSuspend(drag)
                    }

                    else -> Unit
                }
            } finally {
                isExecutingGesture = false
                lastGestureFinishedAtMs = SystemClock.elapsedRealtime()
                // Clear arrows immediately after move execution so the next clean scan sees an
                // unobstructed board once the piece animation finishes.
                if (ArcMoveStateHolder.currentState.activeMode == AssistMode.AUTO_MOVE &&
                    !ArcMoveStateHolder.currentState.isAutoMovePaused
                ) {
                    ArcMoveStateHolder.setLatestResult(null)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Mode 3 gesture dispatch error: ${e.message}")
        }
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        val result = withTimeoutOrNull(GESTURE_CALLBACK_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine { cont ->
                    val dispatched = try {
                        dispatchGesture(
                            gesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gestureDescription: GestureDescription?) {
                                    if (cont.isActive) cont.resume(true)
                                }

                                override fun onCancelled(gestureDescription: GestureDescription?) {
                                    if (cont.isActive) cont.resume(false)
                                }
                            },
                            null
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "dispatchGesture threw: ${e.message}")
                        false
                    }

                    if (!dispatched && cont.isActive) {
                        cont.resume(false)
                    }
                }
            }
        }
        if (result == null) {
            Log.w(TAG, "dispatchGesture callback timed out after ${GESTURE_CALLBACK_TIMEOUT_MS}ms; releasing lock.")
            return false
        }
        return result
    }

    private fun canStillDispatch(): Boolean {
        val state = ArcMoveStateHolder.currentState
        return state.isAnalysisEnabled &&
            state.activeMode == AssistMode.AUTO_MOVE &&
            !state.isAutoMovePaused
    }

    private fun verifyPackageGuard(): Boolean {
        val current = currentForegroundPackage
        val target = targetChessPackageName
        if (current == null || isIgnoredSystemPackage(current)) return false
        if (target == null) return false
        return current == target
    }

    private fun tripPackageGuard() {
        cancelAllGesturesInternal()
        targetChessPackageName = null
        ArcMoveStateHolder.triggerAutoMoveKillSwitch()
        ScreenCaptureService.stop(this)
        showToast(getString(R.string.toast_package_guard_stopped))
    }

    private fun cancelAllGesturesInternal() {
        synchronized(jobLock) {
            activeGestureJob?.cancel()
            activeGestureJob = null
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAG = "ArcMoveAccessibility"
        private const val SAME_FEN_COOLDOWN_MS = 4500L
        private const val MIN_INTER_GESTURE_COOLDOWN_MS = 350L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 1500L

        private val IGNORED_PACKAGES = setOf(
            "android",
            "com.arcmove.app",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.coloros.safecenter"
        )

        private fun isIgnoredSystemPackage(pkg: String): Boolean {
            if (pkg in IGNORED_PACKAGES) return true
            val lower = pkg.lowercase()
            return lower.contains("inputmethod") ||
                lower.contains("keyboard") ||
                lower.contains("permissioncontroller")
        }

        @Volatile
        private var instance: ArcMoveAccessibilityService? = null

        @Volatile
        var currentForegroundPackage: String? = null
            private set

        @Volatile
        var targetChessPackageName: String? = null
            private set

        @Volatile
        var isExecutingGesture: Boolean = false
            private set

        @Volatile
        var lastGestureFinishedAtMs: Long = 0L
            private set

        val isServiceConnected: Boolean
            get() = instance != null

        fun lockTargetPackageIfUnset() {
            val fg = currentForegroundPackage
            if (targetChessPackageName == null && fg != null && !isIgnoredSystemPackage(fg)) {
                targetChessPackageName = fg
                Log.i(TAG, "Mode 3 Package Guard locked to: $fg")
            }
        }

        fun clearTargetPackage() {
            targetChessPackageName = null
        }

        /**
         * Cancels any queued (not yet executed) gesture without unlocking [targetChessPackageName].
         */
        fun cancelPendingGestureOnly() {
            instance?.cancelAllGesturesInternal()
        }

        fun resetLastExecutedFen() {
            instance?.let {
                it.lastExecutedFen = null
                it.lastExecutedAtMs = 0L
            }
        }

        /**
         * Instant Kill Switch (< 50ms): immediately cancels all queued Mode 3 gesture coroutines
         * and unlocks the target package.
         */
        fun cancelAllGesturesInstant() {
            isExecutingGesture = false
            instance?.cancelAllGesturesInternal()
            targetChessPackageName = null
        }

        fun scheduleMove(
            fen: String,
            uciMove: String,
            calibration: BoardCalibration,
            playerSide: PlayerSide,
            config: HumanizedGestureConfig
        ): Boolean {
            val svc = instance ?: return false
            svc.scheduleMoveInternal(fen, uciMove, calibration, playerSide, config)
            return true
        }
    }
}

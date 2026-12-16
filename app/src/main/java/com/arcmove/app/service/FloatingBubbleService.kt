package com.arcmove.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.arcmove.app.R
import com.arcmove.app.engine.WinProbabilityCalculator
import com.arcmove.app.license.LicenseManager
import com.arcmove.app.model.AnalysisSpeedPreset
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.ArcMoveUiState
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.MoveCandidate
import com.arcmove.app.model.OverlayStatus
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.overlay.ArrowOverlayView
import com.arcmove.app.overlay.BubbleViewController
import com.arcmove.app.ui.MainActivity
import com.arcmove.app.ui.ScreenCapturePermissionActivity
import com.arcmove.app.util.PrefsManager
import com.arcmove.app.vision.AdaptiveTemplateClassifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android 14+ compliant Foreground Service (`specialUse`) hosting:
 * - Touch-through `ArrowOverlayView` (lazy-attached, `alpha <= 0.8f`, `LAYER_TYPE_SOFTWARE`)
 * - Floating 56dp bubble + concise status pill & Mode 1/Mode 2 quick menu via `BubbleViewController`
 */
class FloatingBubbleService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private lateinit var prefsManager: PrefsManager

    private var arrowOverlayView: ArrowOverlayView? = null
    private var isArrowOverlayAdded: Boolean = false
    private var bubbleController: BubbleViewController? = null
    private var notificationManager: NotificationManager? = null
    private var notificationLargeIcon: Bitmap? = null
    private var lastNotificationContentText: String? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefsManager = PrefsManager(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        startForegroundSafely(ArcMoveStateHolder.currentState)

        // Mandatory Service Guard: never attach overlay without a currently authorized license.
        if (!LicenseManager.getInstance(applicationContext).isLicenseCurrentlyAuthorized()) {
            Log.w(TAG, "Overlay blocked: license is not authorized.")
            stopSelf()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.toast_overlay_required), Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }

        if (ArcMoveStateHolder.currentState.calibration == null) {
            prefsManager.loadCalibration()?.let { saved ->
                ArcMoveStateHolder.setCalibration(saved)
            }
        }
        ArcMoveStateHolder.setPlayerSide(prefsManager.loadPlayerSide())
        ArcMoveStateHolder.setSpeedPreset(prefsManager.loadSpeedPreset())
        ArcMoveStateHolder.setClockThresholdSeconds(prefsManager.loadClockThresholdSeconds())
        if (!ArcMoveStateHolder.currentState.isTemplateCalibrated) {
            ArcMoveStateHolder.setTemplateCalibrated(
                AdaptiveTemplateClassifier(applicationContext).isReady
            )
        }

        val controller = BubbleViewController(
            context = this,
            callbacks = object : BubbleViewController.Callbacks {
                override fun onToggleAnalysis(enabled: Boolean) {
                    if (enabled) {
                        val cal = ArcMoveStateHolder.currentState.calibration
                            ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }
                        if (cal == null) {
                            // No manual fallback: launch hardened 3x Auto-Calibration directly.
                            ArcMoveStateHolder.setAnalysisEnabled(true)
                            launchAutoCalibrateFlow()
                            return
                        }

                        ArcMoveStateHolder.setAnalysisEnabled(true)
                        val isMode2 = ArcMoveStateHolder.currentState.activeMode == AssistMode.ON_DEMAND_CLOCK
                        if (!ArcMoveStateHolder.currentState.isCaptureRunning) {
                            ScreenCapturePermissionActivity.launch(
                                this@FloatingBubbleService,
                                pendingAction = if (isMode2) ScreenCaptureService.ACTION_SCAN_NOW else null
                            )
                        } else if (isMode2) {
                            ScreenCaptureService.requestScanNow(this@FloatingBubbleService)
                        }
                    } else {
                        ArcMoveStateHolder.setAnalysisEnabled(false)
                        ArcMoveStateHolder.setLatestResult(null)
                        if (ArcMoveStateHolder.currentState.isCaptureRunning) {
                            ScreenCaptureService.stop(this@FloatingBubbleService)
                        }
                    }
                }

                override fun onSelectPlayerSide(side: PlayerSide) {
                    prefsManager.savePlayerSide(side)
                    ArcMoveStateHolder.setPlayerSide(side)
                }

                override fun onSelectSpeedPreset(preset: AnalysisSpeedPreset) {
                    prefsManager.saveSpeedPreset(preset)
                    ArcMoveStateHolder.setSpeedPreset(preset)
                }

                override fun onSelectAssistMode(mode: AssistMode) {
                    val prev = ArcMoveStateHolder.currentState.activeMode
                    ArcMoveStateHolder.setActiveMode(mode)
                    if (prev != mode || !prefsManager.hasSeenModeGuide(mode)) {
                        prefsManager.markModeGuideSeen(mode)
                        val tip = when (mode) {
                            AssistMode.EVERY_TURN ->
                                "Mode 1 (Auto-Detect): Jangan scroll halaman Firefox saat bermain & tunggu animasi bidak berhenti."
                            AssistMode.ON_DEMAND_CLOCK ->
                                "Mode 2 (Manual Scan): Ketuk gelembung kapan saja untuk pindai ulang papan aktual (tahan = menu)."
                        }
                        Toast.makeText(this@FloatingBubbleService, tip, Toast.LENGTH_LONG).show()
                    }
                }

                override fun onRecalibrateAutoClicked() {
                    launchAutoCalibrateFlow()
                }

                override fun onLearnStartingBoardClicked() {
                    if (ArcMoveStateHolder.currentState.isCaptureRunning) {
                        ScreenCaptureService.requestLearnStartingBoard(this@FloatingBubbleService)
                    } else {
                        ScreenCapturePermissionActivity.launch(
                            this@FloatingBubbleService,
                            pendingAction = ScreenCaptureService.ACTION_LEARN_STARTING_BOARD
                        )
                    }
                }

                override fun onScanNowClicked() {
                    val cal = ArcMoveStateHolder.currentState.calibration
                        ?: prefsManager.loadCalibration()?.also { ArcMoveStateHolder.setCalibration(it) }
                    if (cal == null) {
                        ArcMoveStateHolder.setAnalysisEnabled(true)
                        launchAutoCalibrateFlow()
                        return
                    }

                    // Mode 2 Force Reset immediately before triggering scan.
                    ArcMoveStateHolder.setLatestResult(null)
                    ArcMoveStateHolder.setOverlayStatus(OverlayStatus.SCANNING)

                    if (ArcMoveStateHolder.currentState.isCaptureRunning) {
                        ScreenCaptureService.requestScanNow(this@FloatingBubbleService)
                    } else {
                        ArcMoveStateHolder.setAnalysisEnabled(true)
                        ScreenCapturePermissionActivity.launch(
                            this@FloatingBubbleService,
                            pendingAction = ScreenCaptureService.ACTION_SCAN_NOW
                        )
                    }
                }

                override fun onModeGuideClicked() {
                    val intent = Intent(this@FloatingBubbleService, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(MainActivity.EXTRA_OPEN_MODE_GUIDE, true)
                    }
                    startActivity(intent)
                }

                override fun onRestartProjectionClicked() {
                    ArcMoveStateHolder.setAnalysisEnabled(true)
                    ScreenCapturePermissionActivity.launch(this@FloatingBubbleService)
                }

                override fun onCloseArcMoveClicked() {
                    stopSelf()
                }
            }
        )

        if (!controller.attach()) {
            detachArrowOverlay()
            stopSelf()
            return
        }

        bubbleController = controller
        ArcMoveStateHolder.setServiceRunning(true)

        serviceScope.launch(Dispatchers.Main.immediate) {
            ArcMoveStateHolder.uiState.collect { state ->
                bubbleController?.renderState(state)
                renderArrowsForState(state)
                updateNotification(state)
            }
        }

        serviceScope.launch(Dispatchers.Main.immediate) {
            ArcMoveStateHolder.arrowsTemporarilyHidden.collect { hidden ->
                arrowOverlayView?.setTemporarilyHidden(hidden)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!LicenseManager.getInstance(applicationContext).isLicenseCurrentlyAuthorized()) {
            Log.w(TAG, "FloatingBubbleService stopped by Service Guard: license unauthorized.")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        bubbleController?.onConfigurationChanged()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        if (ArcMoveStateHolder.currentState.isCaptureRunning) {
            ScreenCaptureService.stop(this)
        }
        detachArrowOverlay()
        bubbleController?.detach()
        bubbleController = null
        notificationLargeIcon?.let { if (!it.isRecycled) it.recycle() }
        notificationLargeIcon = null
        ArcMoveStateHolder.setServiceRunning(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun launchAutoCalibrateFlow() {
        ArcMoveStateHolder.setLatestResult(null)
        ArcMoveStateHolder.setOverlayStatus(OverlayStatus.CALIBRATING)
        if (ArcMoveStateHolder.currentState.isCaptureRunning) {
            ScreenCaptureService.requestAutoCalibrate(this)
        } else {
            ScreenCapturePermissionActivity.launch(
                this,
                pendingAction = ScreenCaptureService.ACTION_AUTO_CALIBRATE
            )
        }
    }

    private fun renderArrowsForState(state: ArcMoveUiState) {
        val calibration = state.calibration
        val candidates = state.latestResult?.candidates.orEmpty()
        val shouldShow = state.isAnalysisEnabled && calibration != null && candidates.isNotEmpty()

        if (shouldShow) {
            val overlay = ensureArrowOverlayAttached() ?: return
            overlay.updateData(
                calibration = calibration,
                playerSide = state.playerSide,
                candidates = candidates
            )
            overlay.setTemporarilyHidden(ArcMoveStateHolder.arrowsTemporarilyHidden.value)
        } else {
            arrowOverlayView?.clearArrows()
            detachArrowOverlay()
        }
    }

    private fun ensureArrowOverlayAttached(): ArrowOverlayView? {
        val existing = arrowOverlayView
        if (existing != null && isArrowOverlayAdded) {
            return existing
        }
        if (!Settings.canDrawOverlays(this)) return null
        val target = ArrowOverlayView(this)
        return if (safeAddOverlayView(target, ArrowOverlayView.createLayoutParams(this))) {
            arrowOverlayView = target
            isArrowOverlayAdded = true
            target
        } else {
            null
        }
    }

    private fun detachArrowOverlay() {
        arrowOverlayView?.let { safeRemoveOverlayView(it) }
        arrowOverlayView = null
        isArrowOverlayAdded = false
    }

    private fun safeAddOverlayView(view: View, params: WindowManager.LayoutParams): Boolean {
        if (view.isAttachedToWindow) return true
        return try {
            windowManager.addView(view, params)
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "BadTokenException adding overlay: ${e.message}")
            false
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "IllegalArgumentException adding overlay: ${e.message}")
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Overlay view already added: ${e.message}")
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "Overlay permission revoked: ${e.message}")
            false
        }
    }

    private fun safeRemoveOverlayView(view: View) {
        if (!view.isAttachedToWindow) return
        try {
            windowManager.removeView(view)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Overlay view already detached: ${e.message}")
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "BadToken removing overlay view: ${e.message}")
        }
    }

    private fun startForegroundSafely(state: ArcMoveUiState) {
        val notification = buildNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(state: ArcMoveUiState) {
        if (!state.isServiceRunning) return
        val contentText = buildNotificationContentText(state)
        if (contentText == lastNotificationContentText) return
        lastNotificationContentText = contentText
        try {
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(state))
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS might be revoked; do not crash service.
        }
    }

    private fun buildNotificationContentText(state: ArcMoveUiState): String {
        val modeLabel = when (state.activeMode) {
            AssistMode.EVERY_TURN -> "Mode 1 (Auto)"
            AssistMode.ON_DEMAND_CLOCK -> "Mode 2 (Manual)"
        }
        val sideLabel = if (state.playerSide == PlayerSide.WHITE) "Putih" else "Hitam"
        val statusLabel = if (state.isAnalysisEnabled) state.overlayStatus.defaultLabel else "Siaga"
        return "$statusLabel • $modeLabel • $sideLabel"
    }

    private fun buildNotification(state: ArcMoveUiState): Notification {
        val openDashboardIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openDashboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FloatingBubbleService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = buildNotificationContentText(state)
        lastNotificationContentText = contentText

        val largeIcon = notificationLargeIcon ?: BitmapFactory.decodeResource(
            resources,
            R.drawable.ic_arcmove_logo,
            BitmapFactory.Options().apply { inSampleSize = 4 }
        )?.also { notificationLargeIcon = it }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_arcmove_notif)
            .setLargeIcon(largeIcon)
            .setColor(ContextCompat.getColor(this, R.color.arc_blue_primary))
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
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
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "FloatingBubbleService"
        private const val CHANNEL_ID = "arcmove_floating_overlay"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.arcmove.app.action.START_FLOATING_BUBBLE"
        const val ACTION_STOP = "com.arcmove.app.action.STOP_FLOATING_BUBBLE"

        fun start(context: Context) {
            val intent = Intent(context, FloatingBubbleService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingBubbleService::class.java))
        }

        fun createStandardOpeningDemoResult(): EngineAnalysisResult {
            return EngineAnalysisResult(
                fen = STANDARD_START_FEN,
                candidates = listOf(
                    MoveCandidate(
                        rank = 1,
                        uciMove = "g1f3",
                        scoreCp = 240,
                        mateIn = null,
                        winProbabilityPercent = WinProbabilityCalculator.fromCentipawns(240),
                        pvLine = "g1f3 d7d5 d2d4 g8f6"
                    ),
                    MoveCandidate(
                        rank = 2,
                        uciMove = "e2e4",
                        scoreCp = 130,
                        mateIn = null,
                        winProbabilityPercent = WinProbabilityCalculator.fromCentipawns(130),
                        pvLine = "e2e4 e7e5 g1f3 b8c6"
                    ),
                    MoveCandidate(
                        rank = 3,
                        uciMove = "d2d4",
                        scoreCp = 65,
                        mateIn = null,
                        winProbabilityPercent = WinProbabilityCalculator.fromCentipawns(65),
                        pvLine = "d2d4 d7d5 c2c4 e7e6"
                    )
                ),
                depth = 16,
                timestampMs = System.currentTimeMillis()
            )
        }

        private const val STANDARD_START_FEN =
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 4 4"
    }
}

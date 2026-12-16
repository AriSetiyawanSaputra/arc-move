package com.arcmove.app.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import com.arcmove.app.R
import com.arcmove.app.databinding.OverlayFloatingBubbleBinding
import com.arcmove.app.databinding.OverlayPopupMenuBinding
import com.arcmove.app.model.AnalysisSpeedPreset
import com.arcmove.app.model.ArcMoveStateHolder
import com.arcmove.app.model.ArcMoveUiState
import com.arcmove.app.model.AssistMode
import com.arcmove.app.model.OverlayStatus
import com.arcmove.app.model.PlayerSide
import kotlin.math.hypot

/**
 * Manages the floating 56dp ArcMove bubble + concise status pill and the adaptive 260dp
 * quick-menu card (Mode 1 Auto-Detect & Mode 2 Manual Scan) via TYPE_APPLICATION_OVERLAY.
 */
class BubbleViewController(
    context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onToggleAnalysis(enabled: Boolean)
        fun onSelectPlayerSide(side: PlayerSide)
        fun onSelectSpeedPreset(preset: AnalysisSpeedPreset)
        fun onSelectAssistMode(mode: AssistMode)
        fun onRecalibrateAutoClicked()
        fun onLearnStartingBoardClicked()
        fun onScanNowClicked()
        fun onModeGuideClicked()
        fun onRestartProjectionClicked()
        fun onCloseArcMoveClicked()
    }

    private data class ScreenBounds(
        val width: Int,
        val height: Int,
        val topInset: Int,
        val bottomInset: Int
    )

    private val themedContext = ContextThemeWrapper(context, R.style.Theme_ArcMove)
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val inflater = LayoutInflater.from(themedContext)

    private val bubbleBinding: OverlayFloatingBubbleBinding =
        OverlayFloatingBubbleBinding.inflate(inflater)
    private val popupBinding: OverlayPopupMenuBinding =
        OverlayPopupMenuBinding.inflate(inflater)

    private val bubbleSizePx = dpToPx(56)
    private val popupWidthPx = dpToPx(260)
    private val edgeMarginPx = dpToPx(8)
    private val popupGapPx = dpToPx(10)

    private val bubbleParams: WindowManager.LayoutParams
    private val popupParams: WindowManager.LayoutParams

    private var snapAnimator: ValueAnimator? = null
    private var currentState: ArcMoveUiState = ArcMoveUiState()
    private var isUpdatingPopupUi: Boolean = false
    private var lastPopupOutsideCloseMs: Long = 0L

    init {
        val bounds = getScreenBounds()
        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (bounds.width - bubbleSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
            y = (bounds.height * 0.30f).toInt().coerceAtLeast(bounds.topInset + edgeMarginPx)
        }

        popupParams = WindowManager.LayoutParams(
            popupWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        setupBubbleTouchListener()
        setupPopupListeners()
    }

    fun attach(): Boolean {
        val bubbleView = bubbleBinding.root
        if (bubbleView.isAttachedToWindow) return true
        return safeAddView(bubbleView, bubbleParams)
    }

    fun detach() {
        snapAnimator?.cancel()
        snapAnimator = null
        hidePopup()
        safeRemoveView(bubbleBinding.root)
    }

    fun onConfigurationChanged() {
        if (!bubbleBinding.root.isAttachedToWindow) return
        hidePopup()
        val bounds = getScreenBounds()
        val bubbleHeight = bubbleBinding.root.height.takeIf { it > 0 } ?: bubbleSizePx
        val minY = bounds.topInset + edgeMarginPx
        val maxY = (bounds.height - bounds.bottomInset - bubbleHeight - edgeMarginPx).coerceAtLeast(minY)
        bubbleParams.y = bubbleParams.y.coerceIn(minY, maxY)
        snapToNearestEdge(animate = false)
    }

    fun renderState(state: ArcMoveUiState) {
        currentState = state
        updateBubbleAppearance(state)
        updateStatusPill(state)
        updatePopupControls(state)
    }

    private fun updateBubbleAppearance(state: ArcMoveUiState) {
        val density = themedContext.resources.displayMetrics.density
        val strokeDp = if (state.isAnalysisEnabled) 2.2f else 1.5f
        bubbleBinding.bubbleContainer.strokeWidth = strokeDp * density
        bubbleBinding.bubbleContainer.elevation = (if (state.isAnalysisEnabled) 10f else 6f) * density
    }

    private fun updateStatusPill(state: ArcMoveUiState) {
        val label = state.overlayStatusMessage?.takeIf { it.isNotBlank() }
            ?: state.overlayStatus.defaultLabel
        bubbleBinding.tvBubbleStatusPill.text = label

        val colorRes = when (state.overlayStatus) {
            OverlayStatus.READY -> if (state.isAnalysisEnabled) R.color.arc_emerald else R.color.arc_text_secondary
            OverlayStatus.CALIBRATING, OverlayStatus.SCANNING, OverlayStatus.ANALYZING -> R.color.arc_blue_accent
            OverlayStatus.BOARD_UNREADABLE -> R.color.arc_amber
            OverlayStatus.PROJECTION_STOPPED -> R.color.arc_coral
        }
        bubbleBinding.tvBubbleStatusPill.setTextColor(ContextCompat.getColor(themedContext, colorRes))
    }

    private fun updatePopupControls(state: ArcMoveUiState) {
        isUpdatingPopupUi = true
        try {
            if (popupBinding.switchAnalysis.isChecked != state.isAnalysisEnabled) {
                popupBinding.switchAnalysis.isChecked = state.isAnalysisEnabled
            }

            val isWhite = state.playerSide == PlayerSide.WHITE
            popupBinding.btnSideWhite.setBackgroundResource(
                if (isWhite) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
            )
            popupBinding.btnSideWhite.setTextColor(
                ContextCompat.getColor(themedContext, if (isWhite) R.color.white else R.color.arc_text_primary)
            )
            popupBinding.btnSideBlack.setBackgroundResource(
                if (!isWhite) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
            )
            popupBinding.btnSideBlack.setTextColor(
                ContextCompat.getColor(themedContext, if (!isWhite) R.color.white else R.color.arc_text_primary)
            )

            val isBullet = state.speedPreset == AnalysisSpeedPreset.BULLET
            val isBlitz = state.speedPreset == AnalysisSpeedPreset.BLITZ
            val isRapid = state.speedPreset == AnalysisSpeedPreset.RAPID
            popupBinding.btnSpeedBullet.setBackgroundResource(
                if (isBullet) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
            )
            popupBinding.btnSpeedBullet.setTextColor(
                ContextCompat.getColor(themedContext, if (isBullet) R.color.white else R.color.arc_text_primary)
            )
            popupBinding.btnSpeedBlitz.setBackgroundResource(
                if (isBlitz) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
            )
            popupBinding.btnSpeedBlitz.setTextColor(
                ContextCompat.getColor(themedContext, if (isBlitz) R.color.white else R.color.arc_text_primary)
            )
            popupBinding.btnSpeedRapid.setBackgroundResource(
                if (isRapid) R.drawable.bg_segment_selected else R.drawable.bg_segment_unselected
            )
            popupBinding.btnSpeedRapid.setTextColor(
                ContextCompat.getColor(themedContext, if (isRapid) R.color.white else R.color.arc_text_primary)
            )

            val isMode1 = state.activeMode == AssistMode.EVERY_TURN
            val isMode2 = state.activeMode == AssistMode.ON_DEMAND_CLOCK

            popupBinding.ivRadioMode1.setImageResource(
                if (isMode1) R.drawable.ic_radio_checked else R.drawable.ic_radio_unchecked
            )
            popupBinding.ivRadioMode2.setImageResource(
                if (isMode2) R.drawable.ic_radio_checked else R.drawable.ic_radio_unchecked
            )

            popupBinding.cardMode1.setBackgroundResource(
                if (isMode1) R.drawable.bg_mode_radio_selected else R.drawable.bg_mode_radio_unselected
            )
            popupBinding.cardMode2.setBackgroundResource(
                if (isMode2) R.drawable.bg_mode_radio_selected else R.drawable.bg_mode_radio_unselected
            )

            popupBinding.btnScanNow.visibility = if (isMode2) View.VISIBLE else View.GONE

            popupBinding.btnLearnStartingBoard.text = themedContext.getString(
                if (state.isTemplateCalibrated) {
                    R.string.btn_learn_starting_board_done
                } else {
                    R.string.btn_learn_starting_board
                }
            )
            popupBinding.btnLearnStartingBoard.setTextColor(
                ContextCompat.getColor(
                    themedContext,
                    if (state.isTemplateCalibrated) R.color.arc_emerald else R.color.arc_amber
                )
            )
            popupBinding.btnLearnStartingBoard.setBackgroundResource(
                if (state.isTemplateCalibrated) R.drawable.bg_secondary_button else R.drawable.bg_setup_hint_banner
            )

            val hasCal = state.calibration != null
            val hasTemplates = state.isTemplateCalibrated
            if (hasCal && hasTemplates) {
                popupBinding.tvFirstTimeSetupHint.visibility = View.GONE
            } else {
                popupBinding.tvFirstTimeSetupHint.visibility = View.VISIBLE
                popupBinding.tvFirstTimeSetupHint.text = themedContext.getString(
                    when {
                        !hasCal && !hasTemplates -> R.string.popup_setup_hint_both
                        hasCal && !hasTemplates -> R.string.popup_setup_hint_need_templates
                        else -> R.string.popup_setup_hint_need_calibration
                    }
                )
            }
        } finally {
            isUpdatingPopupUi = false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupBubbleTouchListener() {
        var downRawX = 0f
        var downRawY = 0f
        var initialX = 0
        var initialY = 0
        var downTimeMs = 0L
        var isDragging = false

        val touchListener = View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    initialX = bubbleParams.x
                    initialY = bubbleParams.y
                    downTimeMs = SystemClock.elapsedRealtime()
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()

                    if (!isDragging && distance >= TAP_MAX_DISTANCE_PX) {
                        isDragging = true
                        hidePopup()
                    }

                    if (isDragging) {
                        val bounds = getScreenBounds()
                        val bubbleWidth = bubbleBinding.root.width.takeIf { it > 0 } ?: bubbleSizePx
                        val bubbleHeight = bubbleBinding.root.height.takeIf { it > 0 } ?: bubbleSizePx

                        val minX = 0
                        val maxX = (bounds.width - bubbleWidth).coerceAtLeast(0)
                        val minY = bounds.topInset
                        val maxY = (bounds.height - bounds.bottomInset - bubbleHeight).coerceAtLeast(minY)

                        bubbleParams.x = (initialX + dx.toInt()).coerceIn(minX, maxX)
                        bubbleParams.y = (initialY + dy.toInt()).coerceIn(minY, maxY)
                        safeUpdateViewLayout(bubbleBinding.root, bubbleParams)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val elapsedMs = SystemClock.elapsedRealtime() - downTimeMs
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()

                    if (!isDragging && distance < TAP_MAX_DISTANCE_PX && elapsedMs < TAP_MAX_DURATION_MS) {
                        view.performClick()
                        handleBubbleTap()
                    } else if (!isDragging && distance < TAP_MAX_DISTANCE_PX && elapsedMs >= TAP_MAX_DURATION_MS) {
                        view.performClick()
                        togglePopup()
                    } else {
                        snapToNearestEdge(animate = true)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    snapToNearestEdge(animate = true)
                    true
                }

                else -> false
            }
        }

        bubbleBinding.bubbleContainer.setOnTouchListener(touchListener)
        bubbleBinding.tvBubbleStatusPill.setOnTouchListener(touchListener)
    }

    private fun handleBubbleTap() {
        val sinceOutsideClose = SystemClock.elapsedRealtime() - lastPopupOutsideCloseMs
        if (sinceOutsideClose < OUTSIDE_DISMISS_DEBOUNCE_MS) {
            return
        }

        // 1-tap recovery if MediaProjection was revoked by Android mid-game.
        if (currentState.overlayStatus == OverlayStatus.PROJECTION_STOPPED &&
            !popupBinding.root.isAttachedToWindow
        ) {
            callbacks.onRestartProjectionClicked()
            return
        }

        // Mode 2 (Manual Scan) 1-tap Force Reset trigger when popup is closed:
        // always scans fresh immediately (long-press opens the popup menu).
        val isMode2QuickScan = currentState.isAnalysisEnabled &&
            currentState.activeMode == AssistMode.ON_DEMAND_CLOCK &&
            !popupBinding.root.isAttachedToWindow
        if (isMode2QuickScan) {
            callbacks.onScanNowClicked()
            return
        }

        togglePopup()
    }

    private fun togglePopup() {
        if (popupBinding.root.isAttachedToWindow) {
            hidePopup()
        } else {
            showPopup()
        }
    }

    private fun snapToNearestEdge(animate: Boolean) {
        val bubbleView = bubbleBinding.root
        if (!bubbleView.isAttachedToWindow) return

        val bounds = getScreenBounds()
        val bubbleWidth = bubbleView.width.takeIf { it > 0 } ?: bubbleSizePx
        val centerX = bubbleParams.x + bubbleWidth / 2
        val targetX = if (centerX < bounds.width / 2) {
            edgeMarginPx
        } else {
            (bounds.width - bubbleWidth - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        }

        if (!animate || bubbleParams.x == targetX) {
            bubbleParams.x = targetX
            safeUpdateViewLayout(bubbleView, bubbleParams)
            return
        }

        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(bubbleParams.x, targetX).apply {
            duration = SNAP_ANIMATION_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                if (bubbleView.isAttachedToWindow) {
                    bubbleParams.x = animator.animatedValue as Int
                    safeUpdateViewLayout(bubbleView, bubbleParams)
                }
            }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPopupListeners() {
        popupBinding.root.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                lastPopupOutsideCloseMs = SystemClock.elapsedRealtime()
                hidePopup()
                true
            } else {
                false
            }
        }

        popupBinding.btnClosePopup.setOnClickListener { hidePopup() }

        popupBinding.switchAnalysis.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingPopupUi) {
                if (isChecked) {
                    // Close the 260dp popup immediately so it NEVER covers the chessboard
                    // during first-time Auto-Calibration or Mode 2 immediate scan.
                    hidePopup()
                }
                callbacks.onToggleAnalysis(isChecked)
            }
        }

        popupBinding.btnSideWhite.setOnClickListener { callbacks.onSelectPlayerSide(PlayerSide.WHITE) }
        popupBinding.btnSideBlack.setOnClickListener { callbacks.onSelectPlayerSide(PlayerSide.BLACK) }
        popupBinding.btnSpeedBullet.setOnClickListener { callbacks.onSelectSpeedPreset(AnalysisSpeedPreset.BULLET) }
        popupBinding.btnSpeedBlitz.setOnClickListener { callbacks.onSelectSpeedPreset(AnalysisSpeedPreset.BLITZ) }
        popupBinding.btnSpeedRapid.setOnClickListener { callbacks.onSelectSpeedPreset(AnalysisSpeedPreset.RAPID) }
        popupBinding.cardMode1.setOnClickListener { callbacks.onSelectAssistMode(AssistMode.EVERY_TURN) }
        popupBinding.cardMode2.setOnClickListener { callbacks.onSelectAssistMode(AssistMode.ON_DEMAND_CLOCK) }

        popupBinding.btnScanNow.setOnClickListener {
            hidePopup()
            callbacks.onScanNowClicked()
        }

        popupBinding.btnRecalibrateAuto.setOnClickListener {
            hidePopup()
            callbacks.onRecalibrateAutoClicked()
        }

        popupBinding.btnLearnStartingBoard.setOnClickListener {
            hidePopup()
            callbacks.onLearnStartingBoardClicked()
        }

        popupBinding.btnPopupModeGuide.setOnClickListener {
            hidePopup()
            callbacks.onModeGuideClicked()
        }

        popupBinding.btnCloseArcMove.setOnClickListener {
            hidePopup()
            callbacks.onCloseArcMoveClicked()
        }
    }

    private fun showPopup() {
        val popupView = popupBinding.root
        if (popupView.isAttachedToWindow) return

        updatePopupControls(currentState)

        val widthSpec = View.MeasureSpec.makeMeasureSpec(popupWidthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        popupView.measure(widthSpec, heightSpec)
        val popupHeight = popupView.measuredHeight

        val bounds = getScreenBounds()
        val bubbleWidth = bubbleBinding.root.width.takeIf { it > 0 } ?: bubbleSizePx
        val bubbleCenterX = bubbleParams.x + bubbleWidth / 2
        val isBubbleOnLeft = bubbleCenterX < bounds.width / 2

        val rawX = if (isBubbleOnLeft) {
            bubbleParams.x + bubbleWidth + popupGapPx
        } else {
            bubbleParams.x - popupWidthPx - popupGapPx
        }
        val maxX = (bounds.width - popupWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        popupParams.x = rawX.coerceIn(edgeMarginPx, maxX)

        val minY = bounds.topInset + edgeMarginPx
        val maxY = (bounds.height - bounds.bottomInset - popupHeight - edgeMarginPx).coerceAtLeast(minY)
        popupParams.y = bubbleParams.y.coerceIn(minY, maxY)

        ArcMoveStateHolder.setPopupMenuOpen(true)
        if (!safeAddView(popupView, popupParams)) {
            ArcMoveStateHolder.setPopupMenuOpen(false)
        }
    }

    fun hidePopup() {
        safeRemoveView(popupBinding.root)
        ArcMoveStateHolder.setPopupMenuOpen(false)
    }

    private fun safeAddView(view: View, params: WindowManager.LayoutParams): Boolean {
        if (view.isAttachedToWindow) return true
        return try {
            windowManager.addView(view, params)
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "BadTokenException adding overlay view: ${e.message}")
            false
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "IllegalArgumentException adding overlay view: ${e.message}")
            false
        } catch (e: SecurityException) {
            Log.e(TAG, "Overlay permission missing: ${e.message}")
            false
        }
    }

    private fun safeUpdateViewLayout(view: View, params: WindowManager.LayoutParams) {
        if (!view.isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Failed to update overlay layout: ${e.message}")
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "BadToken updating overlay layout: ${e.message}")
        }
    }

    private fun safeRemoveView(view: View) {
        if (!view.isAttachedToWindow) return
        try {
            windowManager.removeView(view)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "View already removed from WindowManager: ${e.message}")
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "BadToken removing overlay view: ${e.message}")
        }
    }

    private fun getScreenBounds(): ScreenBounds {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars()
            )
            ScreenBounds(
                width = metrics.bounds.width(),
                height = metrics.bounds.height(),
                topInset = insets.top,
                bottomInset = insets.bottom
            )
        } else {
            val dm = Resources.getSystem().displayMetrics
            val statusBarHeight = getSystemBarResourcePx("status_bar_height")
            val navBarHeight = getSystemBarResourcePx("navigation_bar_height")
            ScreenBounds(
                width = dm.widthPixels,
                height = dm.heightPixels,
                topInset = statusBarHeight,
                bottomInset = navBarHeight
            )
        }
    }

    private fun getSystemBarResourcePx(name: String): Int {
        val resId = themedContext.resources.getIdentifier(name, "dimen", "android")
        return if (resId > 0) themedContext.resources.getDimensionPixelSize(resId) else 0
    }

    private fun dpToPx(dp: Int): Int {
        val density = themedContext.resources.displayMetrics.density
        return (dp * density + 0.5f).toInt()
    }

    companion object {
        private const val TAG = "BubbleViewController"
        private const val TAP_MAX_DISTANCE_PX = 12f
        private const val TAP_MAX_DURATION_MS = 250L
        private const val SNAP_ANIMATION_DURATION_MS = 220L
        private const val OUTSIDE_DISMISS_DEBOUNCE_MS = 160L
    }
}

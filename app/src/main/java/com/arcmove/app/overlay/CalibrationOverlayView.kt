package com.arcmove.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.arcmove.app.R
import com.arcmove.app.databinding.OverlayCalibrationBarBinding
import com.arcmove.app.model.BoardCalibration
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen interactive calibration overlay with:
 * - Aspect-ratio-locked 1:1 draggable & corner-resizable 8x8 chess board box
 * - Optional contrasting secondary rectangular ROI box for player's chess clock (Mode 2)
 * - Floating action bar with Save / Cancel / Toggle Clock ROI controls
 */
@SuppressLint("ViewConstructor")
class CalibrationOverlayView(
    context: Context,
    initialCalibration: BoardCalibration?,
    private val onSave: (BoardCalibration) -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(ContextThemeWrapper(context, R.style.Theme_ArcMove)) {

    private val themedContext: Context = getContext()
    private val canvasView: CalibrationCanvasView
    private val barBinding: OverlayCalibrationBarBinding

    init {
        canvasView = CalibrationCanvasView(themedContext, initialCalibration)
        addView(
            canvasView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        barBinding = OverlayCalibrationBarBinding.inflate(
            LayoutInflater.from(themedContext),
            this,
            true
        )

        val baseBottomMargin = dpToPx(20)
        ViewCompat.setOnApplyWindowInsetsListener(barBinding.calibrationBarRoot) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val lp = view.layoutParams as MarginLayoutParams
            lp.bottomMargin = baseBottomMargin + systemBars.bottom
            view.layoutParams = lp
            insets
        }

        updateClockToggleStyle()

        barBinding.btnToggleClockRoi.setOnClickListener {
            canvasView.toggleClockRoi()
            updateClockToggleStyle()
        }

        barBinding.btnCancelCalibration.setOnClickListener {
            onCancel()
        }

        barBinding.btnSaveCalibration.setOnClickListener {
            val calibration = canvasView.buildCalibration()
            if (calibration != null) {
                onSave(calibration)
            }
        }
    }

    private fun updateClockToggleStyle() {
        val enabled = canvasView.isClockRoiEnabled
        barBinding.btnToggleClockRoi.setBackgroundResource(
            if (enabled) R.drawable.bg_mode_radio_automove_selected else R.drawable.bg_secondary_button
        )
        barBinding.btnToggleClockRoi.setTextColor(
            ContextCompat.getColor(
                themedContext,
                if (enabled) R.color.arc_amber else R.color.arc_text_secondary
            )
        )
        barBinding.btnToggleClockRoi.text = if (enabled) "ROI Jam: ON" else "ROI Jam: OFF"
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density + 0.5f).toInt()
    }

    private enum class DragMode {
        NONE,
        BOARD_MOVE,
        BOARD_TL,
        BOARD_TR,
        BOARD_BL,
        BOARD_BR,
        CLOCK_MOVE,
        CLOCK_TL,
        CLOCK_TR,
        CLOCK_BL,
        CLOCK_BR
    }

    private class CalibrationCanvasView(
        context: Context,
        private val initialCalibration: BoardCalibration?
    ) : View(context) {

        private val density = resources.displayMetrics.density
        private val minBoardSizePx = 160f * density
        private val minClockWidthPx = 64f * density
        private val minClockHeightPx = 28f * density
        private val handleHitRadiusPx = 30f * density
        private val boardHandleRadiusPx = 9f * density
        private val clockHandleRadiusPx = 7f * density

        private val boardRect = RectF()
        private val clockRect = RectF()
        private var initialized = false

        var isClockRoiEnabled: Boolean = initialCalibration?.clockRect != null
            private set

        private var dragMode: DragMode = DragMode.NONE
        private var lastTouchX = 0f
        private var lastTouchY = 0f

        private val scrimPaint = Paint().apply {
            color = Color.argb(120, 15, 23, 42)
            style = Paint.Style.FILL
        }

        private val boardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00D2FF")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }

        private val boardGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 0, 210, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }

        private val boardHandleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00D2FF")
            style = Paint.Style.FILL
        }

        private val handleInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.FILL
        }

        private val clockFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(38, 245, 158, 11)
            style = Paint.Style.FILL
        }

        private val clockBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F59E0B")
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
        }

        private val clockHandleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F59E0B")
            style = Paint.Style.FILL
        }

        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 15, 23, 42)
            style = Paint.Style.FILL
        }

        private val boardLabelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00D2FF")
            textSize = 11f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        private val clockLabelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F59E0B")
            textSize = 10.5f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        private val labelRect = RectF()

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return

            if (!initialized) {
                initDefaultRects(w.toFloat(), h.toFloat())
                initialized = true
            } else {
                clampBoardRect(w.toFloat(), h.toFloat())
                clampClockRect(w.toFloat(), h.toFloat())
            }
        }

        private fun initDefaultRects(viewW: Float, viewH: Float) {
            val savedBoard = initialCalibration?.boardRect
            if (savedBoard != null && savedBoard.width() > 0 && savedBoard.height() > 0) {
                val side = min(savedBoard.width(), savedBoard.height())
                    .toFloat()
                    .coerceIn(minBoardSizePx, min(viewW, viewH))
                boardRect.set(
                    savedBoard.left.toFloat(),
                    savedBoard.top.toFloat(),
                    savedBoard.left + side,
                    savedBoard.top + side
                )
                clampBoardRect(viewW, viewH)
            } else {
                val defaultSize = (min(viewW, viewH) * 0.88f).coerceAtLeast(minBoardSizePx)
                val left = (viewW - defaultSize) / 2f
                val top = ((viewH - defaultSize) / 2f - 36f * density)
                    .coerceIn(24f * density, (viewH - defaultSize).coerceAtLeast(0f))
                boardRect.set(left, top, left + defaultSize, top + defaultSize)
            }

            val savedClock = initialCalibration?.clockRect
            if (savedClock != null && savedClock.width() > 0 && savedClock.height() > 0) {
                clockRect.set(savedClock)
                clampClockRect(viewW, viewH)
            } else {
                placeDefaultClockRect(viewW, viewH)
            }
        }

        private fun placeDefaultClockRect(viewW: Float, viewH: Float) {
            val clockW = (116f * density).coerceAtLeast(minClockWidthPx)
            val clockH = (44f * density).coerceAtLeast(minClockHeightPx)
            val left = (boardRect.right - clockW).coerceIn(12f * density, (viewW - clockW).coerceAtLeast(0f))
            val preferredBelow = boardRect.bottom + 12f * density
            val top = if (preferredBelow + clockH <= viewH - 130f * density) {
                preferredBelow
            } else {
                (boardRect.top - clockH - 12f * density).coerceAtLeast(24f * density)
            }
            clockRect.set(left, top, left + clockW, top + clockH)
        }

        fun toggleClockRoi() {
            isClockRoiEnabled = !isClockRoiEnabled
            if (isClockRoiEnabled && (clockRect.width() < minClockWidthPx || clockRect.height() < minClockHeightPx)) {
                placeDefaultClockRect(width.toFloat(), height.toFloat())
            }
            invalidate()
        }

        fun buildCalibration(): BoardCalibration? {
            if (!initialized || width <= 0 || height <= 0) return null
            val side = boardRect.width().roundToInt().coerceAtLeast(1)
            val bLeft = boardRect.left.roundToInt().coerceIn(0, (width - side).coerceAtLeast(0))
            val bTop = boardRect.top.roundToInt().coerceIn(0, (height - side).coerceAtLeast(0))
            val squareRect = Rect(bLeft, bTop, bLeft + side, bTop + side)

            val savedClock = if (isClockRoiEnabled && clockRect.width() > 0f && clockRect.height() > 0f) {
                Rect(
                    clockRect.left.roundToInt().coerceIn(0, width),
                    clockRect.top.roundToInt().coerceIn(0, height),
                    clockRect.right.roundToInt().coerceIn(0, width),
                    clockRect.bottom.roundToInt().coerceIn(0, height)
                ).takeIf { it.width() > 0 && it.height() > 0 }
            } else {
                null
            }

            return BoardCalibration(
                boardRect = squareRect,
                clockRect = savedClock,
                screenWidth = width,
                screenHeight = height
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!initialized) return

            val w = width.toFloat()
            val h = height.toFloat()

            // Dim area outside the 8x8 board so the chess board remains crystal clear.
            canvas.drawRect(0f, 0f, w, boardRect.top, scrimPaint)
            canvas.drawRect(0f, boardRect.bottom, w, h, scrimPaint)
            canvas.drawRect(0f, boardRect.top, boardRect.left, boardRect.bottom, scrimPaint)
            canvas.drawRect(boardRect.right, boardRect.top, w, boardRect.bottom, scrimPaint)

            // Draw 8x8 grid lines inside boardRect.
            val step = boardRect.width() / 8f
            for (i in 1..7) {
                val x = boardRect.left + i * step
                val y = boardRect.top + i * step
                canvas.drawLine(x, boardRect.top, x, boardRect.bottom, boardGridPaint)
                canvas.drawLine(boardRect.left, y, boardRect.right, y, boardGridPaint)
            }

            // Draw board border & 4 corner handles.
            canvas.drawRect(boardRect, boardBorderPaint)
            drawCornerHandles(canvas, boardRect, boardHandleRadiusPx, boardHandleFillPaint)
            drawLabelPill(
                canvas = canvas,
                text = "8×8 Papan (${boardRect.width().roundToInt()}px)",
                anchorLeft = boardRect.left + 8f * density,
                anchorTop = (boardRect.top - 26f * density).coerceAtLeast(boardRect.top + 8f * density),
                textPaint = boardLabelTextPaint,
                borderColor = boardBorderPaint.color
            )

            // Draw optional Clock ROI box.
            if (isClockRoiEnabled) {
                canvas.drawRect(clockRect, clockFillPaint)
                canvas.drawRect(clockRect, clockBorderPaint)
                drawCornerHandles(canvas, clockRect, clockHandleRadiusPx, clockHandleFillPaint)
                drawLabelPill(
                    canvas = canvas,
                    text = "ROI Jam",
                    anchorLeft = clockRect.left + 4f * density,
                    anchorTop = (clockRect.top - 22f * density).coerceAtLeast(8f * density),
                    textPaint = clockLabelTextPaint,
                    borderColor = clockBorderPaint.color
                )
            }
        }

        private fun drawCornerHandles(canvas: Canvas, rect: RectF, radius: Float, paint: Paint) {
            val corners = arrayOf(
                rect.left to rect.top,
                rect.right to rect.top,
                rect.left to rect.bottom,
                rect.right to rect.bottom
            )
            for ((cx, cy) in corners) {
                canvas.drawCircle(cx, cy, radius, paint)
                canvas.drawCircle(cx, cy, radius * 0.42f, handleInnerPaint)
            }
        }

        private fun drawLabelPill(
            canvas: Canvas,
            text: String,
            anchorLeft: Float,
            anchorTop: Float,
            textPaint: Paint,
            borderColor: Int
        ) {
            val textWidth = textPaint.measureText(text)
            val padH = 8f * density
            val padV = 4f * density
            val fm = textPaint.fontMetrics
            val textHeight = fm.descent - fm.ascent

            val left = anchorLeft.coerceIn(4f * density, (width - textWidth - padH * 2 - 4f * density).coerceAtLeast(4f * density))
            val top = anchorTop.coerceIn(4f * density, (height - textHeight - padV * 2 - 4f * density).coerceAtLeast(4f * density))
            labelRect.set(left, top, left + textWidth + padH * 2, top + textHeight + padV * 2)

            val corner = 6f * density
            canvas.drawRoundRect(labelRect, corner, corner, labelBgPaint)
            val prevColor = boardGridPaint.color
            boardGridPaint.color = borderColor
            canvas.drawRoundRect(labelRect, corner, corner, boardGridPaint)
            boardGridPaint.color = prevColor

            val textBaseline = labelRect.top + padV - fm.ascent
            canvas.drawText(text, labelRect.left + padH, textBaseline, textPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragMode = detectDragMode(x, y)
                    lastTouchX = x
                    lastTouchY = y
                    return dragMode != DragMode.NONE
                }

                MotionEvent.ACTION_MOVE -> {
                    if (dragMode == DragMode.NONE) return false
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    lastTouchX = x
                    lastTouchY = y

                    val viewW = width.toFloat()
                    val viewH = height.toFloat()

                    when (dragMode) {
                        DragMode.BOARD_MOVE -> {
                            boardRect.offset(dx, dy)
                            clampBoardRect(viewW, viewH)
                        }
                        DragMode.BOARD_TL -> resizeBoardLocked(
                            anchorX = boardRect.right,
                            anchorY = boardRect.bottom,
                            touchX = x,
                            touchY = y,
                            fromLeft = true,
                            fromTop = true,
                            viewW = viewW,
                            viewH = viewH
                        )
                        DragMode.BOARD_TR -> resizeBoardLocked(
                            anchorX = boardRect.left,
                            anchorY = boardRect.bottom,
                            touchX = x,
                            touchY = y,
                            fromLeft = false,
                            fromTop = true,
                            viewW = viewW,
                            viewH = viewH
                        )
                        DragMode.BOARD_BL -> resizeBoardLocked(
                            anchorX = boardRect.right,
                            anchorY = boardRect.top,
                            touchX = x,
                            touchY = y,
                            fromLeft = true,
                            fromTop = false,
                            viewW = viewW,
                            viewH = viewH
                        )
                        DragMode.BOARD_BR -> resizeBoardLocked(
                            anchorX = boardRect.left,
                            anchorY = boardRect.top,
                            touchX = x,
                            touchY = y,
                            fromLeft = false,
                            fromTop = false,
                            viewW = viewW,
                            viewH = viewH
                        )
                        DragMode.CLOCK_MOVE -> {
                            clockRect.offset(dx, dy)
                            clampClockRect(viewW, viewH)
                        }
                        DragMode.CLOCK_TL -> {
                            clockRect.left = x.coerceIn(0f, clockRect.right - minClockWidthPx)
                            clockRect.top = y.coerceIn(0f, clockRect.bottom - minClockHeightPx)
                        }
                        DragMode.CLOCK_TR -> {
                            clockRect.right = x.coerceIn(clockRect.left + minClockWidthPx, viewW)
                            clockRect.top = y.coerceIn(0f, clockRect.bottom - minClockHeightPx)
                        }
                        DragMode.CLOCK_BL -> {
                            clockRect.left = x.coerceIn(0f, clockRect.right - minClockWidthPx)
                            clockRect.bottom = y.coerceIn(clockRect.top + minClockHeightPx, viewH)
                        }
                        DragMode.CLOCK_BR -> {
                            clockRect.right = x.coerceIn(clockRect.left + minClockWidthPx, viewW)
                            clockRect.bottom = y.coerceIn(clockRect.top + minClockHeightPx, viewH)
                        }
                        DragMode.NONE -> Unit
                    }

                    invalidate()
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = DragMode.NONE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun detectDragMode(x: Float, y: Float): DragMode {
            if (isClockRoiEnabled) {
                when {
                    isNear(x, y, clockRect.left, clockRect.top) -> return DragMode.CLOCK_TL
                    isNear(x, y, clockRect.right, clockRect.top) -> return DragMode.CLOCK_TR
                    isNear(x, y, clockRect.left, clockRect.bottom) -> return DragMode.CLOCK_BL
                    isNear(x, y, clockRect.right, clockRect.bottom) -> return DragMode.CLOCK_BR
                }
            }

            when {
                isNear(x, y, boardRect.left, boardRect.top) -> return DragMode.BOARD_TL
                isNear(x, y, boardRect.right, boardRect.top) -> return DragMode.BOARD_TR
                isNear(x, y, boardRect.left, boardRect.bottom) -> return DragMode.BOARD_BL
                isNear(x, y, boardRect.right, boardRect.bottom) -> return DragMode.BOARD_BR
            }

            if (isClockRoiEnabled && clockRect.contains(x, y)) {
                return DragMode.CLOCK_MOVE
            }

            if (boardRect.contains(x, y)) {
                return DragMode.BOARD_MOVE
            }

            return DragMode.NONE
        }

        private fun isNear(x: Float, y: Float, targetX: Float, targetY: Float): Boolean {
            return hypot((x - targetX).toDouble(), (y - targetY).toDouble()) <= handleHitRadiusPx
        }

        /**
         * Resizes [boardRect] while keeping strict 1:1 square aspect ratio anchored at the
         * opposite corner `(anchorX, anchorY)`.
         */
        private fun resizeBoardLocked(
            anchorX: Float,
            anchorY: Float,
            touchX: Float,
            touchY: Float,
            fromLeft: Boolean,
            fromTop: Boolean,
            viewW: Float,
            viewH: Float
        ) {
            val deltaX = if (fromLeft) anchorX - touchX else touchX - anchorX
            val deltaY = if (fromTop) anchorY - touchY else touchY - anchorY
            val maxAvailX = if (fromLeft) anchorX else viewW - anchorX
            val maxAvailY = if (fromTop) anchorY else viewH - anchorY
            val maxAllowedSize = min(min(maxAvailX, maxAvailY), min(viewW, viewH))
                .coerceAtLeast(minBoardSizePx)

            val desiredSize = ((deltaX + deltaY) / 2f).coerceIn(minBoardSizePx, maxAllowedSize)
            val left = if (fromLeft) anchorX - desiredSize else anchorX
            val top = if (fromTop) anchorY - desiredSize else anchorY
            boardRect.set(left, top, left + desiredSize, top + desiredSize)
        }

        private fun clampBoardRect(viewW: Float, viewH: Float) {
            val side = boardRect.width().coerceIn(minBoardSizePx, min(viewW, viewH))
            val left = boardRect.left.coerceIn(0f, (viewW - side).coerceAtLeast(0f))
            val top = boardRect.top.coerceIn(0f, (viewH - side).coerceAtLeast(0f))
            boardRect.set(left, top, left + side, top + side)
        }

        private fun clampClockRect(viewW: Float, viewH: Float) {
            val w = clockRect.width().coerceIn(minClockWidthPx, viewW)
            val h = clockRect.height().coerceIn(minClockHeightPx, viewH)
            val left = clockRect.left.coerceIn(0f, (viewW - w).coerceAtLeast(0f))
            val top = clockRect.top.coerceIn(0f, (viewH - h).coerceAtLeast(0f))
            clockRect.set(left, top, left + w, top + h)
        }
    }

    companion object {
        fun createLayoutParams(): WindowManager.LayoutParams {
            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }
        }
    }
}

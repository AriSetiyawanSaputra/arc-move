package com.arcmove.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.arcmove.app.engine.WinProbabilityCalculator
import com.arcmove.app.model.BoardCalibration
import com.arcmove.app.model.MoveCandidate
import com.arcmove.app.model.PlayerSide
import com.arcmove.app.util.BoardBounds
import com.arcmove.app.util.CoordinateMapper
import com.arcmove.app.util.MappedUciMove
import com.arcmove.app.util.ScreenPoint
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen touch-through overlay canvas rendering Top-3 Stockfish move arrows:
 * - Z-order: Rank 3 (#FF5E5E, 5dp, 72%) -> Rank 2 (#FFD000, 6dp, 80%) -> Rank 1 (#00D2FF, 8dp, 90%)
 * - Straight arrows for normal moves, rounded 90-degree L-path for knight moves
 * - Dark pill Win% / Mate badges near destination square with anti-overlap offsetting
 * - `setTemporarilyHidden()` hook for Fase 2B anti-self-occlusion capture cycles
 */
class ArrowOverlayView(context: Context) : View(context) {

    private data class ArrowVisualStyle(
        val colorRgb: Int,
        val strokeWidthPx: Float,
        val alphaInt: Int
    )

    private data class PreparedBadge(
        val rank: Int,
        val label: String,
        val borderColorRgb: Int,
        val rect: RectF
    )

    private val density = resources.displayMetrics.density

    private val rank1Style = ArrowVisualStyle(
        colorRgb = Color.parseColor("#00D2FF"),
        strokeWidthPx = 8f * density,
        alphaInt = (255 * 0.90f).roundToInt()
    )
    private val rank2Style = ArrowVisualStyle(
        colorRgb = Color.parseColor("#FFD000"),
        strokeWidthPx = 6f * density,
        alphaInt = (255 * 0.80f).roundToInt()
    )
    private val rank3Style = ArrowVisualStyle(
        colorRgb = Color.parseColor("#FF5E5E"),
        strokeWidthPx = 5f * density,
        alphaInt = (255 * 0.72f).roundToInt()
    )

    private val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0F172A")
        style = Paint.Style.FILL
    }

    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 11f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val reusablePath = Path()
    private val reusableHeadPath = Path()

    private var calibration: BoardCalibration? = null
    private var playerSide: PlayerSide = PlayerSide.WHITE
    private var candidates: List<MoveCandidate> = emptyList()
    private var isTemporarilyHidden: Boolean = false

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Software rendering for 3 simple vector arrows avoids competing with Chrome/games for
        // Mali GPU EGL contexts and hardware fences on MediaTek devices.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        // Start GONE so SurfaceFlinger & InputDispatcher completely skip this full-screen layer
        // whenever no move arrows are being rendered.
        visibility = GONE
    }

    /**
     * Updates the arrow dataset and triggers an immediate redraw via `invalidate()`.
     */
    fun updateData(
        calibration: BoardCalibration?,
        playerSide: PlayerSide,
        candidates: List<MoveCandidate>
    ) {
        this.calibration = calibration
        this.playerSide = playerSide
        this.candidates = candidates.take(3)
        syncVisibility()
        if (visibility == VISIBLE) {
            if (width == 0 || height == 0) {
                requestLayout()
            }
            triggerRedraw()
        }
    }

    /**
     * Alias for [updateData] kept for readability.
     */
    fun updateArrows(
        calibration: BoardCalibration?,
        playerSide: PlayerSide,
        candidates: List<MoveCandidate>
    ) {
        updateData(calibration, playerSide, candidates)
    }

    /**
     * Clears all rendered arrows from the screen and hides the full-screen overlay layer (`GONE`).
     */
    fun clearArrows() {
        val hadCandidates = candidates.isNotEmpty()
        candidates = emptyList()
        syncVisibility()
        if (hadCandidates && visibility == VISIBLE) {
            triggerRedraw()
        }
    }

    private fun triggerRedraw() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            invalidate()
        } else {
            postInvalidate()
        }
    }

    /**
     * Temporarily hides or restores the arrow overlay (`View.INVISIBLE` / `View.VISIBLE` or `GONE`)
     * for Fase 2B anti-self-occlusion frame capture without clearing cached candidates.
     */
    fun setTemporarilyHidden(hidden: Boolean) {
        if (isTemporarilyHidden == hidden) return
        isTemporarilyHidden = hidden
        syncVisibility()
        if (!hidden && visibility == VISIBLE) {
            invalidate()
        }
    }

    private fun syncVisibility() {
        val desired = when {
            candidates.isEmpty() -> GONE
            isTemporarilyHidden -> INVISIBLE
            else -> VISIBLE
        }
        if (visibility != desired) {
            visibility = desired
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (isTemporarilyHidden) return

        val cal = calibration ?: return
        if (candidates.isEmpty()) return

        val bounds = BoardBounds(
            left = cal.boardRect.left.toFloat(),
            top = cal.boardRect.top.toFloat(),
            right = cal.boardRect.right.toFloat(),
            bottom = cal.boardRect.bottom.toFloat()
        )
        if (!bounds.isValid) return

        val mappedPairs = candidates
            .mapNotNull { candidate ->
                val mapped = CoordinateMapper.mapUciMove(candidate.uciMove, bounds, playerSide)
                    ?: return@mapNotNull null
                candidate to mapped
            }

        if (mappedPairs.isEmpty()) return

        // Z-order mandatory: Rank 3 first -> Rank 2 second -> Rank 1 topmost.
        val drawOrder = mappedPairs.sortedByDescending { it.first.rank }
        for ((candidate, mapped) in drawOrder) {
            val style = styleForRank(candidate.rank)
            drawMoveArrow(canvas, mapped, bounds, style)
        }

        // Compute badge placement giving Rank 1 priority for the prime corner slot,
        // then draw badges in Rank 3 -> Rank 2 -> Rank 1 Z-order.
        val badges = layoutBadgesWithoutOverlap(
            priorityOrder = mappedPairs.sortedBy { it.first.rank },
            bounds = bounds
        )
        for (badge in badges.sortedByDescending { it.rank }) {
            drawPillBadge(canvas, badge)
        }
    }

    private fun styleForRank(rank: Int): ArrowVisualStyle = when (rank) {
        1 -> rank1Style
        2 -> rank2Style
        else -> rank3Style
    }

    private fun drawMoveArrow(
        canvas: Canvas,
        mapped: MappedUciMove,
        bounds: BoardBounds,
        style: ArrowVisualStyle
    ) {
        val squareSize = min(bounds.squareWidth, bounds.squareHeight)
        val headLength = max(style.strokeWidthPx * 2.2f, min(squareSize * 0.36f, style.strokeWidthPx * 2.8f))
        val headHalfWidth = headLength * 0.56f

        val colorWithAlpha = Color.argb(
            style.alphaInt,
            Color.red(style.colorRgb),
            Color.green(style.colorRgb),
            Color.blue(style.colorRgb)
        )
        shaftPaint.color = colorWithAlpha
        shaftPaint.strokeWidth = style.strokeWidthPx
        headPaint.color = colorWithAlpha

        val from = mapped.fromPoint
        val to = mapped.toPoint
        val elbow = mapped.elbowPoint

        if (mapped.isKnightMove && elbow != null) {
            drawKnightArrow(canvas, from, elbow, to, squareSize, headLength, headHalfWidth)
        } else {
            drawStraightArrow(canvas, from, to, headLength, headHalfWidth)
        }
    }

    private fun drawStraightArrow(
        canvas: Canvas,
        from: ScreenPoint,
        to: ScreenPoint,
        headLength: Float,
        headHalfWidth: Float
    ) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (distance <= 1f) return

        val ux = dx / distance
        val uy = dy / distance

        val effectiveHeadLen = min(headLength, distance * 0.65f)
        val shaftEndX = to.x - ux * (effectiveHeadLen * 0.85f)
        val shaftEndY = to.y - uy * (effectiveHeadLen * 0.85f)

        reusablePath.reset()
        reusablePath.moveTo(from.x, from.y)
        reusablePath.lineTo(shaftEndX, shaftEndY)
        canvas.drawPath(reusablePath, shaftPaint)

        drawArrowHead(canvas, to.x, to.y, ux, uy, effectiveHeadLen, headHalfWidth)
    }

    private fun drawKnightArrow(
        canvas: Canvas,
        from: ScreenPoint,
        elbow: ScreenPoint,
        to: ScreenPoint,
        squareSize: Float,
        headLength: Float,
        headHalfWidth: Float
    ) {
        val v1x = from.x - elbow.x
        val v1y = from.y - elbow.y
        val len1 = hypot(v1x.toDouble(), v1y.toDouble()).toFloat()

        val v2x = to.x - elbow.x
        val v2y = to.y - elbow.y
        val len2 = hypot(v2x.toDouble(), v2y.toDouble()).toFloat()

        if (len1 <= 1f || len2 <= 1f) return

        // Unit vectors away from elbow along segment 1 (toward from) and segment 2 (toward to).
        val u1x = v1x / len1
        val u1y = v1y / len1
        val u2x = v2x / len2
        val u2y = v2y / len2

        val cornerRadius = min(squareSize * 0.30f, min(len1, len2) * 0.42f)
        val cornerStartX = elbow.x + u1x * cornerRadius
        val cornerStartY = elbow.y + u1y * cornerRadius
        val cornerEndX = elbow.x + u2x * cornerRadius
        val cornerEndY = elbow.y + u2y * cornerRadius

        val effectiveHeadLen = min(headLength, (len2 - cornerRadius).coerceAtLeast(headLength * 0.5f))
        val shaftEndX = to.x - u2x * (effectiveHeadLen * 0.85f)
        val shaftEndY = to.y - u2y * (effectiveHeadLen * 0.85f)

        reusablePath.reset()
        reusablePath.moveTo(from.x, from.y)
        reusablePath.lineTo(cornerStartX, cornerStartY)
        reusablePath.quadTo(elbow.x, elbow.y, cornerEndX, cornerEndY)
        reusablePath.lineTo(shaftEndX, shaftEndY)
        canvas.drawPath(reusablePath, shaftPaint)

        drawArrowHead(canvas, to.x, to.y, u2x, u2y, effectiveHeadLen, headHalfWidth)
    }

    private fun drawArrowHead(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        dirX: Float,
        dirY: Float,
        headLength: Float,
        headHalfWidth: Float
    ) {
        val baseX = tipX - dirX * headLength
        val baseY = tipY - dirY * headLength
        val perpX = -dirY
        val perpY = dirX

        val leftX = baseX + perpX * headHalfWidth
        val leftY = baseY + perpY * headHalfWidth
        val rightX = baseX - perpX * headHalfWidth
        val rightY = baseY - perpY * headHalfWidth

        reusableHeadPath.reset()
        reusableHeadPath.moveTo(tipX, tipY)
        reusableHeadPath.lineTo(leftX, leftY)
        reusableHeadPath.lineTo(rightX, rightY)
        reusableHeadPath.close()
        canvas.drawPath(reusableHeadPath, headPaint)
    }

    private fun layoutBadgesWithoutOverlap(
        priorityOrder: List<Pair<MoveCandidate, MappedUciMove>>,
        bounds: BoardBounds
    ): List<PreparedBadge> {
        val placedRects = mutableListOf<RectF>()
        val results = mutableListOf<PreparedBadge>()
        val padH = 6f * density
        val padV = 3f * density
        val margin = 3f * density
        val fm = badgeTextPaint.fontMetrics
        val badgeHeight = (fm.descent - fm.ascent) + padV * 2f

        val halfSqW = bounds.squareWidth * 0.5f
        val halfSqH = bounds.squareHeight * 0.5f
        val maxViewW = width.toFloat().coerceAtLeast(bounds.right)
        val maxViewH = height.toFloat().coerceAtLeast(bounds.bottom)

        for ((candidate, mapped) in priorityOrder) {
            val label = WinProbabilityCalculator.formatBadgeLabel(
                candidate.scoreCp,
                candidate.mateIn,
                candidate.winProbabilityPercent
            )
            val badgeWidth = max(badgeTextPaint.measureText(label) + padH * 2f, 34f * density)

            val dest = mapped.toPoint
            val sqLeft = dest.x - halfSqW
            val sqRight = dest.x + halfSqW
            val sqTop = dest.y - halfSqH
            val sqBottom = dest.y + halfSqH

            // Candidate anchor positions around the destination square:
            // Top-Right -> Bottom-Right -> Top-Left -> Bottom-Left -> Stacked offsets.
            val candidateSlots = listOf(
                Pair(sqRight - badgeWidth * 0.65f, sqTop - badgeHeight * 0.35f),
                Pair(sqRight - badgeWidth * 0.65f, sqBottom - badgeHeight * 0.65f),
                Pair(sqLeft - badgeWidth * 0.35f, sqTop - badgeHeight * 0.35f),
                Pair(sqLeft - badgeWidth * 0.35f, sqBottom - badgeHeight * 0.65f),
                Pair(dest.x - badgeWidth * 0.5f, sqTop - badgeHeight - margin),
                Pair(dest.x - badgeWidth * 0.5f, sqBottom + margin)
            )

            var chosenRect: RectF? = null
            for ((rawLeft, rawTop) in candidateSlots) {
                val rect = clampBadgeRect(rawLeft, rawTop, badgeWidth, badgeHeight, maxViewW, maxViewH, margin)
                if (placedRects.none { rectsOverlap(it, rect, margin) }) {
                    chosenRect = rect
                    break
                }
            }

            // Final fallback: shift downward until clear.
            if (chosenRect == null) {
                val baseLeft = (sqRight - badgeWidth * 0.65f)
                var shiftedTop = sqTop - badgeHeight * 0.35f
                repeat(4) {
                    val rect = clampBadgeRect(baseLeft, shiftedTop, badgeWidth, badgeHeight, maxViewW, maxViewH, margin)
                    if (chosenRect == null && placedRects.none { rectsOverlap(it, rect, margin) }) {
                        chosenRect = rect
                    }
                    shiftedTop += badgeHeight + margin
                }
                if (chosenRect == null) {
                    chosenRect = clampBadgeRect(baseLeft, shiftedTop, badgeWidth, badgeHeight, maxViewW, maxViewH, margin)
                }
            }

            placedRects.add(chosenRect)
            results.add(
                PreparedBadge(
                    rank = candidate.rank,
                    label = label,
                    borderColorRgb = styleForRank(candidate.rank).colorRgb,
                    rect = chosenRect
                )
            )
        }

        return results
    }

    private fun clampBadgeRect(
        rawLeft: Float,
        rawTop: Float,
        width: Float,
        height: Float,
        maxW: Float,
        maxH: Float,
        margin: Float
    ): RectF {
        val clampedLeft = rawLeft.coerceIn(margin, (maxW - width - margin).coerceAtLeast(margin))
        val clampedTop = rawTop.coerceIn(margin, (maxH - height - margin).coerceAtLeast(margin))
        return RectF(clampedLeft, clampedTop, clampedLeft + width, clampedTop + height)
    }

    private fun rectsOverlap(a: RectF, b: RectF, padding: Float): Boolean {
        return a.left - padding < b.right &&
            a.right + padding > b.left &&
            a.top - padding < b.bottom &&
            a.bottom + padding > b.top
    }

    private fun drawPillBadge(canvas: Canvas, badge: PreparedBadge) {
        val radius = badge.rect.height() / 2f
        canvas.drawRoundRect(badge.rect, radius, radius, badgeBgPaint)
        badgeBorderPaint.color = badge.borderColorRgb
        canvas.drawRoundRect(badge.rect, radius, radius, badgeBorderPaint)

        val fm = badgeTextPaint.fontMetrics
        val baselineY = badge.rect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(badge.label, badge.rect.centerX(), baselineY, badgeTextPaint)
    }

    companion object {
        /**
         * Creates WindowManager.LayoutParams complying with AGENTS.md 3.3 & 5.2:
         * TYPE_APPLICATION_OVERLAY + FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN.
         *
         * Caps window opacity at Android 12+'s `maximumObscuringOpacityForTouch` (typically 0.8f)
         * so InputDispatcher NEVER flags this full-screen overlay as an untrusted touch blocker.
         */
        fun createLayoutParams(context: Context? = null): WindowManager.LayoutParams {
            val safeAlpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context != null) {
                val inputManager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
                (inputManager?.maximumObscuringOpacityForTouch ?: 0.8f).coerceIn(0.5f, 0.8f)
            } else {
                0.8f
            }
            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = safeAlpha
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

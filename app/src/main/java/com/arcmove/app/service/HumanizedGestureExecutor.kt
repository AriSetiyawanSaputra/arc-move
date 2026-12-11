package com.arcmove.app.service

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import com.arcmove.app.util.ScreenPoint

/**
 * Android GestureDescription factory converting pure [PlannedGesture] data into
 * dispatchable [GestureDescription] strokes (tap-to-tap or quadratic Bezier smooth drag).
 */
object HumanizedGestureExecutor {

    fun buildSingleTap(point: ScreenPoint, durationMs: Long): GestureDescription {
        // Add a sub-pixel micro-move so zero-length Path strokes never trip OEM InputDispatcher quirks.
        val path = Path().apply {
            moveTo(point.x, point.y)
            lineTo(point.x + 0.5f, point.y + 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(35L))
        return GestureDescription.Builder()
            .addStroke(stroke)
            .build()
    }

    fun buildSmoothDrag(plan: PlannedGesture.SmoothDrag): GestureDescription {
        val path = Path().apply {
            moveTo(plan.fromPoint.x, plan.fromPoint.y)
            quadTo(
                plan.controlPoint.x,
                plan.controlPoint.y,
                plan.toPoint.x,
                plan.toPoint.y
            )
        }
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            plan.dragDurationMs.coerceAtLeast(60L)
        )
        return GestureDescription.Builder()
            .addStroke(stroke)
            .build()
    }
}

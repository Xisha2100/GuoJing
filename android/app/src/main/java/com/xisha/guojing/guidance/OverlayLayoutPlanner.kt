package com.xisha.guojing.guidance

import com.xisha.guojing.model.NormalizedTarget
import kotlin.math.hypot
import kotlin.math.min

data class PixelPoint(
    val x: Float,
    val y: Float,
)

data class PixelRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

data class OverlayLayout(
    val targetRect: PixelRect?,
    val cardRect: PixelRect,
    val arrowStart: PixelPoint?,
    val arrowEnd: PixelPoint?,
)

class OverlayLayoutPlanner {
    fun controlsAtTop(target: NormalizedTarget): Boolean = (target.top + target.bottom) / 2 > 0.5

    fun edgeMarginDp(width: Int, height: Int): Int = if (width > height) 12 else 20

    fun plan(
        screenWidth: Int,
        screenHeight: Int,
        targetBounds: NormalizedTarget?,
        density: Float,
        displayWidth: Int = screenWidth,
        displayHeight: Int = screenHeight,
        viewportLeft: Int = 0,
        viewportTop: Int = 0,
        contentHeight: Float = 180f * density,
        controlsHeight: Int = 0,
        minimumCardHeight: Float = 0f,
    ): OverlayLayout {
        require(screenWidth > 0 && screenHeight > 0 && displayWidth > 0 && displayHeight > 0)
        val margin = min(20f * density, screenWidth / 4f)
        val target = targetBounds?.toPixelRect(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            viewportLeft = viewportLeft,
            viewportTop = viewportTop,
            padding = 8f * density,
        )
        val atTop = targetBounds != null && controlsAtTop(targetBounds)
        val edge = (edgeMarginDp(screenWidth, screenHeight) * density +
            controlsHeight + if (controlsHeight > 0) 8f * density else 0f)
            .coerceAtMost(screenHeight * 0.5f)
        val space = when {
            target == null -> screenHeight.toFloat()
            atTop -> target.top
            else -> screenHeight - target.bottom
        } - edge - 10f * density
        val cap = min(screenHeight * 0.40f, space).coerceAtLeast(minimumCardHeight)
        val height = min(contentHeight, cap.coerceAtLeast(1f)).coerceAtMost(screenHeight - edge)
        val top = if (atTop) edge else screenHeight - edge - height
        val card = PixelRect(margin, top, screenWidth - margin, top + height)
        if (target == null) return OverlayLayout(null, card, null, null)
        val origin = PixelPoint(card.centerX, if (atTop) card.bottom else card.top)
        // Stop outside the highlighted control so its label remains legible.
        val end = PixelPoint(target.centerX, if (atTop) target.top - 6f * density else target.bottom + 6f * density)
        val gap = if (atTop) end.y - origin.y else origin.y - end.y
        if (gap < 18f * density) return OverlayLayout(target, card, null, null)
        val dx = origin.x - end.x
        val dy = origin.y - end.y
        val scale = min(1f, 72f * density / hypot(dx, dy))
        val start = PixelPoint(end.x + dx * scale, end.y + dy * scale)
        return OverlayLayout(target, card, start, end)
    }

    private fun NormalizedTarget.toPixelRect(
        screenWidth: Int,
        screenHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        viewportLeft: Int,
        viewportTop: Int,
        padding: Float,
    ): PixelRect = PixelRect(
        left = (left.toFloat() * displayWidth - viewportLeft - padding)
            .coerceIn(0f, screenWidth.toFloat()),
        top = (top.toFloat() * displayHeight - viewportTop - padding)
            .coerceIn(0f, screenHeight.toFloat()),
        right = (right.toFloat() * displayWidth - viewportLeft + padding)
            .coerceIn(0f, screenWidth.toFloat()),
        bottom = (bottom.toFloat() * displayHeight - viewportTop + padding)
            .coerceIn(0f, screenHeight.toFloat()),
    )
}

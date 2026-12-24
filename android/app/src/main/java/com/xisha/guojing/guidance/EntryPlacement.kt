package com.xisha.guojing.guidance

import kotlin.math.roundToInt

internal data class EntryPosition(val x: Int, val y: Int)

/** Only the edge and fraction of usable travel survive a resize. */
internal data class EntryDock(val right: Boolean = true, val vertical: Float = 0.42f)

internal class EntryArea(
    width: Int,
    height: Int,
    entryWidth: Int,
    entryHeight: Int,
    margin: Int,
) {
    private val horizontal = travel(width - entryWidth, margin)
    private val vertical = travel(height - entryHeight, margin)
    private val distance = vertical.last - vertical.first

    fun position(dock: EntryDock) = EntryPosition(
        if (dock.right) horizontal.last else horizontal.first,
        vertical.first + (distance * dock.vertical).roundToInt(),
    )

    fun move(dock: EntryDock, dx: Float, dy: Float): EntryPosition {
        val start = position(dock)
        return EntryPosition(
            (start.x + dx).roundToInt().coerceIn(horizontal),
            (start.y + dy).roundToInt().coerceIn(vertical),
        )
    }

    fun snap(point: EntryPosition, previous: EntryDock) = EntryDock(
        right = if (horizontal.first == horizontal.last) previous.right
            else point.x - horizontal.first >= horizontal.last - point.x,
        vertical = if (distance == 0) previous.vertical
            else (point.y - vertical.first).toFloat() / distance,
    )

    private fun travel(space: Int, margin: Int): IntRange {
        val available = space.coerceAtLeast(0)
        val edge = minOf(margin, available / 2)
        return edge..(available - edge)
    }
}

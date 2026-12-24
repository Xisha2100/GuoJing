package com.xisha.guojing.guidance

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat

/** Consumes only touches on our own entry. Standard accessibility clicks stay on the button. */
internal class EntryTouch(
    private val button: View,
    private val moveWindow: (EntryPosition) -> Unit,
) : View.OnTouchListener {
    private val slop = ViewConfiguration.get(button.context).scaledTouchSlop.toFloat()
    private var dock = EntryDock()
    private var area: EntryArea? = null
    private var down: PixelPoint? = null
    private var dragged = false

    init {
        button.setOnTouchListener(this)
        ViewCompat.addAccessibilityAction(button, "移到屏幕另一边") { _, _ ->
            val bounds = area ?: return@addAccessibilityAction false
            if (down != null) return@addAccessibilityAction false
            dock = dock.copy(right = !dock.right)
            moveWindow(bounds.position(dock))
            true
        }
    }

    fun place(bounds: EntryArea): EntryPosition {
        clearPress()
        area = bounds
        return bounds.position(dock)
    }

    fun hide() {
        clearPress()
        area = null
    }

    override fun onTouch(view: View, event: MotionEvent): Boolean {
        val bounds = area ?: return true
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1) {
            down = PixelPoint(event.rawX, event.rawY)
            dragged = false
            button.isPressed = true
            return true
        }
        val start = down ?: return true
        if (event.pointerCount != 1 ||
            (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP)
        ) {
            if (dragged) moveWindow(bounds.position(dock))
            clearPress()
            return true
        }

        // Window coordinates change with every move. Convert batched samples to screen space
        // too, so an excursion past touch slop cannot turn into a tap on the return trip.
        val dx = event.rawX - start.x
        val dy = event.rawY - start.y
        if (!dragged) {
            dragged = beyondSlop(dx, dy) || (0 until event.historySize).any {
                beyondSlop(event.getHistoricalX(it) - event.x + dx, event.getHistoricalY(it) - event.y + dy)
            }
        }
        if (dragged) {
            button.isPressed = false
            val point = bounds.move(dock, dx, dy)
            if (action == MotionEvent.ACTION_UP) {
                dock = bounds.snap(point, dock)
                clearPress()
                moveWindow(bounds.position(dock))
            } else {
                moveWindow(point)
            }
        } else if (action == MotionEvent.ACTION_UP) {
            clearPress()
            view.performClick()
        }
        return true
    }

    private fun beyondSlop(dx: Float, dy: Float) = dx * dx + dy * dy > slop * slop

    private fun clearPress() {
        down = null
        dragged = false
        button.isPressed = false
    }
}

package com.xisha.guojing.guidance

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.view.isVisible

class AccessibilityGuidanceOverlayController(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val planner = OverlayLayoutPlanner()
    private val instructionView = GuidanceOverlayView(context)
    private val controls = ControlView(context).apply {
        onNextText = instructionView::nextPage
        onEnlargedChanged = { instructionView.enlarged = it }
    }
    private var instructionAttached = false
    private var controlsAttached = false
    private var current: OverlayPresentation = OverlayPresentation.Hidden
    private val entryTouch = EntryTouch(controls.entry, ::moveEntry)

    init {
        controls.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            instructionView.controlsHeight = view.height
        }
        instructionView.onOverflowChanged = controls::showPaging
    }

    fun setSpeechAvailable(available: Boolean) {
        if (controls.speechAvailable == available) return
        if (!available) instructionView.stopScroll()
        controls.speechAvailable = available
    }

    fun showSpeechRange(start: Int, end: Int) {
        if (!controls.speechAvailable) return
        when (current) {
            is OverlayPresentation.Guidance -> instructionView.follow(start)
            is OverlayPresentation.Completed, is OverlayPresentation.Retry -> controls.followStatus(start, end)
            else -> Unit
        }
    }

    fun present(value: OverlayPresentation, actions: OverlayActions) {
        if (current == value && controlsAttached && controls.isVisible) return
        if (value is OverlayPresentation.Hidden) {
            hide()
            return
        }
        entryTouch.hide()
        current = value
        controls.bind(value, actions)
        controls.visibility = View.VISIBLE
        val params = controlLayoutParams(value)
        if (value is OverlayPresentation.Guidance) {
            if (instructionView.guidance != value) controls.showPaging(false)
            controls.measure(
                View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            instructionView.controlsHeight = controls.measuredHeight
            instructionView.guidance = value
            attachInstruction()
            instructionView.visibility = View.VISIBLE
        } else {
            instructionView.visibility = View.GONE
            instructionView.guidance = null
        }
        if (!controlsAttached) {
            windowManager.addView(controls, params)
            controlsAttached = true
        } else {
            windowManager.updateViewLayout(controls, params)
        }
    }

    fun temporarilyHide() {
        controls.stopWaiting()
        entryTouch.hide()
        instructionView.stopScroll()
        instructionView.visibility = View.GONE
        controls.visibility = View.GONE
    }

    fun hide() {
        controls.stopWaiting()
        entryTouch.hide()
        current = OverlayPresentation.Hidden
        instructionView.guidance = null
        if (instructionAttached) {
            windowManager.removeView(instructionView)
            instructionAttached = false
        }
        if (controlsAttached) {
            windowManager.removeView(controls)
            controlsAttached = false
        }
    }

    private fun attachInstruction() {
        if (instructionAttached) return
        windowManager.addView(
            instructionView,
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                title = "老牌子视觉指引"
            },
        )
        instructionAttached = true
    }

    private fun moveEntry(position: EntryPosition) {
        if (current != OverlayPresentation.Entry || !controlsAttached || !controls.isVisible) return
        val params = controls.layoutParams as WindowManager.LayoutParams
        if (params.x == position.x && params.y == position.y) return
        params.x = position.x
        params.y = position.y
        windowManager.updateViewLayout(controls, params)
    }

    private fun entryPosition(width: Int, height: Int): EntryPosition {
        controls.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST),
        )
        return entryTouch.place(
            EntryArea(width, height, controls.measuredWidth, controls.measuredHeight, dp(10)),
        )
    }

    @SuppressLint("RtlHardcoded") // Raw pointer coordinates start at the physical left in both directions.
    private fun controlLayoutParams(value: OverlayPresentation): WindowManager.LayoutParams {
        val metrics = windowManager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsets(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout(),
        )
        val availableWidth = metrics.bounds.width() - insets.left - insets.right
        val availableHeight = metrics.bounds.height() - insets.top - insets.bottom
        val atTop = value is OverlayPresentation.Guidance && planner.controlsAtTop(value.target)
        val entry = value == OverlayPresentation.Entry
        val width = if (entry) WindowManager.LayoutParams.WRAP_CONTENT
            else (availableWidth - dp(32)).coerceIn(1, dp(440))
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (entry) {
                val position = entryPosition(availableWidth, availableHeight)
                gravity = Gravity.TOP or Gravity.LEFT
                x = position.x
                y = position.y
            } else {
                gravity = Gravity.CENTER_HORIZONTAL or if (atTop) Gravity.TOP else Gravity.BOTTOM
                y = dp(planner.edgeMarginDp(availableWidth, availableHeight))
            }
            title = "老牌子操作按钮"
        }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}

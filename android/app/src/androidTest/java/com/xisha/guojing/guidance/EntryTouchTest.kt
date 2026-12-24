package com.xisha.guojing.guidance

import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryTouchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun small_jitter_and_accessibility_clicks_still_open_help_once_each() {
        instrumentation.runOnMainSync {
            val entry = Fixture()
            entry.touch(MotionEvent.ACTION_DOWN)
            entry.touch(MotionEvent.ACTION_MOVE, 1f)
            entry.touch(MotionEvent.ACTION_UP, 1f)
            assertEquals(1, entry.clicks)
            assertTrue(entry.moves.isEmpty())
            entry.button.performClick()
            assertEquals(2, entry.clicks)
        }
    }

    @Test
    fun crossing_touch_slop_never_opens_help_even_when_returning_or_only_seen_on_release() {
        instrumentation.runOnMainSync {
            val entry = Fixture()
            entry.touch(MotionEvent.ACTION_DOWN)
            entry.touch(MotionEvent.ACTION_MOVE, -entry.drag)
            entry.touch(MotionEvent.ACTION_UP)
            assertEquals(290, entry.moves.last().x)
            entry.touch(MotionEvent.ACTION_DOWN)
            entry.touch(MotionEvent.ACTION_UP, -280f)
            assertEquals(10, entry.moves.last().x)
            assertEquals(0, entry.clicks)
        }
    }

    @Test
    fun cancellation_hiding_and_rotation_drop_the_pending_tap_and_restore_the_dock() {
        instrumentation.runOnMainSync {
            val entry = Fixture()
            entry.touch(MotionEvent.ACTION_DOWN)
            entry.touch(MotionEvent.ACTION_MOVE, -280f)
            entry.touch(MotionEvent.ACTION_CANCEL)
            entry.touch(MotionEvent.ACTION_UP)
            assertEquals(290, entry.moves.last().x)
            entry.touch(MotionEvent.ACTION_DOWN)
            entry.handler.hide()
            entry.touch(MotionEvent.ACTION_UP)
            entry.handler.place(entry.area)
            entry.touch(MotionEvent.ACTION_DOWN)
            val restored = entry.handler.place(EntryArea(800, 400, 100, 60, 10))
            entry.touch(MotionEvent.ACTION_UP)
            assertEquals(690, restored.x)
            assertEquals(0, entry.clicks)
        }
    }

    private class Fixture {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val controls = ControlView(context)
        val button = controls.entry
        val area = EntryArea(400, 800, 100, 60, 10)
        val drag = ViewConfiguration.get(context).scaledTouchSlop + 1f
        val moves = mutableListOf<EntryPosition>()
        val handler = EntryTouch(button) { moves += it }
        var clicks = 0

        init {
            controls.bind(OverlayPresentation.Entry, object : OverlayActions {
                override fun onPrimaryAction() { clicks++ }
                override fun onReplay() = Unit
                override fun onEndSession() = Unit
            })
            handler.place(area)
        }

        fun touch(action: Int, dx: Float = 0f) {
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, action, 40f + dx, 20f, 0)
            try {
                button.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }
}

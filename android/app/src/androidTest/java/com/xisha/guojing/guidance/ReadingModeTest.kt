package com.xisha.guojing.guidance

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.xisha.guojing.model.NormalizedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingModeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val text = "请点右上角的设置按钮，先看清名称再操作。".repeat(20).take(300)
    private val actions = object : OverlayActions {
        val events = mutableListOf<String>()
        override fun onPrimaryAction() { events += "primary" }
        override fun onReplay() { events += "replay" }
        override fun onEndSession() { events += "end" }
    }

    @Test
    fun magnification_and_paging_preserve_the_instruction_without_requesting_another_action() {
        val image = Bitmap.createBitmap(context.dp(380), context.dp(720), Bitmap.Config.ARGB_8888)
        val guidance = OverlayPresentation.Guidance(
            "example.app", 2, text, NormalizedTarget(0.75, 0.1, 0.9, 0.16), image.width, image.height, 0,
        )
        lateinit var view: GuidanceOverlayView
        lateinit var controls: ControlView
        var originalSize = 0f
        instrumentation.runOnMainSync {
            view = GuidanceOverlayView(context)
            controls = ControlView(context).apply {
                onNextText = view::nextPage
                onEnlargedChanged = { view.enlarged = it }
                bind(guidance, actions)
            }
            view.guidance = guidance
            view.layout(0, 0, image.width, image.height)
            view.draw(Canvas(image))
            originalSize = view.bodyLayout!!.paint.textSize
            controls.speechAvailable = false
            controls.button("放大").performClick()
            view.draw(Canvas(image))
            val large = view.bodyLayout!!
            assertTrue(large.paint.textSize > originalSize)
            assertEquals(text, large.text.toString())
            assertTrue(large.height > view.viewportHeight)
            view.draw(Canvas(image))
            assertSame(large, view.bodyLayout)
            controls.showPaging(true)
            controls.button("后文").performClick()
        }
        SystemClock.sleep(350)
        instrumentation.runOnMainSync {
            assertTrue(view.scrollYText > 0f)
            val large = view.bodyLayout!!
            val first = large.getLineStart(large.getLineForVertical(view.scrollYText.toInt()))
            controls.button("还原").performClick()
            view.draw(Canvas(image))
            val normal = view.bodyLayout!!
            assertEquals(originalSize, normal.paint.textSize, 0.1f)
            assertEquals(text, normal.text.toString())
            assertEquals(normal.getLineTop(normal.getLineForOffset(first)), view.scrollYText.toInt())
            controls.button("放大").performClick()
            controls.speechAvailable = true
            view.draw(Canvas(image))
            assertEquals(originalSize, view.bodyLayout!!.paint.textSize, 0.1f)
            assertTrue(actions.events.isEmpty())
            controls.button("重播").performClick()
            assertEquals(listOf("replay"), actions.events)
        }
        image.recycle()
    }

    @Test
    fun large_text_uses_the_free_edge_when_controls_leave_no_room_beside_the_target() {
        instrumentation.runOnMainSync {
            val config = Configuration(context.resources.configuration).apply { fontScale = 2f }
            val scaled = context.createConfigurationContext(config)
            val width = scaled.dp(720)
            val height = scaled.dp(320)
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val view = GuidanceOverlayView(scaled)
            view.controlsHeight = scaled.dp(100)
            view.guidance = OverlayPresentation.Guidance(
                "example.app", 3, text, NormalizedTarget(0.43, 0.45, 0.57, 0.55), width, height, 0,
            )
            view.enlarged = true
            view.layout(0, 0, width, height)
            view.draw(Canvas(image))
            val body = view.bodyLayout!!
            assertEquals(text, body.text.toString())
            assertTrue(view.viewportHeight + 1f >= body.getLineBottom(0))
            // The transparent highlight must remain visible over the center of the target.
            assertTrue(Color.alpha(image.getPixel(width / 2, height / 2)) in 1..254)
            image.recycle()
        }
    }

    @Test
    fun long_completion_and_stop_messages_can_be_enlarged_and_paged_locally() {
        instrumentation.runOnMainSync {
            val controls = ControlView(context).apply { speechAvailable = false }
            for (value in listOf(
                OverlayPresentation.Completed("example.app", text),
                OverlayPresentation.Retry("example.app", text, RecoveryAction.Stop),
            )) {
                controls.bind(value, actions)
                controls.measureAndLayout()
                val status = controls.textView(text)
                val original = status.textSize
                controls.button("放大").performClick()
                controls.measureAndLayout()
                assertTrue(status.textSize > original)
                assertEquals(text, status.text.toString())
                controls.button("后文").performClick()
                controls.button("还原").performClick()
                assertEquals(original, status.textSize, 0.1f)
                assertTrue(actions.events.isEmpty())
            }
        }
    }

    private fun ControlView.measureAndLayout() {
        measure(View.MeasureSpec.makeMeasureSpec(context.dp(320), View.MeasureSpec.EXACTLY), 0)
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun View.button(label: String) = textView(label) as Button

    private fun View.textView(label: String): TextView {
        val matches = arrayListOf<View>()
        findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<TextView>().single { it.text.toString() == label }
    }
}

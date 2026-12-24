package com.xisha.guojing.guidance

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import com.xisha.guojing.model.NormalizedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayControlsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun entry_is_compact_and_guidance_only_dispatches_the_selected_action() {
        instrumentation.runOnMainSync {
            val events = mutableListOf<String>()
            val actions = object : OverlayActions {
                override fun onPrimaryAction() { events += "primary" }
                override fun onReplay() { events += "replay" }
                override fun onEndSession() { events += "end" }
            }
            val controls = ControlView(context).apply { onNextText = { events += "page" } }
            controls.bind(OverlayPresentation.Entry, actions)
            controls.measure(0, 0)
            assertTrue(controls.measuredWidth in context.dp(48)..context.dp(165))
            controls.button("帮我").performClick()
            val guidance = OverlayPresentation.Guidance(
                "test.app", 2, "点右上角的设置图标，打开个人设置。",
                NormalizedTarget(0.78, 0.08, 0.94, 0.15), 1080, 2400, 0,
            )
            controls.bind(guidance, actions)
            controls.showPaging(true)
            controls.measureForPreview(1000)
            controls.button("后文").performClick()
            controls.button("重播").performClick()
            controls.button("下一步").performClick()
            controls.button("结束").performClick()
            assertEquals(listOf("primary", "page", "replay", "primary", "end"), events)
            controls.showPaging(false)
            controls.measureForPreview(1000)
            val layer = GuidanceOverlayView(context)
            layer.controlsHeight = controls.height
            layer.guidance = guidance
            layer.layout(0, 0, 1080, 2400)
            val image = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.drawColor(0xFFEEECE8.toInt())
            layer.draw(canvas)
            canvas.translate(40f, (2400 - context.dp(20) - controls.height).toFloat())
            controls.draw(canvas)
            save(image, "guidance-controls.png")
        }
    }

    @Test
    fun each_new_screen_needs_confirmation_and_finishing_only_dismisses_the_guidance() {
        instrumentation.runOnMainSync {
            val events = mutableListOf<String>()
            val actions = object : OverlayActions {
                override fun onPrimaryAction() { events += "upload" }
                override fun onReplay() { events += "replay" }
                override fun onEndSession() { events += "end" }
            }
            val controls = ControlView(context)
            fun visible(text: String): Boolean = arrayListOf<View>().also {
                controls.findViewsWithText(it, text, View.FIND_VIEWS_WITH_TEXT)
            }.any { it.visibility == View.VISIBLE }

            controls.bind(OverlayPresentation.Ready("test.app", afterStep = true), actions)
            assertTrue(visible("直接结束"))
            assertTrue(visible("上传截图"))
            assertFalse(visible("test.app"))
            assertTrue(events.isEmpty())
            controls.button("结束").performClick()
            controls.bind(OverlayPresentation.Ready("test.app", afterStep = false), actions)
            assertTrue(visible("继续上次"))
            controls.button("下一步").performClick()
            controls.bind(OverlayPresentation.Completed("test.app", "已找到搜索框。"), actions)
            assertTrue(visible("不会再截图"))
            assertFalse(visible("下一步"))
            controls.button("完成").performClick()
            controls.bind(OverlayPresentation.Entry, actions)
            assertFalse(visible("不会再截图"))
            assertEquals(listOf("end", "upload", "end"), events)
        }
    }

    @Test
    fun risk_stop_can_only_end_or_replay_while_lookup_and_capture_have_distinct_labels() {
        instrumentation.runOnMainSync {
            val events = mutableListOf<String>()
            val actions = object : OverlayActions {
                override fun onPrimaryAction() { events += "primary" }
                override fun onReplay() { events += "replay" }
                override fun onEndSession() { events += "end" }
            }
            val controls = ControlView(context)
            controls.bind(OverlayPresentation.Retry("test.app", "稍后可以查一次", RecoveryAction.LookUp), actions)
            controls.button("查结果").performClick()
            controls.bind(OverlayPresentation.Retry("test.app", "没查到上次的结果。"), actions)
            controls.button("重新截图").performClick()
            controls.bind(OverlayPresentation.Retry(
                "test.app", com.xisha.guojing.session.SessionStop.Safety.message, RecoveryAction.Stop,
            ), actions)
            controls.measureForPreview(960)
            val image = Bitmap.createBitmap(controls.width, controls.height, Bitmap.Config.ARGB_8888)
            controls.draw(Canvas(image))
            save(image, "safety-stop.png")
            controls.button("重播").performClick()
            controls.button("结束指引").performClick()
            assertEquals(listOf("primary", "primary", "replay", "end"), events)
        }
    }

    @Test
    fun goal_input_requires_explicit_nonblank_confirmation_and_supports_cancellation() {
        instrumentation.runOnMainSync {
            val submitted = mutableListOf<String>()
            var cancellations = 0
            val panel = GoalInputView(context)
            panel.bind("示例应用", { cancellations++ }) { submitted += it }
            panel.measureForPreview(970)
            val confirm = panel.button("开始指引")
            assertFalse(confirm.isEnabled)
            panel.input.setText("  ")
            assertFalse(confirm.isEnabled)
            panel.input.setText("  找到扫一扫  ")
            panel.measureForPreview(970)
            val image = Bitmap.createBitmap(panel.width, panel.height, Bitmap.Config.ARGB_8888)
            panel.draw(Canvas(image))
            save(image, "goal-input.png")
            assertTrue(confirm.isEnabled)
            assertTrue(submitted.isEmpty())
            confirm.performClick()
            assertEquals(listOf("找到扫一扫"), submitted)
            panel.input.setText("测".repeat(550))
            assertEquals(500, panel.input.length())
            panel.button("取消").performClick()
            assertEquals(1, cancellations)
            assertEquals(1, submitted.size)
        }
    }

    private fun View.button(label: String): Button {
        val matches = arrayListOf<View>()
        findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<Button>().single { it.text == label }
    }

    private fun View.measureForPreview(width: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), 0)
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun save(bitmap: Bitmap, name: String) {
        context.openFileOutput(name, 0).use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
        bitmap.recycle()
    }
}

package com.xisha.guojing.guidance

import android.content.res.Configuration
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.xisha.guojing.model.goalSafetyWarning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalInputViewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun tapping_a_suggestion_only_fills_the_editor_and_can_be_corrected_before_confirmation() {
        instrumentation.runOnMainSync {
            val submitted = mutableListOf<String>()
            val panel = GoalInputView(context)
            panel.bind("示例应用", {}) { submitted += it }
            panel.requestFocus()
            assertFalse(panel.input.hasFocus())
            val scan = panel.button("找到扫一扫")
            val enlarge = panel.button("调大字体")
            val confirm = panel.button("开始指引")
            scan.performClick()
            assertEquals("找到扫一扫", panel.input.text.toString())
            assertTrue(scan.isSelected)
            assertFalse(panel.input.hasFocus())
            assertTrue(confirm.isEnabled)
            enlarge.performClick()
            assertEquals("调大字体", panel.input.text.toString())
            assertTrue(enlarge.isSelected)
            assertFalse(scan.isSelected)
            panel.input.append("和行距")
            assertFalse(enlarge.isSelected)
            assertTrue(panel.matchingViews("找到设置").isEmpty())
            assertTrue(submitted.isEmpty())
            confirm.performClick()
            assertEquals(listOf("调大字体和行距"), submitted)
            panel.input.text.clear()
            assertTrue(panel.button("找到设置").isEnabled)
            assertFalse(confirm.isEnabled)
        }
    }

    @Test
    fun risky_goal_stays_local_and_can_be_edited_or_cancelled() {
        instrumentation.runOnMainSync {
            val submitted = mutableListOf<String>()
            var cancellations = 0
            val panel = GoalInputView(context)
            panel.bind("示例应用", { cancellations++ }) { submitted += it }
            val confirm = panel.button("开始指引")
            val goal = "给对方转账"
            panel.input.setText(goal)
            val warning = requireNotNull(goalSafetyWarning(goal))
            assertTrue(panel.matchingViews(warning).single() is TextView)
            assertFalse(confirm.isEnabled)
            confirm.performClick()
            assertTrue(submitted.isEmpty())
            panel.input.setText("查看收藏")
            assertTrue(panel.matchingViews("上传当前截图").isNotEmpty())
            assertTrue(confirm.isEnabled)
            panel.input.setText(goal)
            panel.button("取消").performClick()
            assertEquals(1, cancellations)
            assertTrue(submitted.isEmpty())
        }
    }

    @Test
    fun an_invitation_paste_cannot_replace_a_draft_or_submit_and_can_be_corrected() {
        instrumentation.runOnMainSync {
            val submitted = mutableListOf<String>()
            val panel = GoalInputView(context)
            panel.bind("示例应用", {}) { submitted += it }
            val confirm = panel.button("开始指引")
            val code = "example_".repeat(5)
            panel.input.text.append(code)
            assertTrue(panel.input.text.isEmpty())
            assertTrue(panel.matchingViews("没有发送").isNotEmpty())
            assertFalse(confirm.isEnabled)
            panel.input.setText("我的草稿")
            panel.input.text.replace(0, 4, code)
            assertEquals("我的草稿", panel.input.text.toString())
            assertFalse(confirm.isEnabled)
            confirm.performClick()
            assertTrue(submitted.isEmpty())
            panel.button("清空重选").performClick()
            assertTrue(panel.input.text.isEmpty())
            panel.button("找到搜索框").performClick()
            assertTrue(confirm.isEnabled)
            assertTrue(panel.matchingViews("上传当前截图").isNotEmpty())
            assertTrue(submitted.isEmpty())
            confirm.performClick()
            assertEquals(listOf("找到搜索框"), submitted)
        }
    }

    @Test
    fun large_text_on_a_narrow_screen_keeps_choices_scrollable_and_notice_above_actions() {
        instrumentation.runOnMainSync {
            val config = Configuration(context.resources.configuration).apply { fontScale = 2f }
            val large = context.createConfigurationContext(config)
            val panel = GoalInputView(large)
            panel.bind("示例应用", {}) {}
            panel.button("找到搜索框").performClick()
            val narrow = View.MeasureSpec.makeMeasureSpec(large.dp(284), View.MeasureSpec.EXACTLY)
            val short = View.MeasureSpec.makeMeasureSpec(large.dp(320), View.MeasureSpec.AT_MOST)
            panel.measure(narrow, short)
            panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            val body = panel.getChildAt(0) as ScrollView
            val notice = panel.matchingViews("上传当前截图").single() as TextView
            val actions = panel.button("开始指引").parent as View
            assertTrue(body.height > 0 && body.canScrollVertically(1))
            assertTrue(body.bottom <= notice.top && notice.bottom <= actions.top)
            assertTrue(actions.bottom <= panel.height)
            for (label in listOf("找到扫一扫", "调大字体", "找到设置", "找到搜索框", "取消", "开始指引")) {
                val button = panel.button(label)
                assertTrue(label, button.width >= large.dp(48) && button.height >= large.dp(48))
                val textHeight = button.height - button.compoundPaddingTop - button.compoundPaddingBottom
                assertTrue(label, checkNotNull(button.layout).height <= textHeight)
            }
            panel.input.setText("给对方转账")
            panel.measure(narrow, short)
            panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            assertTrue(body.height >= large.dp(48))
            assertTrue(notice.bottom <= actions.top && actions.bottom <= panel.height)
        }
    }

    private fun View.matchingViews(text: String): List<View> = arrayListOf<View>().also {
        findViewsWithText(it, text, View.FIND_VIEWS_WITH_TEXT)
    }

    private fun View.button(label: String) = matchingViews(label).filterIsInstance<Button>().single()
}

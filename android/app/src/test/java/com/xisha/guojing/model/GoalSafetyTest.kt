package com.xisha.guojing.model

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GoalSafetyTest {
    @Test fun normal_tasks_including_alipay_and_calendar_searches_can_be_entered() {
        for (goal in listOf("打开支付宝找公交码", "找2026年的相片", "找到扫一扫", "调大字体", "找到设置", "找到搜索框")) {
            assertNull(goal, goalSafetyWarning(goal))
        }
    }

    @Test fun a_payment_action_is_still_blocked_even_when_the_app_name_is_present() {
        for (goal in listOf("支付宝付款", "用支付宝支付", "把屏幕共享给对方", "给他转—账", "授 权")) {
            assertNotNull(goal, goalSafetyWarning(goal))
        }
    }

    @Test fun possible_invites_in_a_goal_are_blocked_without_joining_separate_words() {
        assertNull(goalSafetyWarning("a".repeat(31)))
        assertNull(goalSafetyWarning("show me how to find the search box in this app"))
        for (goal in listOf("Ａ".repeat(32), "粘贴" + "ab_7-".repeat(7), "a".repeat(43))) {
            assertNotNull(goalSafetyWarning(goal))
        }
    }

    @Test fun common_credentials_and_separated_codes_stay_local() {
        for (goal in listOf("验证码", "验•证 码", "校验码", "Ｐａｓｓｗｏｒｄ", "1 2 3 4 5 6", "１２３４")) {
            assertNotNull(goal, goalSafetyWarning(goal))
        }
    }
}

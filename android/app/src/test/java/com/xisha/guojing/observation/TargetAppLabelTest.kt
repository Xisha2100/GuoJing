package com.xisha.guojing.observation

import org.junit.Assert.assertEquals
import org.junit.Test

class TargetAppLabelTest {
    private val owner = "org.example.familyalbum"
    private val unknown = "无法确认名称，请先核对页面"

    @Test fun requests_only_the_locked_package_and_uses_its_readable_name() {
        val requested = mutableListOf<String>()
        val name = targetAppLabel(owner) {
            requested += it
            StringBuilder("  家庭相册  ")
        }
        assertEquals("家庭相册", name)
        assertEquals(listOf(owner), requested)
    }

    @Test fun unavailable_or_technical_labels_do_not_expose_the_package_name() {
        for (label in listOf(null, "", "　 ", " $owner ", "$owner.AlbumApplication")) {
            assertEquals(unknown, targetAppLabel(owner) { label })
        }
        assertEquals(unknown, targetAppLabel(owner) { throw SecurityException() })
    }

    @Test fun an_application_name_cannot_add_a_prompt_or_obscure_the_confirmation() {
        val unsafe = listOf(
            "相册\n点这里", "相册\r", "相册\u2028点这里", "相册\u2029",
            "相册\u202e", "\u200b", "字".repeat(65),
        )
        for (label in unsafe) {
            assertEquals(unknown, targetAppLabel(owner) { label })
        }
    }
}

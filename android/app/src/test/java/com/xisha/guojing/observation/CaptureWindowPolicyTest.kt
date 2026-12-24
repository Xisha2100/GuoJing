package com.xisha.guojing.observation

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureWindowPolicyTest {
    private val target = CaptureWindow(
        WindowKind.Application, id = 10, owner = "photos", foreground = true, coversContent = true,
    )
    private val other = CaptureWindow(WindowKind.Application, id = 11, owner = "chat")
    private val controls = CaptureWindow(WindowKind.AccessibilityOverlay, id = 12, owner = "guide")
    private val statusBar = CaptureWindow(WindowKind.System, id = 13, overlapsContent = false)

    private fun assess(
        vararg windows: CaptureWindow,
        keyboard: Boolean = false,
        locked: Boolean = false,
        targetId: Int? = target.id,
    ) = CaptureWindowPolicy.assess(windows.toList(), "photos", targetId, "guide", keyboard, locked)

    @Test fun full_screen_with_own_controls_and_system_bars_is_ready() {
        assertEquals(CaptureReadiness.Ready, assess(statusBar, controls, target))
        assertEquals(CaptureReadiness.Ready, assess(controls, target, targetId = null))
    }

    @Test fun keyboard_waits_but_controls_do_not_block_once_it_closes() {
        assertEquals(CaptureReadiness.Waiting, assess(controls, target, keyboard = true))
        assertEquals(CaptureReadiness.Ready, assess(controls, target))
        assertEquals(CaptureReadiness.Waiting, assess(controls, target, locked = true))
    }

    @Test fun same_app_dialog_can_cover_a_full_screen_activity() {
        val dialog = target.copy(coversContent = false)
        val behind = target.copy(id = 7, foreground = false)
        assertEquals(CaptureReadiness.Ready, assess(dialog, behind))
        assertEquals(CaptureReadiness.Unsafe, assess(dialog))
        assertEquals(CaptureReadiness.Unsafe, assess(dialog, behind.copy(owner = "chat")))
    }

    @Test fun unfocused_or_unidentified_second_app_never_enters_the_capture() {
        assertEquals(CaptureReadiness.Unsafe, assess(target, other))
        assertEquals(CaptureReadiness.Unsafe, assess(other.copy(owner = null), target))
        assertEquals(CaptureReadiness.Unsafe, assess(target, controls.copy(kind = WindowKind.Application)))
    }

    @Test fun split_screen_and_picture_in_picture_are_blocked_even_for_the_same_app() {
        val half = target.copy(coversContent = false)
        val divider = CaptureWindow(WindowKind.SplitDivider, id = 14)
        assertEquals(CaptureReadiness.Unsafe, assess(half, half.copy(id = 4, foreground = false)))
        assertEquals(CaptureReadiness.Unsafe, assess(target, divider))
        assertEquals(CaptureReadiness.Unsafe, assess(target.copy(pictureInPicture = true)))
        assertEquals(CaptureReadiness.Unsafe, assess(target, other.copy(pictureInPicture = true)))
    }

    @Test fun a_foreign_overlay_or_an_expanded_notification_invalidates_a_previous_check() {
        assertEquals(CaptureReadiness.Ready, assess(target, controls, statusBar))
        assertEquals(CaptureReadiness.Unsafe, assess(target, controls.copy(owner = "chat")))
        assertEquals(CaptureReadiness.Unsafe, assess(target, controls.copy(owner = null)))
        assertEquals(CaptureReadiness.Unsafe, assess(target, statusBar.copy(overlapsContent = true)))
    }

    @Test fun only_a_compact_inactive_system_shortcut_at_the_edge_qualifies() {
        fun shortcut(
            owner: String? = "com.android.systemui",
            active: Boolean = false,
            edge: Boolean = true,
            width: Float = 48f,
            height: Float = 48f,
        ) = CaptureWindowPolicy.isSystemShortcut(owner, active, edge, width, height)

        assertEquals(true, shortcut())
        assertEquals(false, shortcut(owner = null))
        assertEquals(false, shortcut(owner = "other.app"))
        assertEquals(false, shortcut(active = true))
        assertEquals(false, shortcut(edge = false))
        assertEquals(false, shortcut(width = 60f))
        assertEquals(false, shortcut(width = 160f, height = 160f))
    }

    @Test fun missing_or_changed_target_never_becomes_ready() {
        assertEquals(CaptureReadiness.Waiting, assess())
        assertEquals(CaptureReadiness.Waiting, assess(target.copy(owner = null)))
        assertEquals(CaptureReadiness.Waiting, assess(target.copy(foreground = false)))
        assertEquals(CaptureReadiness.Waiting, assess(target.copy(id = 17)))
        assertEquals(CaptureReadiness.Waiting, assess(other.copy(foreground = true), target))
    }
}

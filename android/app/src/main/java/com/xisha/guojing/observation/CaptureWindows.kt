package com.xisha.guojing.observation

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo

/** Read one fresh default-display window list per check. Never inspect node text or descendants. */
internal fun AccessibilityService.captureReadiness(
    targetPackage: String,
    targetWindowId: Int?,
    inputOpen: Boolean,
): CaptureReadiness {
    val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
    val visible = if (locked || inputOpen) emptyList() else windows
    val inputVisible = inputOpen || visible.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    // Polling a closing keyboard should never require fetching any window roots.
    val metadata = if (inputVisible || visible.isEmpty()) emptyList() else windowMetadata(visible)
    return CaptureWindowPolicy.assess(metadata, targetPackage, targetWindowId, packageName, inputVisible, locked)
}

private fun AccessibilityService.windowMetadata(visible: List<AccessibilityWindowInfo>): List<CaptureWindow> {
    val metrics = getSystemService(WindowManager::class.java).currentWindowMetrics
    val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
    )
    val content = Rect(metrics.bounds).apply {
        left += insets.left
        top += insets.top
        right -= insets.right
        bottom -= insets.bottom
    }
    if (content.isEmpty) return emptyList()

    val region = Region()
    return visible.mapNotNull { window ->
        // System magnification mirrors the underlying content and adds no other app.
        if (Build.VERSION.SDK_INT >= 33 &&
            window.type == AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY
        ) return@mapNotNull null
        val kind = when (window.type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> WindowKind.Application
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowKind.AccessibilityOverlay
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowKind.SplitDivider
            else -> WindowKind.System
        }
        window.getRegionInScreen(region)
        val bounds = region.bounds
        val overlaps = region.isEmpty || region.op(content, Region.Op.INTERSECT)
        val owner = when (kind) {
            WindowKind.Application, WindowKind.AccessibilityOverlay -> window.root?.packageName?.toString()
            WindowKind.System -> if (overlaps) window.root?.packageName?.toString() else null
            else -> null
        }
        val density = resources.displayMetrics.density
        if (overlaps && window.type == AccessibilityWindowInfo.TYPE_SYSTEM && !window.isInPictureInPictureMode &&
            CaptureWindowPolicy.isSystemShortcut(
                owner, window.isFocused || window.isActive,
                bounds.left == content.left || bounds.right == content.right,
                bounds.width() / density, bounds.height() / density,
            )
        ) return@mapNotNull null
        CaptureWindow(
            kind = kind,
            id = window.id,
            owner = owner,
            foreground = window.isFocused || window.isActive,
            pictureInPicture = window.isInPictureInPictureMode,
            coversContent = bounds.contains(content),
            overlapsContent = overlaps,
        )
    }
}

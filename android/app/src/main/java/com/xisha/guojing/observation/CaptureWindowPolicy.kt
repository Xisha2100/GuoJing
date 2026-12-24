package com.xisha.guojing.observation

/** The screenshot covers the whole display, including windows which do not have focus. */
internal enum class WindowKind { Application, AccessibilityOverlay, SplitDivider, System }

internal data class CaptureWindow(
    val kind: WindowKind,
    val id: Int,
    val owner: String? = null,
    val foreground: Boolean = false,
    val pictureInPicture: Boolean = false,
    val coversContent: Boolean = false,
    val overlapsContent: Boolean = true,
)

internal enum class CaptureReadiness { Ready, Waiting, Unsafe }

internal object CaptureWindowPolicy {
    /** Allow only a small, inactive, edge-docked shortcut owned by Android System UI. */
    fun isSystemShortcut(
        owner: String?,
        focusedOrActive: Boolean,
        atEdge: Boolean,
        widthDp: Float,
        heightDp: Float,
    ): Boolean = owner == "com.android.systemui" && !focusedOrActive && atEdge &&
        widthDp in 32f..64f && heightDp in 32f..64f && kotlin.math.abs(widthDp - heightDp) <= 2f

    fun assess(
        windows: List<CaptureWindow>,
        targetPackage: String,
        targetWindowId: Int?,
        servicePackage: String,
        inputOpen: Boolean,
        locked: Boolean,
    ): CaptureReadiness {
        val current = windows.firstOrNull { it.kind == WindowKind.Application && it.foreground }
        val matches = current != null && current.owner == targetPackage &&
            (targetWindowId == null || current.id == targetWindowId)
        if (!ObservationPolicy.captureReady(matches, inputOpen, locked)) return CaptureReadiness.Waiting

        // A dialog can be smaller than the screen when its own app fills the background.
        var fullScreen = false
        for (window in windows) {
            if (window.pictureInPicture) return CaptureReadiness.Unsafe
            when (window.kind) {
                WindowKind.Application -> {
                    if (window.owner != targetPackage) return CaptureReadiness.Unsafe
                    if (window.coversContent) fullScreen = true
                }
                WindowKind.SplitDivider -> return CaptureReadiness.Unsafe
                WindowKind.System -> if (window.overlapsContent) return CaptureReadiness.Unsafe
                WindowKind.AccessibilityOverlay -> {
                    if (window.overlapsContent && window.owner != servicePackage) {
                        return CaptureReadiness.Unsafe
                    }
                }
            }
        }
        return if (fullScreen) CaptureReadiness.Ready else CaptureReadiness.Unsafe
    }
}

internal class UnsafeScreenException : IllegalStateException(MESSAGE) {
    companion object {
        const val MESSAGE = "请把要用的应用打开到全屏，收起分屏、小窗和通知后再试。"
    }
}

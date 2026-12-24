package com.xisha.guojing.observation

import android.accessibilityservice.AccessibilityService
import android.app.Dialog
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.xisha.guojing.guidance.AccessibilityGuidanceOverlayController
import com.xisha.guojing.guidance.GoalInputView
import com.xisha.guojing.guidance.OverlayActions
import com.xisha.guojing.guidance.OverlayPresentation
import com.xisha.guojing.model.CapturedScreen
import com.xisha.guojing.model.TargetApp
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class GuoJingAccessibilityService : AccessibilityService(), AccessibilityHost {
    private var overlayController: AccessibilityGuidanceOverlayController? = null
    private var presentation: OverlayPresentation = OverlayPresentation.Hidden
    private var actions: OverlayActions? = null
    private var captureInProgress = false
    private var goalDialog: Dialog? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastDisplayGeometry: Triple<Int, Int, Int>? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) invalidateObservation()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val geometry = displayGeometry()
            if (geometry != lastDisplayGeometry) {
                lastDisplayGeometry = geometry
                invalidateObservation()
                updateOverlayVisibility()
            }
        }
    }

    private fun displayGeometry(): Triple<Int, Int, Int> {
        val bounds = getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        return Triple(bounds.width(), bounds.height(), currentRotation())
    }

    private fun invalidateObservation(geometryChanged: Boolean = true) {
        // Unrelated refreshes must not reset reading position or a pending loading notice.
        val removeTarget = presentation is OverlayPresentation.Guidance
        if (geometryChanged || removeTarget) overlayController?.temporarilyHide()
        actions?.onPageChanged()
        val old = presentation
        if (old is OverlayPresentation.Guidance) {
            presentation = OverlayPresentation.Retry(old.targetPackage, "页面变了。请检查当前页面后再试。")
        }
    }

    private suspend fun awaitCaptureReady(target: TargetApp) {
        val ready = ObservationPolicy.awaitReady {
            when (captureReadiness(target.packageName, target.windowId, goalDialog != null)) {
                CaptureReadiness.Waiting -> false
                CaptureReadiness.Unsafe -> throw UnsafeScreenException()
                CaptureReadiness.Ready -> true
            }
        }
        if (ready) return
        throw ScreenCaptureException("Input or target window is not ready")
    }

    private fun verifyCapturedWindow(targetPackage: String, windowId: Int, rotation: Int) {
        when (captureReadiness(targetPackage, windowId, goalDialog != null)) {
            CaptureReadiness.Waiting -> throw ScreenCaptureException("Input or target window changed")
            CaptureReadiness.Unsafe -> throw UnsafeScreenException()
            CaptureReadiness.Ready -> check(currentRotation() == rotation)
        }
    }

    private var previousPackage: String? = null
    private var previousWindowId: Int? = null
    private val entryActions = object : OverlayActions {
        override fun onPrimaryAction() = openGoalInput()
        override fun onReplay() {}
        override fun onEndSession() {}
    }

    override fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun setSpeechAvailable(available: Boolean) {
        overlayController?.setSpeechAvailable(available)
    }

    override fun showSpeechRange(start: Int, end: Int) {
        overlayController?.showSpeechRange(start, end)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlayController = AccessibilityGuidanceOverlayController(this)
        lastDisplayGeometry = displayGeometry()
        getSystemService(DisplayManager::class.java).registerDisplayListener(
            displayListener, android.os.Handler(mainLooper),
        )
        AccessibilityRuntimeBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (presentation is OverlayPresentation.Hidden) return
        // Only this event shares its metadata read. Capture and display checks read afresh.
        val current = foregroundWindow()
        if (current?.packageName != previousPackage && goalDialog == null) {
            previousPackage = current?.packageName
            actions?.onTargetLeft()
        }
        val windowId = current?.id
        val windowChanged = previousWindowId != null && previousWindowId != windowId
        previousWindowId = windowId
        if (goalDialog == null && ObservationPolicy.invalidates(
                event.packageName?.toString() == presentation.targetPackage(),
                event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                windowChanged,
            )) invalidateObservation(geometryChanged = false)
        updateOverlayVisibility(current?.packageName)
    }

    override fun onInterrupt() {
        overlayController?.temporarilyHide()
    }

    override suspend fun capture(targetPackage: String): CapturedScreen {
        check(!captureInProgress)
        captureInProgress = true
        try {
            // A GONE accessibility window can outlive its root. Detach both windows so
            // our own stale overlay cannot look like an unidentified app over the target.
            overlayController?.hide()
            delay(OVERLAY_SETTLE_MILLIS)
            val clear = ObservationPolicy.awaitOverlayRemoval {
                windows.any { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            }
            if (!clear) throw UnsafeScreenException()
            val current = checkNotNull(foregroundWindow())
            check(current.packageName == targetPackage) {
                "Target application is not in the foreground"
            }
            val windowId = current.id
            val rotation = currentRotation()
            awaitCaptureReady(TargetApp(targetPackage, targetPackage, windowId))
            val raw = takeRawScreenshot()
            var encoded: CapturedScreen? = null
            try {
                raw.use {
                    verifyCapturedWindow(targetPackage, windowId, rotation)
                    withContext(Dispatchers.Default) {
                        encoded = encodeScreenshot(it, rotation, windowId)
                    }
                }
                verifyCapturedWindow(targetPackage, windowId, rotation)
                return requireNotNull(encoded)
            } catch (error: Throwable) {
                encoded?.erase()
                throw error
            }
        } finally {
            captureInProgress = false
            updateOverlayVisibility()
        }
    }

    override fun present(value: OverlayPresentation, actions: OverlayActions) {
        presentation = value
        this.actions = actions
        updateOverlayVisibility()
    }

    override fun hide() {
        goalDialog?.dismiss()
        presentation = OverlayPresentation.Hidden
        overlayController?.hide()
    }

    override fun isTargetCurrent(app: TargetApp): Boolean {
        val current = foregroundWindow() ?: return false
        return current.packageName == app.packageName &&
            (app.windowId == null || current.id == app.windowId)
    }

    override fun canRestart(app: TargetApp): Boolean =
        captureReadiness(app.packageName, app.windowId, goalDialog != null) == CaptureReadiness.Ready

    override fun isDisplayCurrent(
        targetPackage: String,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
    ): Boolean = matchesGeometry(displayWidth, displayHeight, rotation) &&
        captureReadiness(targetPackage, null, goalDialog != null) == CaptureReadiness.Ready

    private fun matchesGeometry(displayWidth: Int, displayHeight: Int, rotation: Int): Boolean {
        val bounds = getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        return bounds.width() == displayWidth &&
            bounds.height() == displayHeight &&
            currentRotation() == rotation
    }

    override fun onDestroy() {
        serviceScope.cancel()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        goalDialog?.dismiss()
        AccessibilityRuntimeBridge.detach(this)
        overlayController?.hide()
        overlayController = null
        actions = null
        super.onDestroy()
    }

    private fun updateOverlayVisibility(foreground: String? = foregroundWindow()?.packageName) {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            goalDialog?.dismiss()
            overlayController?.temporarilyHide()
            actions?.onTargetLeft()
            return
        }
        if (goalDialog != null) return
        if (captureInProgress) return
        val value = presentation
        if (value is OverlayPresentation.Hidden) {
            overlayController?.hide()
            return
        }
        if (foreground == null || foreground == packageName) {
            overlayController?.temporarilyHide()
            return
        }
        if (value is OverlayPresentation.Entry || foreground != value.targetPackage()) {
            overlayController?.present(OverlayPresentation.Entry, entryActions)
            return
        }
        val visible = if (value is OverlayPresentation.Guidance && !matchesGeometry(
                value.displayWidth, value.displayHeight, value.rotation,
            )
        ) {
            invalidateObservation()
            presentation
        } else {
            value
        }
        overlayController?.present(visible, requireNotNull(actions))
    }

    private data class ForegroundWindow(val packageName: String, val id: Int)

    private fun foregroundWindow(): ForegroundWindow? {
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                !(window.isFocused || window.isActive)
            ) continue
            val owner = window.root?.packageName?.toString() ?: return null
            if (owner == packageName || owner == "com.android.systemui") continue
            return ForegroundWindow(owner, window.id)
        }
        return null
    }

    private fun openGoalInput() {
        if (goalDialog != null) return
        val window = foregroundWindow() ?: return
        val targetPackage = window.packageName
        val windowId = window.id
        val label = targetAppLabel(targetPackage) { owner ->
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(owner, 0))
        }
        actions?.onTargetLeft()
        overlayController?.temporarilyHide()
        val target = TargetApp(targetPackage, label, windowId)
        val dialog = Dialog(this, android.R.style.Theme_Material_Light_Dialog_NoActionBar)
        val panel = GoalInputView(dialog.context)
        dialog.setContentView(panel)
        dialog.window?.apply {
            setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            setBackgroundDrawableResource(android.R.color.transparent)
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
            )
        }
        dialog.setOnDismissListener {
            goalDialog = null
            updateOverlayVisibility()
        }
        panel.bind(label, dialog::dismiss) { goal ->
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(panel.input.windowToken, 0)
            dialog.dismiss()
            serviceScope.launch {
                try {
                    awaitCaptureReady(target)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: UnsafeScreenException) {
                    showMessage(UnsafeScreenException.MESSAGE)
                    return@launch
                } catch (_: Exception) {
                    showMessage("键盘或目标界面尚未就绪，请重新开始")
                    return@launch
                }
                if (foregroundWindow() == window) {
                    actions?.onStartInApp(target, goal)
                } else {
                    showMessage("应用已切换，请重新点击悬浮入口")
                }
            }
        }
        goalDialog = dialog
        panel.requestFocus()
        dialog.show()
        val metrics = resources.displayMetrics
        val width = minOf(metrics.widthPixels - 36 * metrics.density, 520 * metrics.density)
        dialog.window?.setLayout(width.roundToInt(), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private suspend fun takeRawScreenshot(): RawScreenshot = suspendCancellableCoroutine {
        continuation ->
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    if (continuation.isActive) {
                        continuation.resume(
                            RawScreenshot(screenshot.hardwareBuffer, screenshot.colorSpace),
                        )
                    } else {
                        screenshot.hardwareBuffer.close()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            ScreenCaptureException("Screenshot failed", errorCode),
                        )
                    }
                }
            },
        )
    }

    private fun encodeScreenshot(raw: RawScreenshot, rotation: Int, windowId: Int): CapturedScreen {
        val hardwareBitmap = Bitmap.wrapHardwareBuffer(raw.buffer, raw.colorSpace)
            ?: throw ScreenCaptureException("Unable to read screenshot")
        try {
            val source = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw ScreenCaptureException("Unable to copy screenshot")
            try {
                val displayWidth = source.width
                val displayHeight = source.height
                val scale = (MAX_SCREEN_DIMENSION.toFloat() / maxOf(source.width, source.height))
                    .coerceAtMost(1f)
                val width = (source.width * scale).roundToInt()
                val height = (source.height * scale).roundToInt()
                val resized = if (width == source.width && height == source.height) {
                    source
                } else {
                    Bitmap.createScaledBitmap(source, width, height, true)
                }
                try {
                    val bytes = ByteArrayOutputStream().use { output ->
                        check(resized.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output))
                        output.toByteArray()
                    }
                    if (bytes.size > MAX_ENCODED_BYTES) {
                        bytes.fill(0)
                        throw ScreenCaptureException("Screenshot is too large")
                    }
                    return CapturedScreen(
                        jpegBytes = bytes,
                        width = resized.width,
                        height = resized.height,
                        displayWidth = displayWidth,
                        displayHeight = displayHeight,
                        rotation = rotation,
                        windowId = windowId,
                    )
                } finally {
                    if (resized !== source) resized.recycle()
                }
            } finally {
                source.recycle()
            }
        } finally {
            hardwareBitmap.recycle()
        }
    }

    private fun currentRotation(): Int = captureDisplayRotation(this)

    private fun OverlayPresentation.targetPackage(): String = when (this) {
        OverlayPresentation.Hidden -> ""
        OverlayPresentation.Entry -> ""
        is OverlayPresentation.Ready -> targetPackage
        is OverlayPresentation.Loading -> targetPackage
        is OverlayPresentation.Guidance -> targetPackage
        is OverlayPresentation.Retry -> targetPackage
        is OverlayPresentation.Completed -> targetPackage
    }

    private companion object {
        const val OVERLAY_SETTLE_MILLIS = 120L
        const val MAX_SCREEN_DIMENSION = 1440
        const val MAX_ENCODED_BYTES = 8 * 1024 * 1024
        const val JPEG_QUALITY = 85
    }
}

class ScreenCaptureException(
    message: String,
    val platformErrorCode: Int? = null,
) : IllegalStateException(message)

private class RawScreenshot(
    val buffer: HardwareBuffer,
    val colorSpace: android.graphics.ColorSpace,
) : AutoCloseable {
    override fun close() {
        buffer.close()
    }
}

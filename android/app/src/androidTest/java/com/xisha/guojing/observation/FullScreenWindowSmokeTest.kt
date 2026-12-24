package com.xisha.guojing.observation

import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import androidx.test.platform.app.InstrumentationRegistry
import com.xisha.guojing.model.TargetApp
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt in only on a clean disposable AVD with Settings already in the foreground.
 * Instrumentation stops the app process. Allow time for the tester to reconnect
 * the service in Settings after the runner starts. This test reads metadata only.
 */
class FullScreenWindowSmokeTest {
    @Test
    fun full_screen_settings_passes_the_real_service_window_check() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("guojingWindowSmoke") == "pixel7-settings")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val display = checkNotNull(context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY))
        val overlay = context.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
        val manager = overlay.getSystemService(WindowManager::class.java)
        val target = TargetApp("com.android.settings", "Settings")
        val bridge = AccessibilityRuntimeBridge
        val deadline = SystemClock.elapsedRealtime() + 90_000L
        var consecutive = 0
        var last = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync {
                val bounds = manager.maximumWindowMetrics.bounds
                val connected = bridge.connected.value
                val foreground = connected && bridge.isTargetCurrent(target)
                val ready = foreground && bridge.isDisplayCurrent(
                    target.packageName, bounds.width(), bounds.height(), display.rotation,
                )
                last = "attached=$connected, settings=$foreground, ready=$ready, display=$bounds"
                consecutive = if (ready) consecutive + 1 else 0
            }
            // Include the settled floating entry, not just a frame during service attachment.
            if (consecutive >= 4) return
            SystemClock.sleep(250L)
        }
        fail("Expected stable full-screen Settings on the test AVD. Last sample: $last")
    }
}

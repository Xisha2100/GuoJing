package com.xisha.guojing.guidance

import com.xisha.guojing.model.NormalizedTarget
import com.xisha.guojing.model.TargetApp

enum class RecoveryAction { StartAgain, Recapture, LookUp, Stop }

sealed interface OverlayPresentation {
    data object Hidden : OverlayPresentation
    data object Entry : OverlayPresentation

    data class Ready(
        val targetPackage: String,
        val afterStep: Boolean,
    ) : OverlayPresentation

    data class Loading(
        val targetPackage: String,
        val preparing: Boolean = false,
        val lookingUp: Boolean = false,
    ) : OverlayPresentation

    data class Guidance(
        val targetPackage: String,
        val stepNumber: Int,
        val instruction: String,
        val target: NormalizedTarget,
        val displayWidth: Int,
        val displayHeight: Int,
        val rotation: Int,
    ) : OverlayPresentation

    data class Retry(
        val targetPackage: String,
        val message: String,
        val action: RecoveryAction = RecoveryAction.Recapture,
    ) : OverlayPresentation

    data class Completed(
        val targetPackage: String,
        val message: String,
    ) : OverlayPresentation
}

interface OverlayActions {
    fun onStartInApp(app: TargetApp, goal: String) {}
    fun onTargetLeft() {}
    fun onPageChanged() = onTargetLeft()
    fun onPrimaryAction()

    fun onReplay()

    fun onEndSession()
}

interface GuidanceOverlayPort {
    fun setSpeechAvailable(available: Boolean) {}
    fun showMessage(message: String) {}
    fun showSpeechRange(start: Int, end: Int) {}
    fun present(value: OverlayPresentation)

    fun hide()
}

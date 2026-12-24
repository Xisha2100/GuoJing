package com.xisha.guojing.guidance

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import com.xisha.guojing.R

internal val guidanceRed = Color.rgb(195, 63, 37)
internal val guidanceInk = Color.rgb(48, 34, 29)

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

internal fun Context.rounded(fill: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radius).toFloat()
    if (stroke != null) setStroke(dp(1), stroke)
}

internal fun Context.actionButton(label: String, primary: Boolean = false) = Button(this).apply {
    text = label
    textSize = 18f
    typeface = Typeface.DEFAULT_BOLD
    isAllCaps = false
    stateListAnimator = null
    setTextColor(if (primary) Color.WHITE else guidanceInk)
    minWidth = 0
    minimumWidth = 0
    minHeight = dp(48)
    minimumHeight = dp(48)
    setPadding(dp(3), dp(6), dp(3), dp(6))
    background = RippleDrawable(
        ColorStateList.valueOf(0x221A0900),
        rounded(if (primary) guidanceRed else Color.WHITE, 14),
        null,
    )
}

internal class ControlView(context: Context) : LinearLayout(context) {
    var onNextText: () -> Unit = {}
    var onEnlargedChanged: (Boolean) -> Unit = {}
    private var enlarged = false
    var speechAvailable: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            updateReadingMode(false)
            updateStatusPaging()
        }
    private val stillWaiting = Runnable {
        status.text = "还在等结果，不用重复点。想停下来，随时可以点“结束”。"
    }
    private val completion = TextView(context).apply {
        val green = 0xFF197358.toInt()
        val mark = context.getDrawable(R.drawable.ic_check)?.mutate()?.apply { setTint(green) }
        setCompoundDrawablesRelativeWithIntrinsicBounds(mark, null, null, null)
        compoundDrawablePadding = context.dp(4)
        text = "本次指引不会再截图"
        textSize = 17f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(green)
        gravity = Gravity.CENTER
        background = context.rounded(0xFFE2F4EB.toInt(), 14)
        setPadding(context.dp(8), context.dp(4), context.dp(12), context.dp(4))
        isAccessibilityHeading = true
    }
    private val status = TextView(context).apply {
        setTextColor(guidanceInk)
        textSize = 18f
        gravity = Gravity.CENTER
        setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(8))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    // Long completion and retry messages must remain readable without speech.
    private val statusPane = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = resources.displayMetrics.heightPixels / 4
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }.apply { addView(status) }
    val entry = context.actionButton("帮我", primary = true).apply {
        val mark = context.getDrawable(R.drawable.ic_bubble)?.mutate()?.apply { setTint(Color.WHITE) }
        setCompoundDrawablesRelativeWithIntrinsicBounds(mark, null, null, null)
        compoundDrawablePadding = context.dp(5)
        setPadding(context.dp(12), context.dp(9), context.dp(15), context.dp(9))
        textSize = 20f
    }
    private val primary = context.actionButton("下一步", primary = true)
    private val replay = context.actionButton("重播")
    private val end = context.actionButton("结束")
    private val nextText = context.actionButton("后文").apply {
        contentDescription = "查看后文，读到末尾后返回开头"
        setOnClickListener {
            if (statusPane.isVisible) nextStatusPage() else onNextText()
        }
    }
    private val buttons = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        for (button in listOf(end, replay, nextText, primary)) {
            val weight = if (button == primary) 1.65f else 1f
            addView(button, LayoutParams(0, LayoutParams.WRAP_CONTENT, weight))
        }
    }
    private val panel = context.rounded(Color.WHITE, 20, 0xFFEBDACD.toInt())
    private val badge = context.rounded(Color.WHITE, 17)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        elevation = context.dp(6).toFloat()
        addView(entry)
        addView(completion)
        addView(statusPane, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(buttons, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        status.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateStatusPaging() }
        statusPane.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateStatusPaging() }
    }

    private fun updateReadingMode(large: Boolean) {
        replay.text = when {
            speechAvailable -> "重播"
            large -> "还原"
            else -> "放大"
        }
        if (enlarged == large) return
        enlarged = large
        if (statusPane.isVisible && statusPane.scrollY > 0) {
            val message = status.text
            status.layout?.let { current ->
                val offset = current.getLineStart(current.getLineForVertical(statusPane.scrollY))
                status.doOnNextLayout {
                    if (status.text != message || enlarged != large) return@doOnNextLayout
                    val layout = status.layout ?: return@doOnNextLayout
                    statusPane.scrollTo(0, layout.getLineTop(layout.getLineForOffset(offset)))
                }
            }
        }
        status.textSize = if (large) 26f else 18f
        onEnlargedChanged(large)
    }

    private fun updateStatusPaging() {
        if (!statusPane.isVisible) return
        showPaging(!speechAvailable && replay.isVisible && status.height > statusPane.height)
    }

    private fun nextStatusPage() {
        val layout = status.layout ?: return
        val maximum = (status.height - statusPane.height).coerceAtLeast(0)
        val current = layout.getLineForVertical(statusPane.scrollY)
        val bottom = statusPane.scrollY + statusPane.height - status.paddingTop
        val next = maxOf(current + 1, layout.getLineForVertical(bottom)).coerceAtMost(layout.lineCount - 1)
        val target = if (statusPane.scrollY >= maximum) 0 else layout.getLineTop(next).coerceAtMost(maximum)
        statusPane.smoothScrollTo(0, target)
    }

    fun showPaging(overflow: Boolean) {
        nextText.visibility = if (overflow) VISIBLE else GONE
    }

    fun followStatus(start: Int, end: Int) {
        val message = status.text
        status.post {
            if (!speechAvailable || message != status.text || !statusPane.isVisible) return@post
            val layout = status.layout ?: return@post
            val first = layout.getLineForOffset(start.coerceIn(0, message.length))
            val last = layout.getLineForOffset((end - 1).coerceIn(0, message.length))
            val top = layout.getLineTop(first)
            val bottom = status.paddingTop + layout.getLineBottom(last)
            if (start == 0 || top < statusPane.scrollY || bottom > statusPane.scrollY + statusPane.height) {
                statusPane.smoothScrollTo(0, top)
            }
        }
    }

    fun stopWaiting() = removeCallbacks(stillWaiting)

    fun bind(value: OverlayPresentation, actions: OverlayActions) {
        stopWaiting()
        if (value is OverlayPresentation.Loading) postDelayed(stillWaiting, 10_000L)
        val isEntry = value == OverlayPresentation.Entry
        val padding = context.dp(if (isEntry) 2 else 6)
        setPadding(padding, padding, padding, padding)
        background = if (isEntry) badge else panel
        entry.visibility = if (isEntry) VISIBLE else GONE
        buttons.visibility = if (isEntry) GONE else VISIBLE
        entry.setOnClickListener { if (isEntry) actions.onPrimaryAction() }
        val completed = value is OverlayPresentation.Completed
        completion.isVisible = completed
        val message = when (value) {
            is OverlayPresentation.Ready -> if (value.afterStep) {
                "做好了可以直接结束。\n点“下一步”上传截图，帮你确认。"
            } else "想继续上次的指引？点“下一步”会上传当前截图。"
            is OverlayPresentation.Loading -> when {
                value.preparing -> "正在准备指引，请稍候"
                value.lookingUp -> "正在查上次的结果，不会再截图。"
                else -> "正在识别当前界面，请稍候"
            }
            is OverlayPresentation.Retry -> value.message
            is OverlayPresentation.Completed -> value.message
            else -> null
        }
        status.text = message
        statusPane.scrollTo(0, 0)
        statusPane.visibility = if (message == null) GONE else VISIBLE
        primary.text = when (value) {
            is OverlayPresentation.Ready -> "下一步"
            is OverlayPresentation.Retry -> when (value.action) {
                RecoveryAction.StartAgain -> "再试一次"
                RecoveryAction.LookUp -> "查结果"
                RecoveryAction.Recapture -> "重新截图"
                RecoveryAction.Stop -> "结束指引"
            }
            is OverlayPresentation.Completed -> "完成"
            else -> "下一步"
        }
        primary.contentDescription = when {
            completed -> "完成，收起指引，不再截图"
            value is OverlayPresentation.Ready || value is OverlayPresentation.Guidance -> "下一步，上传当前截图"
            value is OverlayPresentation.Retry && value.action == RecoveryAction.LookUp -> "查结果，不会截图"
            value is OverlayPresentation.Retry && value.action != RecoveryAction.Stop ->
                "${primary.text}，上传当前截图"
            else -> null
        }
        primary.visibility = if (value is OverlayPresentation.Loading) GONE else VISIBLE
        if (value !is OverlayPresentation.Guidance) showPaging(false)
        replay.visibility = when (value) {
            is OverlayPresentation.Guidance, is OverlayPresentation.Retry,
            is OverlayPresentation.Completed -> VISIBLE
            else -> GONE
        }
        updateStatusPaging()
        val stopped = value is OverlayPresentation.Retry && value.action == RecoveryAction.Stop
        end.visibility = if (completed || stopped) GONE else VISIBLE
        primary.setOnClickListener {
            if (completed || stopped) actions.onEndSession() else actions.onPrimaryAction()
        }
        replay.setOnClickListener {
            if (speechAvailable) actions.onReplay() else updateReadingMode(!enlarged)
        }
        end.setOnClickListener { actions.onEndSession() }
    }
}

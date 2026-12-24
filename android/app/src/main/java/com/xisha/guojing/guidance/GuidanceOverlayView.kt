package com.xisha.guojing.guidance

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Non-interactive layer. Only the scroll offset changes on an animation frame. */
internal class GuidanceOverlayView(context: Context) : View(context) {
    private val planner = OverlayLayoutPlanner()
    private val density = resources.displayMetrics.density
    private val location = IntArray(2)
    private val arrow = Path()
    private val card = RectF()
    private val highlight = RectF()
    private val badge = RectF()
    private val padding = 20f * density
    private var bodyLeft = 0f
    private var bodyTop = 0f
    private var dirty = true
    private var stepLayout: StaticLayout? = null
    private var animator: ValueAnimator? = null
    private var pendingOffset = 0
    private var readingOffset: Int? = null
    private var overflow = false
    var onOverflowChanged: (Boolean) -> Unit = {}

    var enlarged: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            stopScroll()
            bodyLayout?.let {
                readingOffset = it.getLineStart(it.getLineForVertical(scrollYText.toInt()))
            }
            pendingOffset = 0
            bodyLayout = null
            dirty = true
            invalidate()
        }

    var guidance: OverlayPresentation.Guidance? = null
        set(value) {
            if (field == value) return
            field = value
            resetScroll()
            invalidate()
        }

    var controlsHeight: Int = 0
        set(value) {
            if (field == value) return
            field = value
            dirty = true
            invalidate()
        }
    internal var bodyLayout: StaticLayout? = null
        private set
    internal var viewportHeight = 1f
        private set
    internal var scrollYText = 0f
        private set

    private val highlightPaint = stroke(guidanceRed, 4f)
    private val haloPaint = stroke(Color.WHITE, 7f)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFBA32 }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(10f * density, 0f, 3f * density, 0x44332113)
    }
    private val borderPaint = stroke(0xFFE4C8B6.toInt(), 1f)
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = guidanceRed }
    private val stepPaint = textPaint(17f, Color.WHITE)
    private val instructionPaint = textPaint(24f, guidanceInk)
    private val enlargedPaint = textPaint(32f, guidanceInk)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun stopScroll() {
        animator?.cancel()
        animator = null
    }

    fun resetScroll() {
        stopScroll()
        scrollYText = 0f
        pendingOffset = 0
        readingOffset = null
        bodyLayout = null
        stepLayout = null
        overflow = false
        dirty = true
    }

    fun nextPage() {
        val layout = bodyLayout ?: return
        pendingOffset = 0
        val maximum = (layout.height - viewportHeight).coerceAtLeast(0f)
        val next = firstLineOnNextPage(layout, maximum)
        animateTo(if (scrollYText >= maximum) 0f else next)
    }

    private fun firstLineOnNextPage(layout: StaticLayout, maximum: Float): Float {
        val lastLine = layout.getLineForVertical((scrollYText + viewportHeight).toInt())
        val current = layout.getLineForVertical(scrollYText.toInt())
        val next = maxOf(current + 1, lastLine).coerceAtMost(layout.lineCount - 1)
        return layout.getLineTop(next).toFloat().coerceAtMost(maximum)
    }

    fun follow(offset: Int) {
        readingOffset = null
        pendingOffset = offset
        val layout = bodyLayout ?: return
        val line = layout.getLineForOffset(offset.coerceIn(0, layout.text.length))
        val top = layout.getLineTop(line).toFloat()
        val bottom = layout.getLineBottom(line).toFloat()
        if (offset == 0) animateTo(0f)
        else if (top < scrollYText || bottom > scrollYText + viewportHeight) {
            val above = (viewportHeight - (bottom - top)).coerceAtLeast(0f) * 0.25f
            animateTo((top - above).coerceIn(0f, (layout.height - viewportHeight).coerceAtLeast(0f)))
        }
    }

    private fun animateTo(value: Float) {
        stopScroll()
        if (value == scrollYText) return
        animator = ValueAnimator.ofFloat(scrollYText, value).apply {
            duration = 200
            addUpdateListener {
                scrollYText = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        dirty = true
    }

    override fun onDraw(canvas: Canvas) {
        val current = guidance ?: return
        if (width <= 0 || height <= 0) return
        val lastLeft = location[0]
        val lastTop = location[1]
        getLocationOnScreen(location)
        if (dirty || lastLeft != location[0] || lastTop != location[1]) prepare(current)
        if (!highlight.isEmpty) {
            canvas.drawRoundRect(highlight, 14f * density, 14f * density, fillPaint)
            canvas.drawRoundRect(highlight, 14f * density, 14f * density, haloPaint)
            canvas.drawRoundRect(highlight, 14f * density, 14f * density, highlightPaint)
        }
        if (!arrow.isEmpty) {
            canvas.drawPath(arrow, haloPaint)
            canvas.drawPath(arrow, highlightPaint)
        }
        canvas.drawRoundRect(card, 21f * density, 21f * density, cardPaint)
        canvas.drawRoundRect(card, 21f * density, 21f * density, borderPaint)
        canvas.drawRoundRect(badge, badge.height() / 2, badge.height() / 2, accentPaint)
        canvas.withTranslation(badge.left + 12f * density, badge.top + 4f * density) {
            stepLayout?.draw(this)
        }
        canvas.withClip(bodyLeft, bodyTop, card.right - padding, bodyTop + viewportHeight) {
            translate(bodyLeft, bodyTop - scrollYText)
            bodyLayout?.draw(this)
        }
    }

    private fun prepare(current: OverlayPresentation.Guidance) {
        dirty = false
        val title = stepLayout ?: run {
            val label = "第 ${current.stepNumber} 步"
            makeLayout(label, stepPaint, stepPaint.measureText(label).toInt() + 2).also { stepLayout = it }
        }
        // In landscape the step label sits beside the text, preserving vertical room.
        val inline = width > height && width > title.width + 240f * density
        val indent = if (inline) title.width + 38f * density else 0f
        val textWidth = (width - 2 * (20f * density + padding) - indent).toInt().coerceAtLeast(1)
        val paint = if (enlarged) enlargedPaint else instructionPaint
        val body = bodyLayout?.takeIf { it.width == textWidth }
            ?: makeLayout(current.instruction, paint, textWidth).also { bodyLayout = it }
        val header = if (inline) 10f * density else title.height + 32f * density
        val verticalPadding = header + (if (inline) 10f else 14f) * density
        val badgeHeight = title.height + 8f * density
        val firstLine = maxOf(body.getLineBottom(0).toFloat(), if (inline) badgeHeight else 0f)
        val plan = planner.plan(
            screenWidth = width,
            screenHeight = height,
            targetBounds = current.target,
            density = density,
            displayWidth = current.displayWidth,
            displayHeight = current.displayHeight,
            viewportLeft = location[0],
            viewportTop = location[1],
            contentHeight = maxOf(body.height.toFloat(), firstLine) + verticalPadding,
            minimumCardHeight = firstLine + verticalPadding,
            controlsHeight = controlsHeight,
        )
        card.setBounds(plan.cardRect)
        highlight.setEmpty()
        plan.targetRect?.let { highlight.setBounds(it) }
        // On a short display a single large line may no longer fit between controls and target.
        // Use the free edge across the target if it can hold the card without covering the tap.
        if (enlarged && RectF.intersects(card, highlight)) {
            val margin = planner.edgeMarginDp(width, height) * density
            val controlsAtTop = planner.controlsAtTop(current.target)
            val top = if (controlsAtTop) height - margin - card.height() else margin
            val fits = if (controlsAtTop) top > highlight.bottom else top + card.height() < highlight.top
            if (fits) card.offsetTo(card.left, top)
        }
        val badgeTop = card.top + (if (inline) 10f else 14f) * density
        badge.set(card.left + padding, badgeTop, card.left + padding + title.width + 24f * density, badgeTop + badgeHeight)
        arrow.rewind()
        if (plan.arrowStart != null && plan.arrowEnd != null) buildArrow(plan.arrowStart, plan.arrowEnd)
        bodyLeft = card.left + padding + indent
        bodyTop = card.top + header
        viewportHeight = (card.height() - verticalPadding).coerceAtLeast(1f)
        readingOffset?.let {
            scrollYText = body.getLineTop(body.getLineForOffset(it)).toFloat()
            readingOffset = null
        }
        scrollYText = scrollYText.coerceAtMost((body.height - viewportHeight).coerceAtLeast(0f))
        val clipped = body.height > viewportHeight + 1f
        if (overflow != clipped) {
            overflow = clipped
            post { if (guidance == current) onOverflowChanged(overflow) }
        }
        if (pendingOffset > 0) follow(pendingOffset)
    }

    private fun buildArrow(start: PixelPoint, end: PixelPoint) {
        arrow.moveTo(start.x, start.y)
        arrow.lineTo(end.x, end.y)
        val angle = atan2(end.y - start.y, end.x - start.x)
        val length = 15f * density
        val spread = Math.toRadians(30.0).toFloat()
        for (side in listOf(angle - spread, angle + spread)) {
            arrow.moveTo(end.x, end.y)
            arrow.lineTo(end.x - length * cos(side), end.y - length * sin(side))
        }
    }

    private fun RectF.setBounds(bounds: PixelRect) = set(bounds.left, bounds.top, bounds.right, bounds.bottom)

    private fun makeLayout(text: String, paint: TextPaint, width: Int) =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width).setIncludePad(false).build()

    private fun stroke(ink: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        style = Paint.Style.STROKE
        strokeWidth = width * density
        strokeCap = Paint.Cap.ROUND
    }

    private fun textPaint(size: Float, ink: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
}

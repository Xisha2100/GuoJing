package com.xisha.guojing.guidance

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.xisha.guojing.R
import com.xisha.guojing.model.INVITATION_WARNING
import com.xisha.guojing.model.containsPossibleInvitation
import com.xisha.guojing.model.goalSafetyWarning

private const val UPLOAD_NOTICE = "点“开始指引”会上传当前截图"

/** Only the explicit confirm button submits the user's goal. */
internal class GoalInputView(context: Context) : LinearLayout(context) {
    private val application = TextView(context).apply {
        textSize = 18f
        setTextColor(guidanceRed)
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_launcher, 0, 0, 0)
        compoundDrawablePadding = context.dp(8)
        gravity = Gravity.CENTER_VERTICAL
    }
    val input = EditText(context).apply {
        hint = "点这里写，或选下面一项"
        textSize = 20f
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 2
        maxLines = 5
        gravity = Gravity.TOP or Gravity.START
        setTextColor(guidanceInk)
        setHintTextColor(0xFF71615A.toInt())
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        background = context.rounded(0xFFFFFAF4.toInt(), 14, 0xFFD4C6BA.toInt())
    }
    private val suggestions = listOf("找到扫一扫", "调大字体", "找到设置", "找到搜索框").map { goal ->
        context.actionButton(goal).apply {
            setSingleLine(false)
            minHeight = context.dp(54)
            compoundDrawablePadding = context.dp(2)
            val states = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_selected),
                    context.rounded(0xFFFFE9DE.toInt(), 14, guidanceRed),
                )
                addState(intArrayOf(), context.rounded(0xFFFFF3E5.toInt(), 14))
            }
            background = RippleDrawable(ColorStateList.valueOf(0x221A0900), states, null)
            setOnClickListener {
                closeKeyboard()
                input.setText(goal)
                input.setSelection(goal.length)
            }
        }
    }
    private val choices = LinearLayout(context).apply {
        orientation = VERTICAL
        for ((left, right) in suggestions.chunked(2)) {
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                setPadding(0, context.dp(8), 0, 0)
                addView(left, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                addView(right, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = context.dp(8)
                })
            })
        }
    }
    private var rejectedPaste = false
    private val reset = context.actionButton("清空重选").apply {
        setOnClickListener {
            closeKeyboard()
            input.text.clear()
        }
    }
    private val notice = TextView(context).apply {
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_lock, 0, 0, 0)
        compoundDrawablePadding = context.dp(6)
        gravity = Gravity.CENTER_VERTICAL
        textSize = 18f
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        val spacing = context.dp(if (resources.configuration.fontScale >= 1.4f) 6 else 12)
        setPadding(0, spacing, 0, spacing)
    }
    private val confirm = context.actionButton("开始指引", primary = true).apply {
        setSingleLine(false)
        minHeight = context.dp(54)
    }
    private val cancel = context.actionButton("取消").apply { setSingleLine(false) }

    init {
        orientation = VERTICAL
        // Keep focus off the editor until the user asks to type.
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        background = context.rounded(Color.WHITE, 24)
        val pad = context.dp(16)
        setPadding(pad, pad, pad, pad)
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(application)
            addView(TextView(context).apply {
                text = "你想做什么？"
                setTextColor(guidanceInk)
                textSize = 24f
                typeface = Typeface.DEFAULT_BOLD
                isAccessibilityHeading = true
                setPadding(0, context.dp(10), 0, context.dp(14))
            })
            addView(input, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(choices)
            addView(reset, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(ScrollView(context).apply { addView(body) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 1f))
        // Keep the upload notice next to confirmation, even when the editor scrolls.
        addView(notice)
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            addView(cancel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(confirm, LayoutParams(0, LayoutParams.WRAP_CONTENT, 2f))
        })
        input.filters = arrayOf(
            // The keyboard may offer the invitation just copied during setup. Inspect
            // only text the user inserts. Reject the paste without replacing a draft.
            InputFilter { source, start, end, existing, from, to ->
                rejectedPaste = containsPossibleInvitation(source.subSequence(start, end))
                if (rejectedPaste) {
                    updateGoal()
                    input.post { if (rejectedPaste) closeKeyboard() }
                    existing.subSequence(from, to)
                } else null
            },
            InputFilter.LengthFilter(500),
        )
        input.doAfterTextChanged { updateGoal() }
        updateGoal()
    }

    private fun closeKeyboard() {
        requestFocus()
        input.windowToken?.let { token ->
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(token, 0)
        }
    }

    private fun updateGoal() {
        val goal = input.text.toString().trim()
        val selected = suggestions.firstOrNull { it.text.toString() == goal }
        // A stray tap on a suggestion must never erase a handwritten draft.
        choices.visibility = if (goal.isEmpty() || selected != null) VISIBLE else GONE
        for (button in suggestions) {
            val match = button == selected
            if (button.isSelected == match) continue
            button.isSelected = match
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (match) R.drawable.ic_check else 0, 0, 0, 0,
            )
        }
        val warning = if (rejectedPaste) INVITATION_WARNING else goalSafetyWarning(goal)
        reset.visibility = if (warning != null && goal.isNotEmpty()) VISIBLE else GONE
        if (notice.text != (warning ?: UPLOAD_NOTICE)) {
            notice.text = warning ?: UPLOAD_NOTICE
            notice.setTextColor(if (warning == null) 0xFF63483B.toInt() else 0xFF902416.toInt())
            confirm.contentDescription = if (warning == null) "开始指引，会上传当前截图" else null
        }
        confirm.isEnabled = goal.isNotEmpty() && warning == null
        confirm.alpha = if (confirm.isEnabled) 1f else 0.5f
    }

    fun bind(label: String, onCancel: () -> Unit, onConfirm: (String) -> Unit) {
        application.text = context.getString(R.string.goal_target, label)
        cancel.setOnClickListener { onCancel() }
        confirm.setOnClickListener {
            val goal = input.text.toString().trim()
            if (confirm.isEnabled && goal.isNotEmpty()) onConfirm(goal)
        }
    }
}

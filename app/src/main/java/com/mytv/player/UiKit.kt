package com.mytv.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

object UiKit {
    val BG_ROOT = Color.parseColor("#0F1115")
    val BG_CARD = Color.parseColor("#1B1F27")
    val BG_CARD_FOCUS = Color.parseColor("#232B3A")
    val BG_SURFACE = Color.parseColor("#161920")
    val ACCENT_BLUE = Color.parseColor("#2979FF")
    val ACCENT_GREEN = Color.parseColor("#26A69A")
    val ACCENT_ORANGE = Color.parseColor("#FFA726")
    val TEXT_PRIMARY = Color.parseColor("#F5F7FA")
    val TEXT_SECONDARY = Color.parseColor("#9AA4B2")
    val TEXT_MUTED = Color.parseColor("#667080")
    val BORDER_NORMAL = Color.parseColor("#2A303C")

    fun dp(context: Context, value: Int): Int {
        return (value * context.resources.displayMetrics.density).toInt()
    }

    fun roundedBg(
        context: Context,
        fillColor: Int,
        radiusDp: Int = 8,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(context, radiusDp).toFloat()
            if (strokeWidthDp > 0) {
                setStroke(dp(context, strokeWidthDp), strokeColor)
            }
        }
    }

    fun focusableCardBg(context: Context, radiusDp: Int = 10): StateListDrawable {
        val focused = roundedBg(context, BG_CARD_FOCUS, radiusDp, ACCENT_BLUE, 3)
        val normal = roundedBg(context, BG_CARD, radiusDp, BORDER_NORMAL, 1)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun focusableButtonBg(
        context: Context,
        normalColor: Int = BG_CARD,
        focusedColor: Int = ACCENT_BLUE,
        radiusDp: Int = 6
    ): StateListDrawable {
        val focused = roundedBg(context, focusedColor, radiusDp, Color.WHITE, 2)
        val normal = roundedBg(context, normalColor, radiusDp, BORDER_NORMAL, 1)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun listSelectorBg(context: Context): StateListDrawable {
        val focused = roundedBg(context, Color.parseColor("#26354D"), 6, ACCENT_BLUE, 2)
        val normal = roundedBg(context, Color.TRANSPARENT, 6)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun attachScaleFocus(view: View) {
        view.setOnFocusChangeListener { v, hasFocus ->
            val scale = if (hasFocus) 1.04f else 1.0f
            v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
        }
    }

    fun tvButton(
        context: Context,
        label: String,
        normalColor: Int = BG_CARD,
        focusedColor: Int = ACCENT_BLUE,
        onClick: () -> Unit
    ): Button {
        return Button(context).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            setTextColor(TEXT_PRIMARY)
            background = focusableButtonBg(context, normalColor, focusedColor)
            setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 8))
            minimumHeight = dp(context, 38)
            minHeight = dp(context, 38)
            attachScaleFocus(this)
            setOnClickListener { onClick() }
        }
    }

    fun darkEditText(context: Context, hintText: String, initialValue: String = ""): EditText {
        return EditText(context).apply {
            hint = hintText
            setText(initialValue)
            textSize = 15f
            setTextColor(TEXT_PRIMARY)
            setHintTextColor(TEXT_MUTED)
            isSingleLine = true
            background = focusableCardBg(context, 6)
            setPadding(dp(context, 12), dp(context, 9), dp(context, 12), dp(context, 9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(context, 10)
            }
        }
    }

    fun fieldLabel(context: Context, label: String): TextView {
        return TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
            setPadding(0, dp(context, 2), 0, dp(context, 4))
        }
    }

    /**
     * 三色进度条：深灰底槽 / 浅灰白已缓存(secondaryProgress) / 亮蓝已播放(progress)
     */
    fun createThreeColorSeekDrawable(context: Context): LayerDrawable {
        val bg = roundedBg(context, Color.parseColor("#3B4252"), 4)
        val secondary = ClipDrawable(
            roundedBg(context, Color.parseColor("#B0BEC5"), 4),
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        val progress = ClipDrawable(
            roundedBg(context, ACCENT_BLUE, 4),
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        return LayerDrawable(arrayOf(bg, secondary, progress)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.secondaryProgress)
            setId(2, android.R.id.progress)
        }
    }
}

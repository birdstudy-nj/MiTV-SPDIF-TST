package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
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

    // ==================== 纯矢量 Canvas 图标（彻底兼容 Android 6 无 Emoji 字库） ====================

    fun createFolderIcon(context: Context, sizeDp: Int = 22): Drawable {
        val px = dp(context, sizeDp)
        return object : Drawable() {
            private val tabPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E69500") }
            private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFCA28") }

            override fun getIntrinsicWidth(): Int = px
            override fun getIntrinsicHeight(): Int = px

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                val l = b.left.toFloat()
                val t = b.top.toFloat()
                val r = w * 0.10f

                // 顶部文件夹标签
                val tabRect = RectF(l + w * 0.06f, t + h * 0.16f, l + w * 0.48f, t + h * 0.42f)
                canvas.drawRoundRect(tabRect, r, r, tabPaint)

                // 文件夹主体
                val bodyRect = RectF(l + w * 0.06f, t + h * 0.28f, l + w * 0.94f, t + h * 0.86f)
                canvas.drawRoundRect(bodyRect, r, r, bodyPaint)
            }

            override fun setAlpha(alpha: Int) {
                tabPaint.alpha = alpha
                bodyPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                tabPaint.colorFilter = colorFilter
                bodyPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    fun createVideoIcon(context: Context, sizeDp: Int = 22): Drawable {
        val px = dp(context, sizeDp)
        return object : Drawable() {
            private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2979FF") }
            private val playPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

            override fun getIntrinsicWidth(): Int = px
            override fun getIntrinsicHeight(): Int = px

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                val l = b.left.toFloat()
                val t = b.top.toFloat()

                val rect = RectF(l + w * 0.08f, t + h * 0.14f, l + w * 0.92f, t + h * 0.86f)
                canvas.drawRoundRect(rect, w * 0.16f, w * 0.16f, bgPaint)

                val path = Path().apply {
                    moveTo(l + w * 0.40f, t + h * 0.32f)
                    lineTo(l + w * 0.70f, t + h * 0.50f)
                    lineTo(l + w * 0.40f, t + h * 0.68f)
                    close()
                }
                canvas.drawPath(path, playPaint)
            }

            override fun setAlpha(alpha: Int) {
                bgPaint.alpha = alpha
                playPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                bgPaint.colorFilter = colorFilter
                playPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    fun createBackIcon(context: Context, sizeDp: Int = 22): Drawable {
        val px = dp(context, sizeDp)
        return object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#9AA4B2")
                style = Paint.Style.STROKE
                strokeWidth = (px * 0.11f).coerceAtLeast(2f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }

            override fun getIntrinsicWidth(): Int = px
            override fun getIntrinsicHeight(): Int = px

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                val l = b.left.toFloat()
                val t = b.top.toFloat()

                val path = Path().apply {
                    // 箭头
                    moveTo(l + w * 0.42f, t + h * 0.24f)
                    lineTo(l + w * 0.20f, t + h * 0.44f)
                    lineTo(l + w * 0.42f, t + h * 0.64f)
                    // 折线回转
                    moveTo(l + w * 0.22f, t + h * 0.44f)
                    lineTo(l + w * 0.72f, t + h * 0.44f)
                    lineTo(l + w * 0.72f, t + h * 0.76f)
                }
                canvas.drawPath(path, paint)
            }

            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }
}

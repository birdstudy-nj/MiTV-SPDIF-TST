package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

class SubtitleOverlayView(context: Context) : View(context) {

    private var activeCues: List<SubtitleCue> = emptyList()
    private var settings: SubtitleSettings = SubtitleSettings()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.BLACK
        textAlign = Paint.Align.LEFT
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private data class MeasuredRow(
        val spans: List<SubtitleSpan>,
        val totalWidth: Float,
        val maxFontPx: Float,
        val lineHeight: Float
    )

    fun updateSettings(newSettings: SubtitleSettings) {
        settings = newSettings
        invalidate()
    }

    fun updateCues(cues: List<SubtitleCue>) {
        if (activeCues == cues) return
        activeCues = cues
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (activeCues.isEmpty() || width <= 0 || height <= 0) return

        // 以屏幕高度 4.6% 为 100% 基准字号，适配 720p / 1080p / 4K 电视屏
        val basePx = height * 0.046f * (settings.scalePercent / 100f)
        val maxLineWidth = width * 0.88f

        val bottomCues = activeCues.filter { !it.alignTop }
        val topCues = activeCues.filter { it.alignTop }

        if (bottomCues.isNotEmpty()) {
            val rows = buildMeasuredRows(bottomCues, basePx, maxLineWidth)
            val marginPx = height * (settings.bottomMarginPercent / 100f)
            val totalHeight = rows.sumOf { it.lineHeight.toDouble() }.toFloat()
            val startY = (height - marginPx - totalHeight).coerceAtLeast(height * 0.05f)
            drawRows(canvas, rows, startY)
        }

        if (topCues.isNotEmpty()) {
            val rows = buildMeasuredRows(topCues, basePx, maxLineWidth)
            drawRows(canvas, rows, height * 0.06f)
        }
    }

    private fun buildMeasuredRows(
        cues: List<SubtitleCue>,
        basePx: Float,
        maxWidth: Float
    ): List<MeasuredRow> {
        val result = mutableListOf<MeasuredRow>()
        for (cue in cues) {
            for (line in cue.lines) {
                wrapLine(line, basePx, maxWidth, result)
            }
        }
        return result
    }

    private fun wrapLine(
        line: SubtitleLine,
        basePx: Float,
        maxWidth: Float,
        out: MutableList<MeasuredRow>
    ) {
        var curSpans = mutableListOf<SubtitleSpan>()
        var curWidth = 0f

        fun flushRow() {
            if (curSpans.isEmpty()) return
            var maxPx = basePx
            for (sp in curSpans) {
                val px = resolveFontPx(basePx, sp)
                if (px > maxPx) maxPx = px
            }
            out.add(MeasuredRow(curSpans, curWidth, maxPx, maxPx * 1.28f))
            curSpans = mutableListOf()
            curWidth = 0f
        }

        for (span in line.spans) {
            val px = resolveFontPx(basePx, span)
            fillPaint.textSize = px
            val fullW = fillPaint.measureText(span.text)
            if (curWidth + fullW <= maxWidth) {
                curSpans.add(span)
                curWidth += fullW
                continue
            }

            // 逐字符换行（兼顾中文与英文长句）
            val text = span.text
            var start = 0
            while (start < text.length) {
                val avail = (maxWidth - curWidth).coerceAtLeast(px)
                var count = fillPaint.breakText(text, start, text.length, true, avail, null)
                if (count <= 0) count = 1
                // 英文尽量在空格处断行
                if (start + count < text.length && text[start + count - 1].isLetterOrDigit()) {
                    val lastSpace = text.lastIndexOf(' ', start + count - 1)
                    if (lastSpace > start) {
                        count = lastSpace - start + 1
                    }
                }
                val seg = text.substring(start, start + count)
                val segW = fillPaint.measureText(seg)
                curSpans.add(span.copy(text = seg))
                curWidth += segW
                start += count
                if (start < text.length) {
                    flushRow()
                }
            }
        }
        flushRow()
    }

    private fun drawRows(canvas: Canvas, rows: List<MeasuredRow>, startY: Float) {
        if (rows.isEmpty()) return
        val padH = height * 0.018f
        val padV = height * 0.010f

        // 统一半透明或深黑底框（按整块内容最大宽度绘制，视觉最整洁）
        if (settings.bgMode > 0) {
            val maxRowW = rows.maxOf { it.totalWidth }
            val totalH = rows.sumOf { it.lineHeight.toDouble() }.toFloat()
            val left = (width - maxRowW) / 2f - padH
            val right = (width + maxRowW) / 2f + padH
            val rect = RectF(left, startY - padV, right, startY + totalH + padV)
            bgPaint.color = if (settings.bgMode == 1) Color.argb(135, 0, 0, 0) else Color.argb(215, 0, 0, 0)
            val radius = height * 0.012f
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
        }

        val strokeFactor = when (settings.strokeMode) {
            1 -> 0.10f
            2 -> 0.18f
            else -> 0f
        }

        var yCursor = startY
        for (row in rows) {
            var xCursor = (width - row.totalWidth) / 2f
            // 底部基线对齐，保证同一行内中英文大小混排时下沿整齐
            val baseline = yCursor + row.maxFontPx * 1.02f

            for (span in row.spans) {
                val px = resolveFontPx(
                    height * 0.046f * (settings.scalePercent / 100f),
                    span
                )
                fillPaint.textSize = px
                fillPaint.color = resolveColor(span)

                if (strokeFactor > 0f) {
                    strokePaint.textSize = px
                    strokePaint.strokeWidth = (px * strokeFactor).coerceAtLeast(2f)
                    canvas.drawText(span.text, xCursor, baseline, strokePaint)
                }
                canvas.drawText(span.text, xCursor, baseline, fillPaint)
                xCursor += fillPaint.measureText(span.text)
            }
            yCursor += row.lineHeight
        }
    }

    private fun resolveFontPx(basePx: Float, span: SubtitleSpan): Float {
        return if (settings.preserveAssStyle) {
            (basePx * span.relativeScale).coerceAtLeast(12f)
        } else {
            basePx
        }
    }

    private fun resolveColor(span: SubtitleSpan): Int {
        return if (settings.preserveAssStyle && span.colorOverride != null) {
            span.colorOverride
        } else {
            settings.colorValue()
        }
    }
}

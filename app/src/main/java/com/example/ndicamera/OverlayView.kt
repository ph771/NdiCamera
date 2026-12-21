package com.example.ndicamera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

enum class GuideType { NONE, RULE_OF_THIRDS, CROSSHAIR, RATIO_16_9, RATIO_9_16, RATIO_1_1 }

class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        const val ZEBRA_COLS = 64
        const val ZEBRA_ROWS = 36
    }

    var guideType: GuideType = GuideType.NONE
        set(value) {
            if (field != value) {
                field = value
                updateSelfVisibility()
                invalidate()
            }
        }

    var showZebra: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                updateSelfVisibility()
                invalidate()
            }
        }

    // Desativado por padrao para economizar GPU/compositor em celulares mais fracos
    var showVuMeter: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                updateSelfVisibility()
                invalidate()
            }
        }

    private val zebraGrid = BooleanArray(ZEBRA_COLS * ZEBRA_ROWS)
    private var currentAudioDb: Float = -60f
    private var isAudioMuted: Boolean = false

    private val linePaint = Paint().apply {
        color = Color.parseColor("#B3FFFFFF")
        strokeWidth = 2f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    private val maskPaint = Paint().apply {
        color = Color.parseColor("#B3000000")
        style = Paint.Style.FILL
    }

    private val zebraPaint = Paint().apply {
        color = Color.parseColor("#80FFD600")
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }

    private val vuBgPaint = Paint().apply {
        color = Color.parseColor("#B3000000")
        style = Paint.Style.FILL
    }

    private val vuGreenPaint = Paint().apply {
        color = Color.parseColor("#FF43A047")
        style = Paint.Style.FILL
    }

    private val vuYellowPaint = Paint().apply {
        color = Color.parseColor("#FFFFD600")
        style = Paint.Style.FILL
    }

    private val vuRedPaint = Paint().apply {
        color = Color.parseColor("#FFE53935")
        style = Paint.Style.FILL
    }

    init {
        updateSelfVisibility()
    }

    fun hasActiveOverlay(): Boolean = guideType != GuideType.NONE || showZebra || showVuMeter

    private fun updateSelfVisibility() {
        visibility = if (hasActiveOverlay()) VISIBLE else GONE
    }

    fun updateZebraGrid(grid: BooleanArray) {
        if (!showZebra) return
        System.arraycopy(grid, 0, zebraGrid, 0, minOf(grid.size, zebraGrid.size))
        invalidate()
    }

    fun updateAudioLevel(db: Float, muted: Boolean) {
        if (!showVuMeter) return
        currentAudioDb = db
        isAudioMuted = muted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!hasActiveOverlay()) return
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        when (guideType) {
            GuideType.RULE_OF_THIRDS -> {
                canvas.drawLine(w / 3f, 0f, w / 3f, h, linePaint)
                canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, linePaint)
                canvas.drawLine(0f, h / 3f, w, h / 3f, linePaint)
                canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, linePaint)
            }
            GuideType.CROSSHAIR -> {
                val cx = w / 2f
                val cy = h / 2f
                val size = 40f
                canvas.drawLine(cx - size, cy, cx + size, cy, linePaint)
                canvas.drawLine(cx, cy - size, cx, cy + size, linePaint)
            }
            GuideType.RATIO_16_9 -> drawAspectMask(canvas, w, h, 16f / 9f)
            GuideType.RATIO_9_16 -> drawAspectMask(canvas, w, h, 9f / 16f)
            GuideType.RATIO_1_1 -> drawAspectMask(canvas, w, h, 1f)
            GuideType.NONE -> {}
        }

        if (showZebra) {
            drawZebraGrid(canvas, w, h)
        }

        if (showVuMeter) {
            drawVuMeter(canvas, w, h)
        }
    }

    private fun drawAspectMask(canvas: Canvas, w: Float, h: Float, targetRatio: Float) {
        val currentRatio = w / h
        if (currentRatio > targetRatio) {
            val targetW = h * targetRatio
            val margin = (w - targetW) / 2f
            canvas.drawRect(0f, 0f, margin, h, maskPaint)
            canvas.drawRect(w - margin, 0f, w, h, maskPaint)
        } else if (currentRatio < targetRatio) {
            val targetH = w / targetRatio
            val margin = (h - targetH) / 2f
            canvas.drawRect(0f, 0f, w, margin, maskPaint)
            canvas.drawRect(0f, h - margin, w, h, maskPaint)
        }
    }

    private fun drawZebraGrid(canvas: Canvas, w: Float, h: Float) {
        val blockW = w / ZEBRA_COLS
        val blockH = h / ZEBRA_ROWS

        for (r in 0 until ZEBRA_ROWS) {
            val rowOffset = r * ZEBRA_COLS
            for (c in 0 until ZEBRA_COLS) {
                if (zebraGrid[rowOffset + c]) {
                    val left = c * blockW
                    val top = r * blockH
                    canvas.drawLine(left, top + blockH, left + blockW, top, zebraPaint)
                }
            }
        }
    }

    private fun drawVuMeter(canvas: Canvas, w: Float, h: Float) {
        val meterW = 12f
        val meterH = 140f
        val rightMargin = 20f
        val topMargin = h / 2f - meterH / 2f

        val left = w - rightMargin - meterW
        val right = w - rightMargin
        val bottom = topMargin + meterH

        canvas.drawRect(left - 4f, topMargin - 4f, right + 4f, bottom + 4f, vuBgPaint)

        if (isAudioMuted) return

        val normalized = ((currentAudioDb + 60f) / 60f).coerceIn(0f, 1f)
        val fillH = meterH * normalized
        val fillTop = bottom - fillH

        val paint = when {
            currentAudioDb > -3f -> vuRedPaint
            currentAudioDb > -12f -> vuYellowPaint
            else -> vuGreenPaint
        }

        canvas.drawRect(left, fillTop, right, bottom, paint)
    }
}

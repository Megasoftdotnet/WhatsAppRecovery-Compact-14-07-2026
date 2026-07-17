package com.example.whatsapprecovery

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max

class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val inactivePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(160, 170, 175)
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 5f
        }

    private val activePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(18, 140, 126)
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 5f
        }

    private var progress: Float = 0f

    private var bars: IntArray =
        IntArray(36) { index ->
            8 + abs(((index * 37) % 28))
        }

    fun setProgress(
        value: Float
    ) {
        progress =
            value.coerceIn(0f, 1f)

        invalidate()
    }

    fun setSeed(
        seedText: String
    ) {
        val seed =
            abs(seedText.hashCode())

        bars =
            IntArray(36) { index ->
                8 + abs(((seed + index * 31) % 34))
            }

        invalidate()
    }

    override fun onDraw(
        canvas: Canvas
    ) {
        super.onDraw(canvas)

        if (width <= 0 || height <= 0) {
            return
        }

        val centerY =
            height / 2f

        val barCount =
            bars.size

        val gap =
            width.toFloat() / barCount

        val activeBars =
            (barCount * progress).toInt()

        for (index in 0 until barCount) {
            val barHeight =
                max(8f, bars[index].toFloat())

            val x =
                gap * index + gap / 2f

            val paint =
                if (index <= activeBars) {
                    activePaint
                } else {
                    inactivePaint
                }

            canvas.drawLine(
                x,
                centerY - barHeight / 2f,
                x,
                centerY + barHeight / 2f,
                paint
            )
        }
    }
}
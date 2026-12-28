package com.optik.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Draws the rule-of-thirds grid and the focus ring on top of the camera picture. */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    var showGrid = false
        set(v) { field = v; invalidate() }

    private var ringX = -1f
    private var ringY = -1f
    private var ringColor = Color.WHITE
    private var ringUntil = 0L

    private val d = resources.displayMetrics.density
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF; strokeWidth = 1f * d; style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f * d; style = Paint.Style.STROKE
    }

    init { isClickable = false; isFocusable = false }

    /** Live tint of everything the object-removal agent will make disappear (upright, any size). */
    private var removalMask: Bitmap? = null
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val maskMatrix = Matrix()

    fun setRemovalMask(mask: Bitmap?) {
        val old = removalMask
        removalMask = mask
        if (old != null && old !== mask) old.recycle()
        invalidate()
    }

    /** nx, ny normalised (0..1) in view coordinates. */
    fun showFocusRing(nx: Float, ny: Float, color: Int, holdMs: Long = 1500) {
        ringX = nx; ringY = ny; ringColor = color
        ringUntil = System.currentTimeMillis() + holdMs
        invalidate()
    }

    fun setRingColor(color: Int) {
        if (ringColor != color && System.currentTimeMillis() < ringUntil) {
            ringColor = color; invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        removalMask?.let { m ->
            // same mapping as PreviewView "fillCenter": scale to cover, centre, crop
            val sc = maxOf(w / m.width, h / m.height)
            maskMatrix.setScale(sc, sc)
            maskMatrix.postTranslate((w - m.width * sc) / 2f, (h - m.height * sc) / 2f)
            canvas.drawBitmap(m, maskMatrix, maskPaint)
        }
        if (showGrid) {
            for (i in 1..2) {
                canvas.drawLine(w * i / 3, 0f, w * i / 3, h, gridPaint)
                canvas.drawLine(0f, h * i / 3, w, h * i / 3, gridPaint)
            }
        }
        val now = System.currentTimeMillis()
        if (ringX >= 0 && now < ringUntil) {
            ringPaint.color = ringColor
            val r = 36f * d
            canvas.drawCircle(ringX * w, ringY * h, r, ringPaint)
            canvas.drawCircle(ringX * w, ringY * h, 3f * d, ringPaint)
            postInvalidateDelayed(ringUntil - now)
        }
    }
}

package com.optik.app.agents

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlin.math.abs

/** What the agents know about the current live frame. All values are normalised. */
data class FrameStats(
    /** Centre-weighted mean brightness, 0..1. */
    val brightness: Float,
    /** Share of pixels that are blown out (near white). */
    val highlightClip: Float,
    /** Share of pixels that are crushed (near black). */
    val shadowClip: Float,
    /** Focus measure: variance of the Laplacian in the metering region (higher = sharper). */
    val sharpness: Float,
    /** Mean frame-to-frame change, 0..1 (hand shake or a moving subject). */
    val motion: Float,
    val timestampMs: Long,
)

/**
 * Runs on every preview frame (low resolution, Y plane only) and feeds the agents.
 * Fully offline: plain image statistics, no network, no cloud.
 *
 * [region] is the metering region in normalised analysis-image coordinates; it follows
 * the point the user tapped, otherwise the centre of the frame.
 */
class FrameAnalyzer(private val onStats: (FrameStats) -> Unit) : ImageAnalysis.Analyzer {

    /** Focus/metering point in normalised *display* coordinates (0..1, portrait as the user sees it). */
    @Volatile var regionCenterX = 0.5f
    @Volatile var regionCenterY = 0.5f

    /** Visible share of the width/height: with AI zoom only the centre counts for sharpness and light. */
    @Volatile var visible = 1f

    /** Optional extra work on the live frame (object detection preview); runs before the frame is closed. */
    @Volatile var frameHook: ((ImageProxy) -> Unit)? = null

    /** Display coordinates -> analysis-image coordinates, depending on sensor rotation. */
    private fun toImage(u: Float, v: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
        90 -> v to 1f - u
        180 -> 1f - u to 1f - v
        270 -> 1f - v to u
        else -> u to v
    }

    private val gridW = 24
    private val gridH = 18
    private var prevGrid: FloatArray? = null

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            val w = image.width
            val h = image.height

            // --- Metering region (40% of the visible frame around the focus point) ---
            val shown = visible
            val rw = (w * 0.4f * shown).toInt()
            val rh = (h * 0.4f * shown).toInt()
            val (ix, iy) = toImage(regionCenterX, regionCenterY, image.imageInfo.rotationDegrees)
            val cx = (ix * w).toInt().coerceIn(rw / 2 + 1, w - rw / 2 - 2)
            val cy = (iy * h).toInt().coerceIn(rh / 2 + 1, h - rh / 2 - 2)
            val x0 = cx - rw / 2
            val y0 = cy - rh / 2

            var sum = 0L
            var count = 0
            var hi = 0
            var lo = 0
            var lapSum = 0.0
            var lapSq = 0.0
            var lapN = 0

            fun px(x: Int, y: Int): Int = buf.get(y * rowStride + x * pixStride).toInt() and 0xFF

            var y = y0
            while (y < y0 + rh) {
                var x = x0
                while (x < x0 + rw) {
                    val c = px(x, y)
                    sum += c; count++
                    if (c >= 250) hi++
                    if (c <= 6) lo++
                    val lap = 4 * c - px(x - 1, y) - px(x + 1, y) - px(x, y - 1) - px(x, y + 1)
                    lapSum += lap
                    lapSq += lap.toDouble() * lap
                    lapN++
                    x += 2
                }
                y += 2
            }

            // Whole-frame brightness too, so a bright sky does not fool a dark subject (and vice versa).
            var fullSum = 0L
            var fullN = 0
            val grid = FloatArray(gridW * gridH)
            for (gy in 0 until gridH) {
                val sy = (h * (0.5f + ((gy + 0.5f) / gridH - 0.5f) * shown)).toInt()
                for (gx in 0 until gridW) {
                    val sx = (w * (0.5f + ((gx + 0.5f) / gridW - 0.5f) * shown)).toInt()
                    val v = px(sx, sy)
                    grid[gy * gridW + gx] = v / 255f
                    fullSum += v; fullN++
                }
            }

            var motion = 0f
            prevGrid?.let { prev ->
                var d = 0f
                for (i in grid.indices) d += abs(grid[i] - prev[i])
                motion = d / grid.size
            }
            prevGrid = grid

            val centreMean = sum.toFloat() / count / 255f
            val fullMean = fullSum.toFloat() / fullN / 255f
            val mean = lapSum / lapN
            val variance = (lapSq / lapN - mean * mean).toFloat()

            onStats(
                FrameStats(
                    brightness = 0.7f * centreMean + 0.3f * fullMean,
                    highlightClip = hi.toFloat() / count,
                    shadowClip = lo.toFloat() / count,
                    sharpness = variance,
                    motion = motion,
                    timestampMs = System.currentTimeMillis(),
                )
            )
            frameHook?.let { hook -> try { hook(image) } catch (_: Throwable) {} }
        } finally {
            image.close()
        }
    }
}

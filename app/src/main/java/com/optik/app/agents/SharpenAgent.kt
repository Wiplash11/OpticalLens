package com.optik.app.agents

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Classic part of the sharpening: picks the best frame of a series and lifts flat, hazy pictures.
 * The real sharpening is done by [DetailAgent]; the filter below only steps in if that model
 * cannot run on a phone. It works on the finished photo, fully offline on the phone.
 *
 *  1. Burst selection: if several frames were shot, keep the sharpest one.
 *  2. Adaptive sharpening: measures how soft the photo is and sharpens only as much as needed
 *     (soft photo -> stronger), on brightness only so colours don't fringe.
 *  3. Noise gate: tiny differences (sensor noise, especially in the dark) are NOT amplified.
 *  4. Clarity / haze: for flat, low-contrast pictures (fog, haze, backlight) it lifts
 *     local contrast with a wide radius so details stand out again.
 */
object SharpenAgent {

    data class Result(val bitmap: Bitmap, val softness: Float, val amount: Float, val clarity: Float)

    /** Quick sharpness score of a JPEG on a downscaled copy; used to pick the best burst frame. */
    fun score(file: File, zoom: Float = 1f): Float {
        val opts = BitmapFactory.Options().apply { inSampleSize = if (zoom > 1.5f) 2 else 4 }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return 0f
        val s = laplacianStats(bmp, 0.5f / zoom).first
        bmp.recycle()
        return s
    }

    /** Returns (variance of Laplacian, stddev of luma) on a centre crop ([share] of width and height). */
    private fun laplacianStats(bmp: Bitmap, share: Float = 0.5f): Pair<Float, Float> {
        val w = bmp.width
        val h = bmp.height
        val cw = (w * share).toInt()
        val ch = (h * share).toInt()
        val x0 = (w - cw) / 2
        val y0 = (h - ch) / 2
        val px = IntArray(cw * ch)
        bmp.getPixels(px, 0, cw, x0, y0, cw, ch)
        val y = IntArray(px.size) { luma(px[it]) }
        var s = 0.0; var s2 = 0.0; var n = 0
        var m = 0.0; var m2 = 0.0
        for (j in 1 until ch - 1) for (i in 1 until cw - 1) {
            val k = j * cw + i
            val c = y[k]
            val l = 4 * c - y[k - 1] - y[k + 1] - y[k - cw] - y[k + cw]
            s += l; s2 += l.toDouble() * l; n++
            m += c; m2 += c.toDouble() * c
        }
        val mean = s / n
        val mm = m / n
        return (s2 / n - mean * mean).toFloat() to sqrt(maxOf(0.0, m2 / n - mm * mm)).toFloat()
    }

    fun process(file: File): Result {
        val src = BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalStateException("Foto konnte nicht gelesen werden")
        val bmp = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true).also { src.recycle() }
        return process(bmp)
    }

    /** Sharpens a mutable ARGB_8888 bitmap in place (also used after object removal). */
    fun process(bmp: Bitmap, clarityOnly: Boolean = false): Result {

        // Measure on a small copy, scaled to a common size so thresholds don't depend on megapixels.
        val small = Bitmap.createScaledBitmap(bmp, 1024, (1024f * bmp.height / bmp.width).toInt(), true)
        val (lapVar, contrast) = laplacianStats(small)
        small.recycle()

        // softness 0 (crisp) .. 1 (very soft)
        val softness = (1f - (lapVar / 900f)).coerceIn(0f, 1f)
        val amount = if (clarityOnly) 0f else 0.35f + 0.9f * softness              // 0.35 .. 1.25
        val clarity = if (contrast < 42f) ((42f - contrast) / 42f * 0.6f).coerceIn(0f, 0.45f) else 0f

        if (clarityOnly && clarity == 0f) return Result(bmp, softness, amount, clarity)

        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        val y = IntArray(px.size)
        for (i in px.indices) y[i] = luma(px[i])

        val tmp = IntArray(px.size)
        val fine = IntArray(px.size)
        boxBlur(y, fine, tmp, w, h, 1)

        val wide: IntArray? = if (clarity > 0f) {
            val r = maxOf(8, minOf(w, h) / 60)
            IntArray(px.size).also { boxBlur(y, it, tmp, w, h, r) }
        } else null

        val gate = 2 // noise threshold in luma levels: smaller differences are treated as noise
        for (i in px.indices) {
            val c = y[i]
            var dFine = c - fine[i]
            dFine = if (abs(dFine) <= gate) 0 else dFine - if (dFine > 0) gate else -gate
            var delta = amount * dFine
            if (wide != null) delta += clarity * (c - wide[i])
            val d = delta.toInt()
            if (d == 0) continue
            val p = px[i]
            val r = clamp(((p shr 16) and 0xFF) + d)
            val g = clamp(((p shr 8) and 0xFF) + d)
            val b = clamp((p and 0xFF) + d)
            px[i] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return Result(bmp, softness, amount, clarity)
    }

    private fun luma(p: Int): Int =
        (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    /** Separable box blur with running sums: O(pixels) whatever the radius. */
    private fun boxBlur(src: IntArray, dst: IntArray, tmp: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (j in 0 until h) {
            val row = j * w
            var acc = 0
            for (k in -r..r) acc += src[row + k.coerceIn(0, w - 1)]
            for (i in 0 until w) {
                tmp[row + i] = acc / div
                val add = (i + r + 1).coerceAtMost(w - 1)
                val sub = (i - r).coerceAtLeast(0)
                acc += src[row + add] - src[row + sub]
            }
        }
        for (i in 0 until w) {
            var acc = 0
            for (k in -r..r) acc += tmp[k.coerceIn(0, h - 1) * w + i]
            for (j in 0 until h) {
                dst[j * w + i] = acc / div
                val add = (j + r + 1).coerceAtMost(h - 1)
                val sub = (j - r).coerceAtLeast(0)
                acc += tmp[add * w + i] - tmp[sub * w + i]
            }
        }
    }
}

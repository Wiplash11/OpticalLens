package com.optik.app.agents

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Light agent for the finished photo, fully offline: brings back what the exposure alone cannot,
 * for example a dark person in front of a bright sky. Dark areas are lifted, very bright ones are
 * toned down, each only as much as the photo needs; a well exposed photo stays untouched.
 *
 * This is an image algorithm, not a neural network. Areas that are pure white or black in the
 * original contain no information and cannot be restored.
 */
object ToneAgent {

    /** Changes [p] in place; returns false if the light was already fine. */
    fun balance(p: Pixels): Boolean {
        val scale = min(1f, 256f / max(p.width, p.height))
        val gw = max(2, (p.width * scale).toInt())
        val gh = max(2, (p.height * scale).toInt())
        val small = DetailAgent.resizeArea(p, gw, gh)
        val y = FloatArray(gw * gh) { luma(small.data[it]) / 255f }

        val mean = y.average().toFloat()
        val dark = y.count { it < 0.25f }.toFloat() / y.size
        val bright = y.count { it > 0.88f }.toFloat() / y.size
        // Whole picture: gentle brightness curve towards a pleasant average (night stays night).
        val gamma = when {
            mean < 0.33f -> (ln(0.38f) / ln(mean.coerceAtLeast(0.05f))).coerceIn(0.62f, 1f)
            mean > 0.68f -> (ln(0.62f) / ln(mean.coerceAtMost(0.97f))).coerceIn(1f, 1.5f)
            else -> 1f
        }
        // Parts of the picture: dark areas next to bright ones (backlight).
        val lift = if (mean >= 0.2f) ((dark - 0.12f) / 0.35f).coerceIn(0f, 1f) * 0.9f else 0.3f
        val calm = ((bright - 0.05f) / 0.25f).coerceIn(0f, 1f) * 0.12f
        if (gamma == 1f && lift < 0.03f && calm < 0.01f) return false

        // Edge-preserving base brightness (guided filter), so no halos appear around people.
        val base = guided(y, gw, gh, max(4, max(gw, gh) / 20))
        val gain = FloatArray(base.size) {
            val b = base[it].coerceIn(0.02f, 1f)
            val g = b.pow(gamma)
            val shadow = ((0.45f - b) / 0.45f).coerceIn(0f, 1f)
            val high = ((b - 0.78f) / 0.22f).coerceIn(0f, 1f)
            (g / b * (1f + lift * shadow) * (1f - calm * high)).coerceIn(0.7f, 2.6f)
        }
        val sx = gw.toFloat() / p.width
        val sy = gh.toFloat() / p.height
        for (j in 0 until p.height) {
            val fy = ((j + 0.5f) * sy - 0.5f).coerceIn(0f, gh - 1f)
            val y0 = fy.toInt(); val y1 = min(y0 + 1, gh - 1); val ay = fy - y0
            for (i in 0 until p.width) {
                val fx = ((i + 0.5f) * sx - 0.5f).coerceIn(0f, gw - 1f)
                val x0 = fx.toInt(); val x1 = min(x0 + 1, gw - 1); val ax = fx - x0
                val k = (gain[y0 * gw + x0] * (1 - ax) + gain[y0 * gw + x1] * ax) * (1 - ay) +
                    (gain[y1 * gw + x0] * (1 - ax) + gain[y1 * gw + x1] * ax) * ay
                val c = p.data[j * p.width + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                // Never push a colour into white: limit the gain by the brightest channel.
                val m = max(r, max(g, b))
                val f = if (k > 1f && m * k > 235f) max(1f, (235f + (m * k - 235f) * 0.2f).coerceAtMost(255f) / m) else k
                p.data[j * p.width + i] = (0xFF shl 24) or
                    (min(255, (r * f + 0.5f).toInt()) shl 16) or (min(255, (g * f + 0.5f).toInt()) shl 8) or min(255, (b * f + 0.5f).toInt())
            }
        }
        return true
    }

    private fun ln(v: Float) = kotlin.math.ln(v)

    private fun luma(c: Int) = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) / 256f

    private fun guided(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val m = blur(a, w, h, r)
        val sq = blur(FloatArray(a.size) { a[it] * a[it] }, w, h, r)
        val k = FloatArray(a.size) { val v = max(0f, sq[it] - m[it] * m[it]); v / (v + 0.01f) }
        val off = blur(FloatArray(a.size) { m[it] * (1 - k[it]) }, w, h, r)
        val mk = blur(k, w, h, r)
        return FloatArray(a.size) { mk[it] * a[it] + off[it] }
    }

    private fun blur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val t = FloatArray(a.size)
        val o = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (i in max(0, x - r)..min(w - 1, x + r)) { s += a[y * w + i]; n++ }
            t[y * w + x] = s / n
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (i in max(0, y - r)..min(h - 1, y + r)) { s += t[i * w + x]; n++ }
            o[y * w + x] = s / n
        }
        return o
    }
}

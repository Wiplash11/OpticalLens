package com.optik.app.agents

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Plain ARGB picture; keeps the agent free of Android classes so it can be tested on a PC. */
class Pixels(val width: Int, val height: Int, val data: IntArray)

/**
 * AI sharpening and AI zoom, fully offline on the phone.
 *
 * Uses the neural network "realesr-general-x4v3" (Real-ESRGAN, BSD-3-Clause, 4.9 MB, bundled).
 * It redraws a small picture four times larger with crisp edges and textures.
 *
 *  - Sharpening: [measureSoftness] finds out how many pixels of the photo really carry detail.
 *    A blurred photo is reduced to that size (the blur disappears) and redrawn by the network.
 *  - Zoom: the enlarged section is redrawn in the same way instead of just being stretched.
 *  - Where the original is already crisp, most of the original is kept,
 *    so good photos do not get a painted look.
 */
class DetailAgent(private val env: OrtEnvironment, private val session: OrtSession) {

    class Result(val pixels: Pixels, val softness: Float, val workWidth: Int, val workHeight: Int)

    /**
     * Redraws [src] at [outW]×[outH] (same aspect ratio).
     * [budgetMs]: rough upper limit; slower phones work on a smaller picture instead of taking minutes.
     */
    fun enhance(src: Pixels, outW: Int, outH: Int, budgetMs: Long, progress: (Int) -> Unit = {}): Result {
        val softness = measureSoftness(src)
        val srcLong = max(src.width, src.height).toFloat()
        val outLong = max(outW, outH).toFloat()

        // Never more input than the network needs to reach the output with 2x oversampling.
        var workLong = min(srcLong / softness, min(outLong / 2f, MAX_WORK_SIDE.toFloat())).coerceAtLeast(min(srcLong, 256f))
        val msPerPixel = benchmark()
        val affordable = budgetMs / msPerPixel
        val wanted = workLong * workLong * min(src.width, src.height) / srcLong * TILE_OVERHEAD
        if (wanted > affordable) workLong *= kotlin.math.sqrt(affordable / wanted)

        val workW = max(16, (src.width * workLong / srcLong).roundToInt())
        val workH = max(16, (src.height * workLong / srcLong).roundToInt())
        val work = resizeArea(src, workW, workH)
        val keep = keepWeights(src, work)
        val out = IntArray(outW * outH)

        val nx = (workW + CORE - 1) / CORE
        val ny = (workH + CORE - 1) / CORE
        var done = 0
        for (ty in 0 until ny) for (tx in 0 until nx) {
            val cx0 = tx * CORE
            val cy0 = ty * CORE
            val cx1 = min(workW, cx0 + CORE)
            val cy1 = min(workH, cy0 + CORE)
            val x0 = max(0, cx0 - PAD)
            val y0 = max(0, cy0 - PAD)
            val x1 = min(workW, cx1 + PAD)
            val y1 = min(workH, cy1 + PAD)
            val tile = run(work, x0, y0, x1 - x0, y1 - y0)
            paste(tile, (x1 - x0) * SCALE, (y1 - y0) * SCALE, x0, y0,
                cx0, cy0, cx1, cy1, work, src, keep, out, outW, outH)
            done++
            progress(done * 100 / (nx * ny))
        }
        return Result(Pixels(outW, outH, out), softness, workW, workH)
    }

    private fun benchmark(): Float {
        if (msPerPixel <= 0f) {
            val n = 128
            val p = Pixels(n, n, IntArray(n * n) { (0xFF shl 24) or (it * 2654435 and 0xFFFFFF) })
            run(p, 0, 0, n, n) // warm-up
            val t = System.nanoTime()
            run(p, 0, 0, n, n)
            msPerPixel = (System.nanoTime() - t) / 1e6f / (n * n)
        }
        return msPerPixel
    }

    /** One network pass on a section of [p]; returns planar RGB 0..1, four times as wide and high. */
    private fun run(p: Pixels, x0: Int, y0: Int, w: Int, h: Int): FloatArray {
        val n = w * h
        val input = FloatArray(3 * n)
        for (y in 0 until h) for (x in 0 until w) {
            val c = p.data[(y0 + y) * p.width + x0 + x]
            val k = y * w + x
            input[k] = ((c shr 16) and 0xFF) / 255f
            input[n + k] = ((c shr 8) and 0xFF) / 255f
            input[2 * n + k] = (c and 0xFF) / 255f
        }
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
            session.run(mapOf("x" to t)).use { r ->
                val fb = (r.get(0) as OnnxTensor).floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
    }

    /** Resamples the core of a finished tile into the output and mixes in the crisp parts of the original. */
    private fun paste(
        tile: FloatArray, tw: Int, th: Int, tileX: Int, tileY: Int,
        cx0: Int, cy0: Int, cx1: Int, cy1: Int,
        work: Pixels, src: Pixels, keep: FloatArray, out: IntArray, outW: Int, outH: Int,
    ) {
        val n = tw * th
        val ox0 = (cx0.toLong() * outW / work.width).toInt()
        val ox1 = (cx1.toLong() * outW / work.width).toInt()
        val oy0 = (cy0.toLong() * outH / work.height).toInt()
        val oy1 = (cy1.toLong() * outH / work.height).toInt()
        val toWorkX = work.width.toFloat() / outW
        val toWorkY = work.height.toFloat() / outH
        val toSrcX = src.width.toFloat() / outW
        val toSrcY = src.height.toFloat() / outH
        // More than two network pixels per output pixel: average a 2x2 pattern of samples.
        val spread = toWorkX * SCALE / 4f
        val fine = spread > 0.3f
        for (oy in oy0 until oy1) {
            val wy = (oy + 0.5f) * toWorkY
            val ty = (wy - tileY) * SCALE - 0.5f
            for (ox in ox0 until ox1) {
                val wx = (ox + 0.5f) * toWorkX
                val tx = (wx - tileX) * SCALE - 0.5f
                var r = 0f; var g = 0f; var b = 0f
                if (fine) {
                    for (s in 0..3) {
                        val sx = tx + if (s and 1 == 0) -spread else spread
                        val sy = ty + if (s < 2) -spread else spread
                        r += planar(tile, 0, tw, th, sx, sy)
                        g += planar(tile, n, tw, th, sx, sy)
                        b += planar(tile, 2 * n, tw, th, sx, sy)
                    }
                    r *= 63.75f; g *= 63.75f; b *= 63.75f
                } else {
                    r = planar(tile, 0, tw, th, tx, ty) * 255f
                    g = planar(tile, n, tw, th, tx, ty) * 255f
                    b = planar(tile, 2 * n, tw, th, tx, ty) * 255f
                }
                val k = bilinear(keep, work.width, work.height, wx - 0.5f, wy - 0.5f)
                if (k > 0.01f) {
                    val s = samplePixel(src, (ox + 0.5f) * toSrcX - 0.5f, (oy + 0.5f) * toSrcY - 0.5f)
                    r += (((s shr 16) and 0xFF) - r) * k
                    g += (((s shr 8) and 0xFF) - g) * k
                    b += ((s and 0xFF) - b) * k
                }
                out[oy * outW + ox] = (0xFF shl 24) or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
            }
        }
    }

    companion object {
        const val MODEL = "models/realesr_general_x4v3.onnx"
        const val SCALE = 4
        private const val CORE = 160
        private const val PAD = 16
        private const val TILE_OVERHEAD = 1.44f
        private const val MAX_WORK_SIDE = 2048

        /** Share of the original kept where it is already crisp. */
        private const val MAX_KEEP = 0.75f

        @Volatile private var msPerPixel = 0f
        @Volatile private var shared: DetailAgent? = null

        /** One shared instance for the whole app; null if the model is missing or cannot run. */
        @Synchronized
        fun get(context: Context): DetailAgent? {
            shared?.let { return it }
            return try {
                val bytes = context.applicationContext.assets.open(MODEL).use { it.readBytes() }
                create(bytes).also { shared = it }
            } catch (_: Throwable) {
                null
            }
        }

        fun create(model: ByteArray): DetailAgent {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return DetailAgent(env, env.createSession(model, opts))
        }

        private fun byte(v: Float) = (v + 0.5f).toInt().coerceIn(0, 255)

        private fun luma(p: Int): Int =
            (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8

        /**
         * How far the photo can be reduced without losing real detail: 1 = every pixel is crisp,
         * 4 = four times fewer pixels per side would show the same (blurred or digitally zoomed).
         * Judged on the most detailed blocks, so a blurred background behind a crisp subject is fine.
         */
        fun measureSoftness(src: Pixels): Float {
            var best = 1f
            for (f in floatArrayOf(1.5f, 2f, 2.5f, 3f, 4f, 5f, 6f)) {
                if (min(src.width, src.height) / f < 48) break
                if (lostDetail(src, f) > LOST_LIMIT) break
                best = f
            }
            return best
        }

        /** Share of local contrast that disappears when the photo is reduced by [f] and enlarged again. */
        fun lostDetail(src: Pixels, f: Float): Float {
            val block = 32
            val lost = ArrayList<Pair<Float, Float>>()
            val gx = src.width / block
            val gy = src.height / block
            val step = max(1, kotlin.math.sqrt(gx * gy / 1500f).toInt())
            // Sections of the picture are reduced one by one: fast and little memory.
            val pad = 16
            var by = 1
            while (by < gy - 1) {
                var bx = 1
                while (bx < gx - 1) {
                    val x0 = bx * block - pad
                    val y0 = by * block - pad
                    val size = block + 2 * pad
                    if (x0 >= 0 && y0 >= 0 && x0 + size <= src.width && y0 + size <= src.height) {
                        lost += blockLoss(src, x0, y0, size, pad, f)
                    }
                    bx += step
                }
                by += step
            }
            if (lost.isEmpty()) return 1f
            // most detailed fifth of the picture
            lost.sortByDescending { it.second }
            val top = lost.subList(0, max(1, lost.size / 5))
            val residual = top.sumOf { it.first.toDouble() }
            val contrast = top.sumOf { it.second.toDouble() }
            return if (contrast < 1e-3) 0f else (residual / contrast).toFloat()
        }

        private fun blockLoss(src: Pixels, x0: Int, y0: Int, size: Int, pad: Int, f: Float): Pair<Float, Float> {
            val a = FloatArray(size * size) { luma(src.data[(y0 + it / size) * src.width + x0 + it % size]).toFloat() }
            // Gaussian low-pass whose width matches a reduction by f
            val sigma = 0.45f * f
            val r = min(pad, (sigma * 2.5f).toInt() + 1)
            val k = FloatArray(2 * r + 1) { kotlin.math.exp(-((it - r) * (it - r)) / (2 * sigma * sigma)) }
            val sum = k.sum()
            val tmp = FloatArray(size * size)
            for (y in 0 until size) for (x in pad until size - pad) {
                var s = 0f
                for (i in -r..r) s += a[y * size + x + i] * k[i + r]
                tmp[y * size + x] = s / sum
            }
            var res = 0f
            var con = 0f
            for (y in pad until size - pad) for (x in pad until size - pad) {
                var s = 0f
                for (i in -r..r) s += tmp[(y + i) * size + x] * k[i + r]
                val c = a[y * size + x]
                // small differences are sensor noise, not detail
                res += max(0f, abs(c - s / sum) - NOISE)
                con += max(0f, max(abs(c - a[y * size + x + 8]), abs(c - a[(y + 8) * size + x])) - NOISE)
            }
            val n = ((size - 2 * pad) * (size - 2 * pad)).toFloat()
            return res / n to con / n
        }

        private const val NOISE = 2f
        private const val LOST_LIMIT = 0.07f

        /**
         * Per work pixel: how much of the original to keep (0..[MAX_KEEP]). High where the original shows
         * fine detail that the reduced picture has lost; the noise level of the photo is subtracted.
         */
        private fun keepWeights(src: Pixels, work: Pixels): FloatArray {
            val w = work.width
            val h = work.height
            val e = FloatArray(w * h)
            val cnt = IntArray(w * h)
            val sx = w.toFloat() / src.width
            val sy = h.toFloat() / src.height
            if (sx >= 0.99f) return e // nothing was reduced: the network saw everything
            val wl = FloatArray(w * h) { luma(work.data[it]).toFloat() }
            for (y in 0 until src.height) {
                val fy = (y + 0.5f) * sy
                val cy = min(h - 1, fy.toInt())
                for (x in 0 until src.width) {
                    val fx = (x + 0.5f) * sx
                    val i = cy * w + min(w - 1, fx.toInt())
                    e[i] += abs(luma(src.data[y * src.width + x]) - bilinear(wl, w, h, fx - 0.5f, fy - 0.5f))
                    cnt[i]++
                }
            }
            for (i in e.indices) if (cnt[i] > 0) e[i] /= cnt[i]
            val smooth = boxBlur(e, w, h, 3)
            // noise floor: the quietest tenth of the picture
            val sample = FloatArray(min(20000, smooth.size)) { smooth[(it.toLong() * smooth.size / min(20000, smooth.size)).toInt()] }
            sample.sort()
            val floor = sample[sample.size / 10]
            for (i in smooth.indices) {
                val t = ((smooth[i] - 1.5f * floor - 1f) / 5f).coerceIn(0f, 1f)
                smooth[i] = t * t * (3 - 2 * t) * MAX_KEEP
            }
            return smooth
        }

        private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
            val tmp = FloatArray(a.size)
            val out = FloatArray(a.size)
            val n = (2 * r + 1).toFloat()
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f
                for (i in -r..r) s += a[y * w + (x + i).coerceIn(0, w - 1)]
                tmp[y * w + x] = s / n
            }
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f
                for (i in -r..r) s += tmp[(y + i).coerceIn(0, h - 1) * w + x]
                out[y * w + x] = s / n
            }
            return out
        }

        /** Reduces a picture by averaging the covered area (no jagged edges); also copies 1:1. */
        fun resizeArea(src: Pixels, w: Int, h: Int): Pixels {
            if (w == src.width && h == src.height) return src
            // horizontal pass, row by row, then accumulate vertically
            val sx = src.width.toFloat() / w
            val sy = src.height.toFloat() / h
            val row = FloatArray(w * 3)
            val acc = FloatArray(w * 3)
            val out = IntArray(w * h)
            for (y in 0 until h) {
                acc.fill(0f)
                val y0 = y * sy
                val y1 = min(src.height.toFloat(), (y + 1) * sy)
                var yy = y0.toInt()
                while (yy < y1 && yy < src.height) {
                    val wy = min(y1, yy + 1f) - max(y0, yy.toFloat())
                    if (wy > 0f) {
                        for (x in 0 until w) {
                            val x0 = x * sx
                            val x1 = min(src.width.toFloat(), (x + 1) * sx)
                            var r = 0f; var g = 0f; var b = 0f
                            var xx = x0.toInt()
                            while (xx < x1 && xx < src.width) {
                                val wx = min(x1, xx + 1f) - max(x0, xx.toFloat())
                                val p = src.data[yy * src.width + xx]
                                r += ((p shr 16) and 0xFF) * wx
                                g += ((p shr 8) and 0xFF) * wx
                                b += (p and 0xFF) * wx
                                xx++
                            }
                            row[3 * x] = r; row[3 * x + 1] = g; row[3 * x + 2] = b
                        }
                        for (i in acc.indices) acc[i] += row[i] * wy
                    }
                    yy++
                }
                val norm = 1f / (sx * (y1 - y0))
                for (x in 0 until w) {
                    out[y * w + x] = (0xFF shl 24) or (byte(acc[3 * x] * norm) shl 16) or
                        (byte(acc[3 * x + 1] * norm) shl 8) or byte(acc[3 * x + 2] * norm)
                }
            }
            return Pixels(w, h, out)
        }

        private fun planar(a: FloatArray, off: Int, w: Int, h: Int, x: Float, y: Float): Float {
            val fx = x.coerceIn(0f, w - 1f)
            val fy = y.coerceIn(0f, h - 1f)
            val x0 = fx.toInt(); val y0 = fy.toInt()
            val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
            val ax = fx - x0; val ay = fy - y0
            val top = a[off + y0 * w + x0] * (1 - ax) + a[off + y0 * w + x1] * ax
            val bot = a[off + y1 * w + x0] * (1 - ax) + a[off + y1 * w + x1] * ax
            return top * (1 - ay) + bot * ay
        }

        private fun bilinear(a: FloatArray, w: Int, h: Int, x: Float, y: Float) = planar(a, 0, w, h, x, y)

        private fun samplePixel(p: Pixels, x: Float, y: Float): Int {
            val fx = x.coerceIn(0f, p.width - 1f)
            val fy = y.coerceIn(0f, p.height - 1f)
            val x0 = fx.toInt(); val y0 = fy.toInt()
            val ax = ((fx - x0) * 256).toInt(); val ay = ((fy - y0) * 256).toInt()
            val a = p.data[y0 * p.width + x0]
            if (ax == 0 && ay == 0) return a
            val x1 = min(x0 + 1, p.width - 1); val y1 = min(y0 + 1, p.height - 1)
            val b = p.data[y0 * p.width + x1]
            val c = p.data[y1 * p.width + x0]
            val d = p.data[y1 * p.width + x1]
            fun ch(s: Int): Int {
                val t = ((a shr s) and 0xFF) * (256 - ax) + ((b shr s) and 0xFF) * ax
                val u = ((c shr s) and 0xFF) * (256 - ax) + ((d shr s) and 0xFF) * ax
                return (t * (256 - ay) + u * ay) shr 16
            }
            return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}

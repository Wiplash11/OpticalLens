package com.optik.app.agents

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Fills holes (where people/cars were removed) with plausible background, offline on the phone.
 *
 *  - With the LaMa model (big-lama, Apache-2.0, ONNX, 512×512, ~200 MB, downloaded into the APK
 *    by the GitHub build): a neural network paints street, pavement, walls and so on.
 *  - Without the model (e.g. local build without download): a classic smooth fill
 *    ("push-pull" pyramid). Fine for small holes, blurry for big ones.
 *
 * Pixels are ARGB ints of a [w]×[h] image; [hole] is 1 where content must be invented.
 */
class InpaintAgent private constructor(private val session: OrtSession?) : Closeable {

    val usesNeuralModel get() = session != null

    fun fill(px: IntArray, w: Int, h: Int, hole: ByteArray, progress: (Int, Int) -> Unit = { _, _ -> }) {
        val boxes = regions(hole, w, h)
        boxes.forEachIndexed { i, box ->
            progress(i + 1, boxes.size)
            val s = session
            val done = if (s != null) try { lamaFill(s, px, w, h, hole, box); true } catch (_: Throwable) { false } else false
            if (!done) pushPullFill(px, w, h, hole, box)
        }
    }

    // ------------------------------------------------------------------ regions

    /** Bounding boxes (with context margin) around groups of hole pixels, merged when they overlap. */
    private fun regions(hole: ByteArray, w: Int, h: Int): List<IntArray> {
        val cell = 16
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        val grid = BooleanArray(gw * gh)
        for (y in 0 until h) for (x in 0 until w) if (hole[y * w + x].toInt() != 0) grid[(y / cell) * gw + x / cell] = true
        val seen = BooleanArray(grid.size)
        val boxes = mutableListOf<IntArray>()
        val stack = IntArray(grid.size)
        for (s in grid.indices) {
            if (!grid[s] || seen[s]) continue
            var sp = 0
            stack[sp++] = s; seen[s] = true
            var x0 = gw; var y0 = gh; var x1 = 0; var y1 = 0
            while (sp > 0) {
                val p = stack[--sp]
                val gx = p % gw; val gy = p / gw
                x0 = min(x0, gx); x1 = max(x1, gx); y0 = min(y0, gy); y1 = max(y1, gy)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = gx + dx; val ny = gy + dy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val q = ny * gw + nx
                    if (grid[q] && !seen[q]) { seen[q] = true; stack[sp++] = q }
                }
            }
            // context margin: half the hole size, at least 48 px
            val bw = (x1 - x0 + 1) * cell
            val bh = (y1 - y0 + 1) * cell
            val m = max(48, max(bw, bh) / 2)
            boxes += intArrayOf(
                max(0, x0 * cell - m), max(0, y0 * cell - m),
                min(w, (x1 + 1) * cell + m), min(h, (y1 + 1) * cell + m),
            )
        }
        // merge overlapping boxes
        var merged = true
        while (merged) {
            merged = false
            loop@ for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val a = boxes[i]; val b = boxes[j]
                if (a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3]) {
                    boxes[i] = intArrayOf(min(a[0], b[0]), min(a[1], b[1]), max(a[2], b[2]), max(a[3], b[3]))
                    boxes.removeAt(j)
                    merged = true
                    break@loop
                }
            }
        }
        return boxes
    }

    // ------------------------------------------------------------------ LaMa

    private fun lamaFill(s: OrtSession, px: IntArray, w: Int, h: Int, hole: ByteArray, box: IntArray) {
        val bx = box[0]; val by = box[1]
        val bw = box[2] - box[0]; val bh = box[3] - box[1]
        val n = SIZE * SIZE
        val img = FloatArray(3 * n)
        val msk = FloatArray(n)
        // bilinear-ish downsample (nearest for mask, area-average would be nicer but slower)
        for (j in 0 until SIZE) {
            val sy = by + ((j + 0.5f) * bh / SIZE).toInt().coerceIn(0, bh - 1)
            for (i in 0 until SIZE) {
                val sx = bx + ((i + 0.5f) * bw / SIZE).toInt().coerceIn(0, bw - 1)
                val p = px[sy * w + sx]
                val k = j * SIZE + i
                img[k] = ((p shr 16) and 0xFF) / 255f
                img[n + k] = ((p shr 8) and 0xFF) / 255f
                img[2 * n + k] = (p and 0xFF) / 255f
                msk[k] = if (holeNear(hole, w, h, sx, sy, max(1, bw / SIZE))) 1f else 0f
            }
        }
        for (k in 0 until n) if (msk[k] > 0f) { img[k] = 0f; img[n + k] = 0f; img[2 * n + k] = 0f }

        val env = OrtEnvironment.getEnvironment()
        val names = s.inputNames.toList()
        val maskName = names.firstOrNull { it.contains("mask", true) } ?: names[1]
        val imageName = names.first { it != maskName }
        val out = OnnxTensor.createTensor(env, FloatBuffer.wrap(img), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { ti ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(msk), longArrayOf(1, 1, SIZE.toLong(), SIZE.toLong())).use { tm ->
                s.run(mapOf(imageName to ti, maskName to tm)).use { r ->
                    val fb = (r.get(0) as OnnxTensor).floatBuffer
                    FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        }
        // Some exports return 0..1, others 0..255.
        var peak = 0f
        for (v in out) if (v > peak) peak = v
        val mul = if (peak <= 1.5f) 255f else 1f

        // Paste back: bilinear upsampling, only into hole pixels (plus a soft 2 px seam).
        for (y in by until by + bh) for (x in bx until bx + bw) {
            if (hole[y * w + x].toInt() == 0) continue
            val fx = ((x - bx + 0.5f) * SIZE / bw - 0.5f).coerceIn(0f, SIZE - 1f)
            val fy = ((y - by + 0.5f) * SIZE / bh - 0.5f).coerceIn(0f, SIZE - 1f)
            val r = sample(out, 0, fx, fy) * mul
            val g = sample(out, n, fx, fy) * mul
            val b = sample(out, 2 * n, fx, fy) * mul
            px[y * w + x] = (0xFF shl 24) or (c(r) shl 16) or (c(g) shl 8) or c(b)
        }
    }

    private fun holeNear(hole: ByteArray, w: Int, h: Int, x: Int, y: Int, r: Int): Boolean {
        for (dy in -r..r step max(1, r)) for (dx in -r..r step max(1, r)) {
            val xx = (x + dx).coerceIn(0, w - 1); val yy = (y + dy).coerceIn(0, h - 1)
            if (hole[yy * w + xx].toInt() != 0) return true
        }
        return false
    }

    private fun sample(a: FloatArray, off: Int, fx: Float, fy: Float): Float {
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val x1 = min(x0 + 1, SIZE - 1); val y1 = min(y0 + 1, SIZE - 1)
        val ax = fx - x0; val ay = fy - y0
        val top = a[off + y0 * SIZE + x0] * (1 - ax) + a[off + y0 * SIZE + x1] * ax
        val bot = a[off + y1 * SIZE + x0] * (1 - ax) + a[off + y1 * SIZE + x1] * ax
        return top * (1 - ay) + bot * ay
    }

    private fun c(v: Float) = v.toInt().coerceIn(0, 255)

    // ------------------------------------------------------------------ fallback

    /**
     * Push-pull: build a pyramid of known pixels (averaging), then fill holes from coarse to fine.
     * Gives smooth, colour-correct fills, but no texture.
     */
    private fun pushPullFill(px: IntArray, w: Int, h: Int, hole: ByteArray, box: IntArray) {
        val bw = box[2] - box[0]; val bh = box[3] - box[1]
        val levels = mutableListOf<Array<FloatArray>>() // r,g,b,weight
        var lw = bw; var lh = bh
        var cur = Array(4) { FloatArray(lw * lh) }
        for (y in 0 until bh) for (x in 0 until bw) {
            val k = y * bw + x
            val gi = (box[1] + y) * w + box[0] + x
            if (hole[gi].toInt() == 0) {
                val p = px[gi]
                cur[0][k] = ((p shr 16) and 0xFF).toFloat(); cur[1][k] = ((p shr 8) and 0xFF).toFloat()
                cur[2][k] = (p and 0xFF).toFloat(); cur[3][k] = 1f
            }
        }
        val dims = mutableListOf<IntArray>()
        levels += cur; dims += intArrayOf(lw, lh)
        while (lw > 1 || lh > 1) {
            val nw = max(1, (lw + 1) / 2); val nh = max(1, (lh + 1) / 2)
            val nxt = Array(4) { FloatArray(nw * nh) }
            for (y in 0 until lh) for (x in 0 until lw) {
                val k = y * lw + x; val q = (y / 2) * nw + x / 2
                val wt = cur[3][k]
                if (wt <= 0f) continue
                nxt[0][q] += cur[0][k] * wt; nxt[1][q] += cur[1][k] * wt; nxt[2][q] += cur[2][k] * wt; nxt[3][q] += wt
            }
            for (q in 0 until nw * nh) if (nxt[3][q] > 0f) {
                nxt[0][q] /= nxt[3][q]; nxt[1][q] /= nxt[3][q]; nxt[2][q] /= nxt[3][q]; nxt[3][q] = min(1f, nxt[3][q])
            }
            levels += nxt; dims += intArrayOf(nw, nh)
            cur = nxt; lw = nw; lh = nh
        }
        for (l in levels.size - 2 downTo 0) {
            val a = levels[l]; val (aw, ah) = dims[l].let { it[0] to it[1] }
            val up = levels[l + 1]; val uw = dims[l + 1][0]
            for (y in 0 until ah) for (x in 0 until aw) {
                val k = y * aw + x
                val wt = a[3][k]
                if (wt >= 1f) continue
                val q = (y / 2) * uw + x / 2
                for (ch in 0..2) a[ch][k] = a[ch][k] * wt + up[ch][q] * (1 - wt)
                a[3][k] = 1f
            }
        }
        val base = levels[0]
        for (y in 0 until bh) for (x in 0 until bw) {
            val gi = (box[1] + y) * w + box[0] + x
            if (hole[gi].toInt() == 0) continue
            val k = y * bw + x
            px[gi] = (0xFF shl 24) or (c(base[0][k]) shl 16) or (c(base[1][k]) shl 8) or c(base[2][k])
        }
    }

    override fun close() { session?.close() }

    companion object {
        private const val SIZE = 512
        const val MODEL = "models/lama_fp32.onnx"

        /**
         * Loads LaMa if it is bundled. The 200 MB model is copied once from the APK to app storage
         * (ONNX Runtime needs a real file), afterwards it starts in about a second.
         */
        fun create(context: Context): InpaintAgent {
            val session = try {
                val file = File(context.filesDir, "lama_fp32.onnx")
                if (!file.exists() || file.length() == 0L) {
                    val tmp = File(context.filesDir, "lama_fp32.onnx.part")
                    context.assets.open(MODEL).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
                    tmp.renameTo(file)
                }
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(max(2, min(4, Runtime.getRuntime().availableProcessors())))
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                OrtEnvironment.getEnvironment().createSession(file.absolutePath, opts)
            } catch (_: Throwable) {
                null
            }
            return InpaintAgent(session)
        }
    }
}

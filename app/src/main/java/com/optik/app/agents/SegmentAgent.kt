package com.optik.app.agents

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import com.optik.app.removal.RemovalTarget
import java.io.Closeable

/**
 * Finds people, cars, buses, bikes ... in a picture, fully offline on the phone.
 * Uses Google's DeepLab v3 segmentation model through MediaPipe (model bundled in the APK,
 * app/src/main/assets/models/deeplab_v3.tflite, about 2.8 MB).
 *
 * The model itself works at 257×257, so masks are coarse; [Mask.dilate] grows them a bit so
 * edges, shadows and reflections of a removed car are covered as well.
 */
class SegmentAgent private constructor(private val segmenter: ImageSegmenter) : Closeable {

    /** Label map in the size of the picture that was segmented (one VOC label per pixel). */
    class LabelMap(val width: Int, val height: Int, val labels: ByteArray) {

        /** 1 where a pixel belongs to one of [targets], else 0. */
        fun mask(targets: Set<RemovalTarget>): Mask {
            val lut = RemovalTarget.lookup(targets)
            val m = ByteArray(labels.size)
            for (i in labels.indices) if (lut[labels[i].toInt() and 0xFF]) m[i] = 1
            return Mask(width, height, m)
        }

        /** Counts separate blobs per target (for "3 Autos, 5 Personen erkannt"). */
        fun count(minAreaShare: Float = 0.0015f): Map<RemovalTarget, Int> {
            val seen = BooleanArray(labels.size)
            val out = mutableMapOf<RemovalTarget, Int>()
            val minArea = (labels.size * minAreaShare).toInt().coerceAtLeast(4)
            val stack = IntArray(labels.size)
            for (start in labels.indices) {
                if (seen[start]) continue
                val c = labels[start].toInt() and 0xFF
                val target = if (c == 0) null else RemovalTarget.forClass(c)
                if (target == null) { seen[start] = true; continue }
                var sp = 0
                var area = 0
                fun visit(q: Int) {
                    if (!seen[q] && (labels[q].toInt() and 0xFF) == c) {
                        seen[q] = true
                        stack[sp++] = q
                    }
                }
                stack[sp++] = start
                seen[start] = true
                while (sp > 0) {
                    val p = stack[--sp]
                    area++
                    val x = p % width
                    val y = p / width
                    if (x > 0) visit(p - 1)
                    if (x < width - 1) visit(p + 1)
                    if (y > 0) visit(p - width)
                    if (y < height - 1) visit(p + width)
                }
                if (area >= minArea) out[target] = (out[target] ?: 0) + 1
            }
            return out
        }
    }

    /** Binary mask (1 = remove). Small resolution; sample it with [at] in normalised coordinates. */
    class Mask(val width: Int, val height: Int, val data: ByteArray) {
        val coverage: Float get() = data.count { it.toInt() != 0 }.toFloat() / data.size

        fun at(nx: Float, ny: Float): Boolean {
            val x = (nx * width).toInt().coerceIn(0, width - 1)
            val y = (ny * height).toInt().coerceIn(0, height - 1)
            return data[y * width + x].toInt() != 0
        }

        /** Grows the mask by [r] pixels (square), separable running max. */
        fun dilate(r: Int): Mask {
            if (r <= 0) return this
            val tmp = ByteArray(data.size)
            val out = ByteArray(data.size)
            for (y in 0 until height) {
                // two passes along the row: distance to the nearest masked pixel on each side
                var prev = -100000
                for (x in 0 until width) {
                    if (data[y * width + x].toInt() != 0) prev = x
                    if (x - prev <= r) tmp[y * width + x] = 1
                }
                var next = 100000
                for (x in width - 1 downTo 0) {
                    if (data[y * width + x].toInt() != 0) next = x
                    if (next - x <= r) tmp[y * width + x] = 1
                }
            }
            for (x in 0 until width) {
                var prev = -100000
                for (y in 0 until height) {
                    if (tmp[y * width + x].toInt() != 0) prev = y
                    if (y - prev <= r) out[y * width + x] = 1
                }
                var next = 100000
                for (y in height - 1 downTo 0) {
                    if (tmp[y * width + x].toInt() != 0) next = y
                    if (next - y <= r) out[y * width + x] = 1
                }
            }
            return Mask(width, height, out)
        }
    }

    /** Segments [bmp] (ARGB_8888, upright). Downscales internally to keep it fast. */
    fun labels(bmp: Bitmap, maxSide: Int = 640): LabelMap {
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        val small = if (scale < 1f) {
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1), true)
        } else bmp
        val input = if (small.config == Bitmap.Config.ARGB_8888) small else small.copy(Bitmap.Config.ARGB_8888, false)
        try {
            val result = segmenter.segment(BitmapImageBuilder(input).build())
            val mp = result.categoryMask().get()
            val buf = ByteBufferExtractor.extract(mp)
            buf.rewind()
            val bytes = ByteArray(mp.width * mp.height)
            buf.get(bytes, 0, minOf(bytes.size, buf.remaining()))
            return LabelMap(mp.width, mp.height, bytes)
        } finally {
            if (input !== bmp && input !== small) input.recycle()
            if (small !== bmp) small.recycle()
        }
    }

    /**
     * Finer and more complete than [labels] for the final photo: one pass over the whole picture,
     * then 3×3 overlapping tiles (each half the picture). Small or cut-off people at the edges and
     * feet/legs are found much more reliably this way. Costs ~10 model runs (~0.5 s on a phone).
     */
    fun labelsTiled(bmp: Bitmap, outMaxSide: Int = 720, grid: Int = 3): LabelMap {
        val sc = minOf(1f, outMaxSide.toFloat() / maxOf(bmp.width, bmp.height))
        val ow = (bmp.width * sc).toInt().coerceAtLeast(1)
        val oh = (bmp.height * sc).toInt().coerceAtLeast(1)
        val out = ByteArray(ow * oh)
        paste(labels(bmp, outMaxSide), out, ow, oh, 0, 0, ow, oh, overrideAll = true)

        val tw = bmp.width / 2
        val th = bmp.height / 2
        for (j in 0 until grid) for (i in 0 until grid) {
            val x0 = i * (bmp.width - tw) / (grid - 1)
            val y0 = j * (bmp.height - th) / (grid - 1)
            val tile = Bitmap.createBitmap(bmp, x0, y0, tw, th)
            val lm = try { labels(tile, 400) } finally { tile.recycle() }
            paste(lm, out, ow, oh, (x0 * sc).toInt(), (y0 * sc).toInt(), (tw * sc).toInt(), (th * sc).toInt(), overrideAll = false)
        }
        return LabelMap(ow, oh, out)
    }

    /** Writes [lm] (nearest-neighbour) into the rectangle of [out]; tiles only add found objects. */
    private fun paste(lm: LabelMap, out: ByteArray, ow: Int, oh: Int, rx: Int, ry: Int, rw: Int, rh: Int, overrideAll: Boolean) {
        if (rw <= 0 || rh <= 0) return
        for (y in 0 until rh) {
            val oy = ry + y
            if (oy !in 0 until oh) continue
            val sy = (y * lm.height / rh).coerceIn(0, lm.height - 1)
            for (x in 0 until rw) {
                val ox = rx + x
                if (ox !in 0 until ow) continue
                val sx = (x * lm.width / rw).coerceIn(0, lm.width - 1)
                val v = lm.labels[sy * lm.width + sx]
                if (overrideAll || v.toInt() != 0) out[oy * ow + ox] = v
            }
        }
    }

    override fun close() = segmenter.close()

    companion object {
        const val MODEL = "models/deeplab_v3.tflite"

        fun isAvailable(context: Context): Boolean =
            try { context.assets.open(MODEL).close(); true } catch (_: Exception) { false }

        /** Returns null if the model is missing or the device cannot run it. */
        fun create(context: Context): SegmentAgent? = try {
            val options = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.IMAGE)
                .setOutputCategoryMask(true)
                .setOutputConfidenceMasks(false)
                .build()
            SegmentAgent(ImageSegmenter.createFromOptions(context, options))
        } catch (e: Throwable) { // also a missing native library
            null
        }
    }
}

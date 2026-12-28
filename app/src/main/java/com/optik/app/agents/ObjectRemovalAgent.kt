package com.optik.app.agents

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.optik.app.removal.RemovalTarget
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * "Leerfegen": makes people, cars ... disappear from a street or square, offline on the phone.
 *
 * Works like a photographer with a tripod and a long exposure, plus AI:
 *  1. A series of photos is taken over a few seconds (people walk, cars drive on).
 *  2. The frames are aligned to each other (hand shake, translation only).
 *  3. The segmentation model marks every person/car/... in every frame.
 *  4. For every pixel the agent takes the background from the frames in which that spot was free
 *     (median of the free frames, so missed passers-by are dropped too, and noise goes down).
 *  5. What was covered in ALL frames (parked car, someone standing still) is painted with
 *     the inpainting model (LaMa).
 *  6. The result then goes through the normal sharpening agent.
 */
class ObjectRemovalAgent(
    private val segmenter: SegmentAgent,
    private val inpainter: InpaintAgent,
) {

    data class Result(
        val bitmap: Bitmap,
        val frames: Int,
        /** Share of the picture that was covered by removed objects in the reference frame. */
        val removedShare: Float,
        /** Share recovered from other frames (real background) vs. invented by inpainting. */
        val fromFramesShare: Float,
        val inpaintedShare: Float,
        val neural: Boolean,
    )

    fun process(
        shots: List<File>,
        targets: Set<RemovalTarget>,
        maxSide: Int = 2560,
        zoom: Float = 1f,
        status: (String) -> Unit = {},
    ): Result {
        require(shots.isNotEmpty())
        // One frame at a time: decode, segment, keep only the pixels (memory!).
        val frames = ArrayList<IntArray>()
        val masks = ArrayList<SegmentAgent.Mask>()
        val lumas = ArrayList<ByteArray>()
        var w = 0
        var h = 0
        shots.forEachIndexed { idx, file ->
            status("KI erkennt Objekte (${idx + 1}/${shots.size}) …")
            var bmp = decodeUpright(file, maxSide, zoom)
            if (idx == 0) { w = bmp.width; h = bmp.height }
            if (bmp.width != w || bmp.height != h) {
                bmp = Bitmap.createScaledBitmap(bmp, w, h, true).also { bmp.recycle() }
            }
            val m = segmenter.labelsTiled(bmp).mask(targets)
            masks += m.dilate(max(1, (m.width * 0.012f).toInt())) // edges, shadows, mirrors
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            frames += px
            lumas += ByteArray(px.size) { lumaOf(px[it]).toByte() }
        }
        // reference = sharpest frame
        val ref = frames.indices.maxBy { sharpness(frames[it], w, h) }

        status("Bilder werden ausgerichtet …")
        val shifts = frames.indices.map { k -> if (k == ref) 0 to 0 else estimateShift(lumas[ref], lumas[k], w, h) }

        status("Hintergrund wird zusammengesetzt …")
        val out = IntArray(w * h)
        val hole = ByteArray(w * h)
        var removed = 0
        var recovered = 0
        val n = frames.size
        val candP = IntArray(n)
        val candL = IntArray(n)
        val invW = 1f / w
        val invH = 1f / h
        for (y in 0 until h) {
            val ny = (y + 0.5f) * invH
            for (x in 0 until w) {
                val i = y * w + x
                val refMasked = masks[ref].at((x + 0.5f) * invW, ny)
                if (refMasked) removed++
                var c = 0
                for (k in 0 until n) {
                    val sx = x + shifts[k].first
                    val sy = y + shifts[k].second
                    if (sx < 0 || sy < 0 || sx >= w || sy >= h) continue
                    if (masks[k].at((sx + 0.5f) * invW, (sy + 0.5f) * invH)) continue
                    val p = frames[k][sy * w + sx]
                    candP[c] = p; candL[c] = lumas[k][sy * w + sx].toInt() and 0xFF; c++
                }
                if (c == 0) {
                    out[i] = frames[ref][i]
                    hole[i] = 1
                    continue
                }
                if (refMasked) recovered++
                out[i] = robustMean(candP, candL, c, frames[ref][i], refMasked)
            }
        }

        var inpainted = 0
        for (v in hole) if (v.toInt() != 0) inpainted++
        if (inpainted > 0) {
            status(if (inpainter.usesNeuralModel) "KI malt verdeckte Stellen …" else "Verdeckte Stellen werden aufgefüllt …")
            inpainter.fill(out, w, h, hole) { a, b -> status("KI malt verdeckte Stellen ($a/$b) …") }
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(out, 0, w, 0, 0, w, h) }
        val total = (w * h).toFloat()
        return Result(
            bitmap = result,
            frames = n,
            removedShare = removed / total,
            fromFramesShare = recovered / total,
            inpaintedShare = inpainted / total,
            neural = inpainter.usesNeuralModel,
        )
    }

    /**
     * Median-centred mean of the free candidates: drops outliers (a passer-by the model missed,
     * a car light), averages the rest (less noise). Unmasked pixels stay close to the reference so
     * fine detail is not smeared when only one or two frames agree.
     */
    private fun robustMean(p: IntArray, l: IntArray, c: Int, refPixel: Int, refMasked: Boolean): Int {
        if (c == 1) return p[0]
        // median luma (c is small, insertion sort on a copy)
        val s = IntArray(c) { l[it] }
        for (i in 1 until c) { val v = s[i]; var j = i - 1; while (j >= 0 && s[j] > v) { s[j + 1] = s[j]; j-- }; s[j + 1] = v }
        val med = s[c / 2]
        if (!refMasked) {
            val rl = lumaOf(refPixel)
            if (abs(rl - med) <= 14) return refPixel // reference already shows background: keep its detail
        }
        var r = 0; var g = 0; var b = 0; var k = 0
        for (i in 0 until c) if (abs(l[i] - med) <= 14) {
            val q = p[i]; r += (q shr 16) and 0xFF; g += (q shr 8) and 0xFF; b += q and 0xFF; k++
        }
        if (k == 0) return p[0]
        return (0xFF shl 24) or ((r / k) shl 16) or ((g / k) shl 8) or (b / k)
    }

    // ------------------------------------------------------------------ alignment

    /** Translation of [img] relative to [ref], coarse-to-fine block matching on luma. */
    private fun estimateShift(ref: ByteArray, img: ByteArray, w: Int, h: Int): Pair<Int, Int> {
        val f1 = 8
        val (r8, w8, h8) = downsample(ref, w, h, f1)
        val (i8, _, _) = downsample(img, w, h, f1)
        val (dx8, dy8) = search(r8, i8, w8, h8, 0, 0, 6)
        val f2 = 2
        val (r2, w2, h2) = downsample(ref, w, h, f2)
        val (i2, _, _) = downsample(img, w, h, f2)
        val (dx2, dy2) = search(r2, i2, w2, h2, dx8 * f1 / f2, dy8 * f1 / f2, 4)
        return dx2 * f2 to dy2 * f2
    }

    private fun search(a: IntArray, b: IntArray, w: Int, h: Int, cx: Int, cy: Int, r: Int): Pair<Int, Int> {
        var best = Long.MAX_VALUE; var bx = cx; var by = cy
        val x0 = w / 6; val x1 = w - w / 6; val y0 = h / 6; val y1 = h - h / 6
        val step = max(1, min(w, h) / 160)
        for (dy in cy - r..cy + r) for (dx in cx - r..cx + r) {
            var sad = 0L
            var y = y0
            while (y < y1) {
                val yy = (y + dy).coerceIn(0, h - 1)
                var x = x0
                while (x < x1) {
                    val xx = (x + dx).coerceIn(0, w - 1)
                    sad += abs(a[y * w + x] - b[yy * w + xx])
                    x += step
                }
                y += step
            }
            if (sad < best) { best = sad; bx = dx; by = dy }
        }
        return bx to by
    }

    private fun downsample(l: ByteArray, w: Int, h: Int, f: Int): Triple<IntArray, Int, Int> {
        val nw = w / f; val nh = h / f
        val o = IntArray(nw * nh)
        for (y in 0 until nh) for (x in 0 until nw) {
            var s = 0
            for (j in 0 until f) for (i in 0 until f) s += l[(y * f + j) * w + x * f + i].toInt() and 0xFF
            o[y * nw + x] = s / (f * f)
        }
        return Triple(o, nw, nh)
    }

    // ------------------------------------------------------------------ helpers

    private fun lumaOf(p: Int) = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8

    private fun sharpness(px: IntArray, w: Int, h: Int): Double {
        var s = 0.0; var n = 0
        val step = max(1, w / 400)
        var y = h / 4
        while (y < h * 3 / 4) {
            var x = w / 4
            while (x < w * 3 / 4) {
                val c = lumaOf(px[y * w + x])
                val lap = 4 * c - lumaOf(px[y * w + x - 1]) - lumaOf(px[y * w + x + 1]) -
                    lumaOf(px[(y - 1) * w + x]) - lumaOf(px[(y + 1) * w + x])
                s += lap.toDouble() * lap; n++
                x += step
            }
            y += step
        }
        return s / max(1, n)
    }

    companion object {
        /** Decodes a camera JPEG (its centre, enlarged by [zoom]), at most [maxSide], upright (EXIF). */
        fun decodeUpright(file: File, maxSide: Int, zoom: Float = 1f): Bitmap {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / zoom / (sample * 2) >= maxSide) sample *= 2
            val raw = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: throw IllegalStateException("Foto konnte nicht gelesen werden")
            val deg = when (ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            val scale = min(1f, maxSide.toFloat() * zoom / max(raw.width, raw.height))
            if (deg == 0f && scale >= 1f && zoom <= 1f) return raw
            val cw = (raw.width / zoom).toInt()
            val ch = (raw.height / zoom).toInt()
            val m = Matrix().apply { postScale(scale, scale); postRotate(deg) }
            val out = Bitmap.createBitmap(raw, (raw.width - cw) / 2, (raw.height - ch) / 2, cw, ch, m, true)
            if (out !== raw) raw.recycle()
            return out
        }
    }
}

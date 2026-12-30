package com.optik.app.agents

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/** Runs the real sharpening/zoom model on the PC. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class DetailAgentTest {

    private val agent by lazy { DetailAgent.create(File("src/main/assets/${DetailAgent.MODEL}").readBytes()) }

    /** Blocks of random grey: hard edges and fine detail everywhere. */
    private fun scene(w: Int, h: Int, cell: Int = 3): Pixels {
        val rnd = Random(7)
        val gw = w / cell + 1
        val v = IntArray(gw * (h / cell + 1)) { 40 + rnd.nextInt(170) }
        return Pixels(w, h, IntArray(w * h) { val c = v[(it / w / cell) * gw + it % w / cell]; (0xFF shl 24) or (c * 0x010101) })
    }

    private fun toPixels(b: Bitmap) =
        Pixels(b.width, b.height, IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) })

    private fun toBitmap(p: Pixels) = Bitmap.createBitmap(p.data, p.width, p.height, Bitmap.Config.ARGB_8888)

    private fun stretch(p: Pixels, w: Int, h: Int) = toPixels(Bitmap.createScaledBitmap(toBitmap(p), w, h, true))

    private fun edgeEnergy(p: Pixels): Double {
        var s = 0.0
        for (y in 0 until p.height) for (x in 1 until p.width)
            s += abs((p.data[y * p.width + x] and 0xFF) - (p.data[y * p.width + x - 1] and 0xFF)).let { it * it }
        return s
    }

    @Test fun crispPhotoIsNotCalledSoft() = assertEquals(1f, DetailAgent.measureSoftness(scene(480, 360)), 0.01f)

    @Test fun blurredPhotoIsRecognised() {
        val soft = DetailAgent.measureSoftness(stretch(scene(160, 120), 640, 480))
        assertTrue("softness $soft", soft >= 2f)
    }

    @Test fun softPhotoGetsSharperAndKeepsBrightness() {
        val blurred = stretch(scene(120, 90), 480, 360)
        val r = agent.enhance(blurred, 480, 360, 60_000).pixels
        assertTrue(edgeEnergy(r) > 1.3 * edgeEnergy(blurred))
        val m0 = blurred.data.sumOf { it and 0xFF } / blurred.data.size
        val m1 = r.data.sumOf { it and 0xFF } / r.data.size
        assertTrue("$m0 -> $m1", abs(m0 - m1) <= 4)
    }

    @Test fun zoomFillsWholePictureInOddSizes() {
        val r = agent.enhance(scene(211, 333), 633, 999, 60_000).pixels
        assertEquals(633 * 999, r.data.size)
        assertTrue("every pixel is painted", r.data.none { it == 0 })
    }

    /** Manual check: OPTIKKI_DEMO_DIR with in_<zoom>_*.png writes out_*.png next to them. */
    @Test fun demoFolder() {
        val dir = File(System.getenv("OPTIKKI_DEMO_DIR") ?: return)
        dir.listFiles { f -> f.name.startsWith("in_") }!!.sorted().forEach { f ->
            val img = BitmapFactory.decodeFile(f.path)
            val zoom = f.name.split("_")[1].toFloat()
            val p = toPixels(img)
            val w = (img.width * zoom).toInt()
            val h = (img.height * zoom).toInt()
            val t = System.currentTimeMillis()
            val r = agent.enhance(p, w, h, 120_000)
            println("${f.name}: softness ${r.softness} work ${r.workWidth}x${r.workHeight} ${System.currentTimeMillis() - t} ms " +
                floatArrayOf(1.5f, 2f, 3f, 4f, 6f).joinToString { "%.3f".format(DetailAgent.lostDetail(p, it)) })
            if ("licht" in f.name) println("${f.name}: balanced ${ToneAgent.balance(r.pixels)}")
            File(dir, f.name.replace("in_", "out_")).outputStream().use {
                toBitmap(r.pixels).compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}

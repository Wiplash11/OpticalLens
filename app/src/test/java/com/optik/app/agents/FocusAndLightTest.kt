package com.optik.app.agents

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class FocusAndLightTest {

    private class FakeLens(var finds: Boolean = true) : Lens {
        val focused = mutableListOf<Long>()
        var freed = 0
        var waits = 0
        var now = 0L
        override fun focusOn(x: Float, y: Float, holdMs: Long, meterLight: Boolean) { focused += now }
        override fun followFreely() { freed++ }
        override suspend fun focusAndWait(x: Float, y: Float): Boolean { waits++; return finds }
    }

    private fun stats(t: Long, sharp: Float = 500f, motion: Float = 0f) = FrameStats(0.45f, 0f, 0f, sharp, motion, t)

    @Test fun everyZoomEndsWithAnExactFocus() {
        val lens = FakeLens()
        val agent = FocusAgent(lens)
        var t = 10_000L
        fun frames(ms: Int) = repeat(ms / 33) { t += 33; lens.now = t; agent.onFrame(stats(t)) }
        frames(1000)
        lens.focused.clear()
        repeat(3) { round ->
            // half a second of zooming: the lens is free and is not locked in between
            repeat(15) { agent.onZoomChanged(t); frames(33) }
            assertEquals(round, lens.focused.size)
            assertEquals(round + 1, lens.freed)
            val end = t
            frames(400)
            assertEquals(round + 1, lens.focused.size)
            assertTrue(lens.focused.last() - end <= FocusAgent.ZOOM_SETTLE_MS + 50)
            frames(1000)
            assertEquals(FocusAgent.State.SHARP, agent.state)
        }
    }

    @Test fun softPictureIsFocusedAgain() {
        val lens = FakeLens()
        val agent = FocusAgent(lens)
        var t = 10_000L
        repeat(60) { t += 33; agent.onFrame(stats(t)) }
        val before = lens.focused.size
        repeat(30) { t += 33; lens.now = t; agent.onFrame(stats(t, sharp = 100f)) }
        assertEquals(before + 1, lens.focused.size)
    }

    @Test fun shotTriesFocusTwice() = runBlocking {
        val lens = FakeLens(finds = false)
        assertFalse(FocusAgent(lens).focusForCapture())
        assertEquals(2, lens.waits)
    }

    /** Closed loop with a camera that needs 200 ms to react: must reach good light quickly and then stay calm. */
    @Test fun lightSettlesWithoutPumping() {
        for (start in listOf(0.1f, 0.2f, 0.3f, 0.7f, 0.85f)) {
            var ev = 0f
            var good = -1
            var changes = 0
            for (i in 0 until 12) { // one decision per cool-down
                val b = (start.pow(2.2f) * 2f.pow(ev)).pow(1 / 2.2f).coerceAtMost(1f)
                val c = ExposureAgent.correction(b, 0f)
                if (c == 0f) { if (good < 0) good = i } else {
                    assertTrue("start $start: pumping", good < 0)
                    ev += c; changes++
                }
            }
            assertTrue("start $start: settled after $good steps, $ev EV", good in 0..8)
        }
    }

    @Test fun backlitSubjectIsNotDarkenedFurther() {
        assertEquals(0f, ExposureAgent.correction(0.25f, 0.2f), 0f)
        assertTrue(ExposureAgent.correction(0.25f, 0.02f) > 0f)
        assertTrue(ExposureAgent.correction(0.5f, 0.15f) < 0f)
    }

    private fun flat(w: Int, h: Int, v: (Int, Int) -> Int) =
        Pixels(w, h, IntArray(w * h) { val c = v(it % w, it / w); (0xFF shl 24) or (c * 0x010101) })
    private fun Pixels.at(x: Int, y: Int) = data[y * width + x] and 0xFF

    @Test fun toneLiftsBacklitSubjectAndKeepsSky() {
        val p = flat(400, 300) { x, _ -> if (x < 200) 45 else 215 }
        assertTrue(ToneAgent.balance(p))
        assertTrue("subject ${p.at(100, 150)}", p.at(100, 150) >= 62)
        assertTrue("sky ${p.at(300, 150)}", abs(p.at(300, 150) - 215) <= 20)
    }

    @Test fun toneBrightensDarkAndLeavesGoodPhotosAlone() {
        val dark = flat(320, 240) { x, _ -> 30 + x / 8 }
        assertTrue(ToneAgent.balance(dark))
        assertTrue(dark.at(160, 120) > 65)
        val good = flat(320, 240) { x, _ -> 70 + x / 3 }
        assertFalse(ToneAgent.balance(good))
    }
}

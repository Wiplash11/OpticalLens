package com.optik.app.agents

import android.content.Context
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/** A dark object on a bright, striped wall must be gone after the AI has filled the hole. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InpaintAgentTest {

    @Test fun objectIsReplacedByBackground() {
        assumeTrue("LaMa is downloaded by the GitHub build", File("src/main/assets/${InpaintAgent.MODEL}").exists())
        val agent = InpaintAgent.create(RuntimeEnvironment.getApplication() as Context)
        assertTrue("AI model loaded", agent.usesNeuralModel)
        val w = 640
        val h = 480
        fun wall(x: Int) = if (x / 20 % 2 == 0) 200 else 170
        val hole = ByteArray(w * h) { if (it % w in 280..360 && it / w in 180..300) 1 else 0 }
        val px = IntArray(w * h) { val c = if (hole[it].toInt() == 1) 10 else wall(it % w); (0xFF shl 24) or (c * 0x010101) }
        agent.fill(px, w, h, hole)
        var err = 0L
        var n = 0
        for (i in px.indices) if (hole[i].toInt() == 1) { err += abs((px[i] and 0xFF) - wall(i % w)); n++ }
        assertTrue("mean error ${err / n}", err / n < 15)
        agent.close()
    }
}

package com.optik.app

import android.view.View
import com.optik.app.ui.LiveSharpness
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compiles the shader with Android's real shader compiler. How it looks can only be seen on a phone:
 * shaders need the graphics chip.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class LiveSharpnessTest {

    @Test fun shaderCompilesAndIsApplied() {
        val view = View(RuntimeEnvironment.getApplication())
        for (zoom in listOf(0.6f, 1f, 10f, 40f)) assertTrue(LiveSharpness.apply(view, zoom))
    }

    @Test fun strongerWhenZoomed() {
        assertTrue(LiveSharpness.amountFor(10f) > LiveSharpness.amountFor(1f))
        assertTrue(LiveSharpness.amountFor(400f) <= 2f)
    }
}

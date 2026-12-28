package com.optik.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView
import com.google.android.material.slider.Slider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** Starts the real screen (without a camera), presses the buttons and saves pictures to build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w392dp-h850dp-xxhdpi")
class ScreenTest {

    private lateinit var a: MainActivity
    private fun <T : View> v(id: Int): T = a.findViewById(id)
    private fun text(id: Int) = v<TextView>(id).text.toString()

    @Before fun start() {
        a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
    }

    private fun set(field: String, value: Any) =
        MainActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.set(a, value)

    private fun call(method: String) =
        MainActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(a)

    /** What the camera would report: 0.6x to 10x. */
    private fun fakeCamera(zoom: Float) {
        set("minZoom", 0.6f); set("cameraMaxZoom", 10f); set("totalZoom", zoom)
        call("buildZoomPresets"); call("showZoom")
    }

    private fun screenshot(name: String) {
        ShadowLooper.idleMainLooper()
        val root = v<View>(R.id.container)
        System.getenv("OPTIKKI_PHOTO")?.let { p ->
            v<View>(R.id.previewView).alpha = 0f
            root.background = BitmapDrawable(a.resources, BitmapFactory.decodeFile("$p/$name.png")).apply { gravity = Gravity.FILL }
        }
        val w = (392 * a.resources.displayMetrics.density).toInt()
        val h = (850 * a.resources.displayMetrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/screens").mkdirs()
        File("build/screens/$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun objectsStayUnlessChosen() {
        fakeCamera(1f)
        assertEquals("Objekte\nbleiben", text(R.id.btnObjects))
        v<View>(R.id.btnObjects).performClick()
        assertEquals(View.VISIBLE, v<View>(R.id.removalPanel).visibility)
        assertTrue(v<View>(R.id.btnKeep).isSelected)
        assertEquals("Menschen: bleiben", text(R.id.tPersons))
        screenshot("behalten")
    }

    @Test fun removePeopleAnimalsAndCars() {
        fakeCamera(1f)
        v<View>(R.id.btnObjects).performClick()
        v<View>(R.id.btnRemove).performClick()
        assertEquals("Objekte\nweg", text(R.id.btnObjects))
        assertEquals("Menschen: weg", text(R.id.tPersons))
        assertEquals("Tiere: weg", text(R.id.tAnimals))
        assertEquals("Autos: weg", text(R.id.tCars))
        screenshot("entfernen")

        // Animals may stay, and that choice is remembered.
        v<View>(R.id.tAnimals).performClick()
        assertEquals("Tiere: bleiben", text(R.id.tAnimals))
        v<View>(R.id.btnKeep).performClick()
        assertEquals("Objekte\nbleiben", text(R.id.btnObjects))
        v<View>(R.id.btnRemove).performClick()
        assertEquals("Tiere: bleiben", text(R.id.tAnimals))
        assertEquals("Autos: weg", text(R.id.tCars))
    }

    @Test fun aiZoomGoesBeyondTheCamera() {
        fakeCamera(40f)
        assertEquals("KI-Zoom 40×", text(R.id.zoomLabel))
        assertEquals(1f, v<Slider>(R.id.zoomSlider).value, 0.001f)
        screenshot("zoom")
        fakeCamera(10f)
        assertEquals("10×", text(R.id.zoomLabel))
        assertFalse(v<Slider>(R.id.zoomSlider).value > 0.99f)
    }
}

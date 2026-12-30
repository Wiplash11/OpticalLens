package com.optik.app.agents

import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPoint
import androidx.concurrent.futures.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/** What the focus agent can do with the lens; separate so the agent's decisions can be tested. */
interface Lens {
    /** Focus once on a point (normalised display coordinates) and hold it for [holdMs]. */
    fun focusOn(x: Float, y: Float, holdMs: Long, meterLight: Boolean)

    /** Give the lens back to the camera's continuous autofocus. */
    fun followFreely()

    /** Focus and wait until the lens has locked; false if it did not find sharpness. */
    suspend fun focusAndWait(x: Float, y: Float): Boolean
}

class CameraLens(
    private val camera: Camera,
    private val pointAt: (Float, Float) -> MeteringPoint,
) : Lens {
    override fun focusOn(x: Float, y: Float, holdMs: Long, meterLight: Boolean) {
        val flags = if (meterLight) FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE else FocusMeteringAction.FLAG_AF
        try {
            camera.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(pointAt(x, y), flags).setAutoCancelDuration(holdMs, TimeUnit.MILLISECONDS).build()
            )
        } catch (_: Exception) {
        }
    }

    override fun followFreely() {
        camera.cameraControl.cancelFocusAndMetering()
    }

    override suspend fun focusAndWait(x: Float, y: Float): Boolean = try {
        val action = FocusMeteringAction.Builder(pointAt(x, y), FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(5, TimeUnit.SECONDS).build()
        withTimeoutOrNull(1500) { camera.cameraControl.startFocusAndMetering(action).await().isFocusSuccessful } ?: false
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }
}

/**
 * Focus agent, always on: watches the live sharpness of the subject and focuses again on its own as
 * soon as the picture goes soft (subject moved, scene changed).
 *
 * Zooming: while the zoom moves, the camera's continuous autofocus follows freely; as soon as the
 * zoom rests, the agent focuses once more exactly, because every zoom step needs its own focus.
 */
class FocusAgent(private val lens: Lens) {
    enum class State { SHARP, SEARCHING, SOFT }

    var state = State.SEARCHING
        private set

    /** Where we focus, in normalised display coordinates. */
    var focusX = 0.5f
        private set
    var focusY = 0.5f
        private set

    /** Highest recent sharpness: the reference for "is it sharp right now?". */
    private var peakSharpness = 0f
    private var lastSharpness = 0f

    private var softSinceMs = 0L
    private var lastFocusMs = 0L
    private var tapUntilMs = 0L
    private var movingSinceMs = 0L
    private var zoomedAtMs = 0L

    /** 0..1: how close the current frame is to the best sharpness seen recently. */
    val sharpnessRatio: Float
        get() = if (peakSharpness <= 0f) 0f else (lastSharpness / peakSharpness).coerceIn(0f, 1f)

    fun onFrame(s: FrameStats) {
        lastSharpness = s.sharpness
        // Peak decays slowly so a new, less detailed scene becomes the new reference.
        peakSharpness = maxOf(peakSharpness * 0.993f, s.sharpness)
        val now = s.timestampMs

        if (zoomedAtMs != 0L) {
            state = State.SEARCHING
            if (now - zoomedAtMs < ZOOM_SETTLE_MS) return
            zoomedAtMs = 0L
            movingSinceMs = 0L
            peakSharpness = s.sharpness
            trigger(now)
            return
        }

        // Tap-to-focus expires: return to the centre.
        if (tapUntilMs in 1 until now) {
            tapUntilMs = 0
            focusX = 0.5f; focusY = 0.5f
            trigger(now)
            return
        }

        // Big scene change (camera swung around): reset the reference and refocus once it settles.
        if (s.motion > SCENE_CHANGE) {
            if (movingSinceMs == 0L) {
                movingSinceMs = now
                if (tapUntilMs == 0L) lens.followFreely()
            }
            state = State.SEARCHING
            return
        }
        if (movingSinceMs != 0L && s.motion < STEADY) {
            movingSinceMs = 0L
            peakSharpness = s.sharpness
            trigger(now)
            return
        }

        val ratio = sharpnessRatio
        if (ratio < SOFT_RATIO && s.motion < STEADY) {
            if (softSinceMs == 0L) softSinceMs = now
            state = State.SOFT
            if (now - softSinceMs > SOFT_GRACE_MS && now - lastFocusMs > MIN_INTERVAL_MS) {
                softSinceMs = 0L
                trigger(now)
            }
        } else if (now - lastFocusMs > 600) {
            softSinceMs = 0L
            state = if (ratio >= SOFT_RATIO) State.SHARP else State.SEARCHING
        }
    }

    /** User tapped the screen at normalised display coordinates. */
    fun tapFocus(nx: Float, ny: Float, now: Long = System.currentTimeMillis()) {
        focusX = nx.coerceIn(0f, 1f); focusY = ny.coerceIn(0f, 1f)
        tapUntilMs = now + TAP_HOLD_MS
        peakSharpness = 0f
        lastFocusMs = now
        state = State.SEARCHING
        lens.focusOn(focusX, focusY, TAP_HOLD_MS, meterLight = true)
    }

    /** Called on every zoom step. */
    fun onZoomChanged(now: Long = System.currentTimeMillis()) {
        // A held focus would keep the lens at the old distance while zooming.
        if (zoomedAtMs == 0L) lens.followFreely()
        zoomedAtMs = now
        softSinceMs = 0L
        state = State.SEARCHING
    }

    /** Focus right before the shot; a second try if the lens did not find sharpness. */
    suspend fun focusForCapture(): Boolean {
        zoomedAtMs = 0L
        return lens.focusAndWait(focusX, focusY) || lens.focusAndWait(focusX, focusY)
    }

    // Focus only: also metering the light here would make the brightness jump every time.
    private fun trigger(now: Long) {
        lastFocusMs = now
        state = State.SEARCHING
        lens.focusOn(focusX, focusY, HOLD_MS, meterLight = false)
    }

    fun label(): String = when (state) {
        State.SHARP -> "Fokus scharf"
        State.SOFT -> "Fokus neu"
        State.SEARCHING -> "Fokus sucht"
    }

    companion object {
        const val ZOOM_SETTLE_MS = 250L
        private const val SOFT_RATIO = 0.55f
        private const val SOFT_GRACE_MS = 400L
        private const val MIN_INTERVAL_MS = 1500L
        private const val HOLD_MS = 3000L
        private const val TAP_HOLD_MS = 8000L
        private const val STEADY = 0.012f
        private const val SCENE_CHANGE = 0.06f
    }
}

package com.optik.app.agents

import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPoint
import androidx.concurrent.futures.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Focus agent: watches the live sharpness of the subject and re-focuses on its own
 * as soon as the picture goes soft (subject moved, zoom changed, scene changed).
 * Also performs tap-to-focus and the "focus right before the shot" step.
 *
 * [pointAt] turns a normalised display position (0..1) into a camera metering point.
 */
class FocusAgent(
    private val camera: Camera,
    private val pointAt: (Float, Float) -> MeteringPoint,
) {
    enum class State { SHARP, SEARCHING, SOFT }

    var enabled = true
    var state = State.SEARCHING
        private set

    /** Where we focus, in normalised display coordinates. */
    var focusX = 0.5f
        private set
    var focusY = 0.5f
        private set

    /** Highest recent sharpness: the reference for "is it sharp right now?". */
    var peakSharpness = 0f
        private set
    var lastSharpness = 0f
        private set

    private var softSinceMs = 0L
    private var lastFocusMs = 0L
    private var tapUntilMs = 0L
    private var movingSinceMs = 0L

    /** 0..1: how close the current frame is to the best sharpness seen recently. */
    val sharpnessRatio: Float
        get() = if (peakSharpness <= 0f) 0f else (lastSharpness / peakSharpness).coerceIn(0f, 1f)

    fun onFrame(s: FrameStats) {
        lastSharpness = s.sharpness
        // Peak decays slowly so a new, less detailed scene becomes the new reference.
        peakSharpness = maxOf(peakSharpness * 0.993f, s.sharpness)

        val now = s.timestampMs
        // Tap-to-focus expires: return to the centre.
        if (tapUntilMs in 1 until now) {
            tapUntilMs = 0
            focusX = 0.5f; focusY = 0.5f
            trigger(now)
        }
        if (!enabled) { state = State.SHARP; return }

        // Big scene change (camera swung around): reset the reference and refocus once it settles.
        if (s.motion > SCENE_CHANGE) {
            if (movingSinceMs == 0L) movingSinceMs = now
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
    fun tapFocus(nx: Float, ny: Float) {
        focusX = nx; focusY = ny
        val now = System.currentTimeMillis()
        tapUntilMs = now + TAP_HOLD_MS
        peakSharpness = 0f
        trigger(now)
    }

    /** Called when zoom changes: the old sharpness reference is meaningless. */
    fun onZoomChanged() {
        peakSharpness = 0f
        lastFocusMs = 0L
        softSinceMs = System.currentTimeMillis()
    }

    /** Focus right before the shot and wait (max ~1.5 s) for the lens to lock. */
    suspend fun focusForCapture(): Boolean {
        val action = FocusMeteringAction.Builder(pointAt(focusX, focusY), FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        return try {
            withTimeoutOrNull(1500) {
                camera.cameraControl.startFocusAndMetering(action).await().isFocusSuccessful
            } ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun trigger(now: Long) {
        lastFocusMs = now
        state = State.SEARCHING
        val action = FocusMeteringAction.Builder(
            pointAt(focusX, focusY),
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        try {
            camera.cameraControl.startFocusAndMetering(action)
        } catch (_: Exception) {
        }
    }

    fun label(): String = when {
        !enabled -> "Fokus aus"
        state == State.SHARP -> "Fokus scharf"
        state == State.SOFT -> "Fokus neu"
        else -> "Fokus sucht"
    }

    companion object {
        private const val SOFT_RATIO = 0.55f
        private const val SOFT_GRACE_MS = 400L
        private const val MIN_INTERVAL_MS = 1500L
        private const val TAP_HOLD_MS = 8000L
        private const val STEADY = 0.012f
        private const val SCENE_CHANGE = 0.06f
    }
}

package com.optik.app.agents

import androidx.camera.core.Camera
import kotlin.math.roundToInt

/**
 * Light agent: keeps the subject correctly exposed on top of the camera's own auto exposure.
 * Too dark -> raises exposure compensation step by step; too bright or blown highlights -> lowers it.
 * Uses hysteresis and a cool-down so the picture never "pumps".
 */
class ExposureAgent(private val camera: Camera) {

    var enabled = true
        set(value) {
            field = value
            if (!value) setIndex(0)
        }

    /** Current compensation in EV, for display. */
    var currentEv = 0f
        private set

    private var smoothed = -1f
    private var lastChangeMs = 0L

    fun onFrame(s: FrameStats) {
        smoothed = if (smoothed < 0) s.brightness else smoothed * 0.8f + s.brightness * 0.2f
        if (!enabled) return
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        if (s.timestampMs - lastChangeMs < COOLDOWN_MS) return

        val idx = state.exposureCompensationIndex
        val range = state.exposureCompensationRange
        val step = state.exposureCompensationStep.toFloat()

        var target = idx
        when {
            // Too bright or highlights blowing out -> darker
            smoothed > HIGH || s.highlightClip > 0.08f -> target = idx - 1
            // Too dark, and brightening won't blow highlights -> brighter
            smoothed < LOW && s.highlightClip < 0.03f -> target = idx + 1
        }
        target = target.coerceIn(range.lower, range.upper)
        if (target != idx) {
            lastChangeMs = s.timestampMs
            setIndex(target)
        }
        currentEv = target * step
    }

    private fun setIndex(i: Int) {
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        camera.cameraControl.setExposureCompensationIndex(i)
        currentEv = i * state.exposureCompensationStep.toFloat()
    }

    fun label(): String {
        if (!enabled) return "Licht aus"
        val ev = (currentEv * 10).roundToInt() / 10f
        return when {
            ev > 0.05f -> "Licht +${ev} EV"
            ev < -0.05f -> "Licht ${ev} EV"
            else -> "Licht OK"
        }
    }

    companion object {
        private const val LOW = 0.36f
        private const val HIGH = 0.62f
        private const val COOLDOWN_MS = 450L
    }
}

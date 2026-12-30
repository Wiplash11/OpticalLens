package com.optik.app.agents

import androidx.camera.core.Camera
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Light agent: keeps the subject correctly exposed on top of the camera's own auto exposure.
 * Too dark -> raises exposure compensation; too bright or blown highlights -> lowers it. The further
 * off, the bigger the step. A dark subject in front of a bright sky is not darkened any more:
 * [ToneAgent] balances the rest in the finished photo.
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

    /** After a zoom the picture shows something else: judge it afresh. */
    fun onZoomChanged() {
        smoothed = -1f
    }

    private var smoothed = -1f
    private var lastChangeMs = 0L

    fun onFrame(s: FrameStats) {
        smoothed = if (smoothed < 0) s.brightness else smoothed * 0.6f + s.brightness * 0.4f
        if (!enabled) return
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        if (s.timestampMs - lastChangeMs < COOLDOWN_MS) return

        val idx = state.exposureCompensationIndex
        val range = state.exposureCompensationRange
        val step = state.exposureCompensationStep.toFloat()

        val ev = correction(smoothed, s.highlightClip)
        var target = idx
        if (ev != 0f && step > 0f) {
            val n = (ev / step).roundToInt()
            target = idx + if (n != 0) n else if (ev > 0) 1 else -1
        }
        target = target.coerceIn(range.lower, range.upper)
        if (target != idx) {
            lastChangeMs = s.timestampMs
            smoothed = -1f // the next measurement already shows the new exposure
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
        /** Wanted change in EV for the measured [brightness] (0..1) and share of blown-out pixels; 0 = fine. */
        fun correction(brightness: Float, clip: Float): Float {
            val error = 2.2f * ln(TARGET / brightness.coerceAtLeast(0.02f)) / ln(2f)
            return when {
                brightness > HIGH -> (error * 0.6f).coerceIn(-1f, -0.1f)
                clip > 0.25f || (clip > 0.08f && brightness >= LOW) -> -0.34f
                brightness < LOW && clip < 0.12f -> (error * 0.6f).coerceIn(0.1f, 1f)
                else -> 0f
            }
        }

        private const val TARGET = 0.47f
        private const val LOW = 0.36f
        private const val HIGH = 0.62f
        private const val COOLDOWN_MS = 450L
    }
}

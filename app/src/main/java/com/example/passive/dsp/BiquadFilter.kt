package com.example.passive.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Numerically stable Transposed Direct Form II Biquad IIR filter supporting
 * High-Pass, Low-Pass, Band-Pass, and Band-Stop (Notch) responses.
 */
class BiquadFilter {
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f

    private var z1 = 0f
    private var z2 = 0f

    var enabled: Boolean = true

    fun setHighPass(fs: Float, fc: Float, q: Float = 0.707f) {
        if (fc <= 2f || fc >= fs * 0.45f) {
            enabled = false
            return
        }
        val w0 = (2.0 * PI * fc / fs).toFloat()
        val alpha = sin(w0) / (2f * q.coerceAtLeast(0.3f))
        val cosW0 = cos(w0)
        val a0 = 1f + alpha

        b0 = ((1f + cosW0) * 0.5f) / a0
        b1 = (-(1f + cosW0)) / a0
        b2 = ((1f + cosW0) * 0.5f) / a0
        a1 = (-2f * cosW0) / a0
        a2 = (1f - alpha) / a0
        enabled = true
    }

    fun setLowPass(fs: Float, fc: Float, q: Float = 0.707f) {
        if (fc >= fs * 0.48f || fc <= 10f) {
            enabled = false
            return
        }
        val w0 = (2.0 * PI * fc / fs).toFloat()
        val alpha = sin(w0) / (2f * q.coerceAtLeast(0.3f))
        val cosW0 = cos(w0)
        val a0 = 1f + alpha

        b0 = ((1f - cosW0) * 0.5f) / a0
        b1 = (1f - cosW0) / a0
        b2 = ((1f - cosW0) * 0.5f) / a0
        a1 = (-2f * cosW0) / a0
        a2 = (1f - alpha) / a0
        enabled = true
    }

    /**
     * Constant-0dB-peak resonant Band-Pass filter (میان گذر).
     */
    fun setBandPass(fs: Float, centerFc: Float, q: Float = 1.0f) {
        if (centerFc <= 10f || centerFc >= fs * 0.45f) {
            enabled = false
            return
        }
        val w0 = (2.0 * PI * centerFc / fs).toFloat()
        val alpha = sin(w0) / (2f * q.coerceAtLeast(0.25f))
        val cosW0 = cos(w0)
        val a0 = 1f + alpha

        b0 = alpha / a0
        b1 = 0f
        b2 = -alpha / a0
        a1 = (-2f * cosW0) / a0
        a2 = (1f - alpha) / a0
        enabled = true
    }

    /**
     * Narrow or adjustable Band-Stop / Notch filter (میان نگذر).
     */
    fun setNotch(fs: Float, fc: Float, q: Float = 32.0f) {
        if (fc <= 10f || fc >= fs * 0.44f) {
            enabled = false
            return
        }
        val w0 = (2.0 * PI * fc / fs).toFloat()
        val alpha = sin(w0) / (2f * q.coerceAtLeast(0.5f))
        val cosW0 = cos(w0)
        val a0 = 1f + alpha

        b0 = 1f / a0
        b1 = (-2f * cosW0) / a0
        b2 = 1f / a0
        a1 = (-2f * cosW0) / a0
        a2 = (1f - alpha) / a0
        enabled = true
    }

    fun process(x: Float): Float {
        if (!enabled) return x
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    fun reset() {
        z1 = 0f
        z2 = 0f
    }
}

/**
 * 4th-Order Cascaded Steep Cutoff Filter (24dB/octave Linkwitz-Riley / Butterworth cascade)
 * for sharp frequency-domain cutoff (فیلتر کات‌آف).
 */
class SteepCutoffFilter4th {
    private val stage1 = BiquadFilter()
    private val stage2 = BiquadFilter()

    var enabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                stage1.enabled = false
                stage2.enabled = false
            }
        }

    fun configureLowPassCutoff(fs: Float, fc: Float) {
        if (fc >= fs * 0.47f || fc <= 20f) {
            enabled = false
            return
        }
        // Cascaded 4th-order Butterworth Q values: 0.5412 and 1.3066
        stage1.setLowPass(fs, fc, 0.5412f)
        stage2.setLowPass(fs, fc, 1.3066f)
        enabled = true
    }

    fun process(x: Float): Float {
        if (!enabled) return x
        return stage2.process(stage1.process(x))
    }

    fun reset() {
        stage1.reset()
        stage2.reset()
    }
}

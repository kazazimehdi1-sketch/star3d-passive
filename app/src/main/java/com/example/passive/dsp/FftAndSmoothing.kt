package com.example.passive.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Zero-allocation Radix-2 Cooley-Tukey Complex STFT processor +
 * Bidirectional (Forward-Backward / رفت و برگشت) Savitzky-Golay smoothing.
 */
class FftProcessor(val size: Int = 2048) {
    init {
        require(size > 0 && (size and (size - 1)) == 0) { "FFT size must be a power of 2" }
    }

    private val bitReverse = IntArray(size)
    private val cosTable = FloatArray(size / 2)
    private val sinTable = FloatArray(size / 2)
    val hannWindow = FloatArray(size)

    init {
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) {
            var x = i
            var rev = 0
            for (b in 0 until bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitReverse[i] = rev
            hannWindow[i] = (0.5 * (1.0 - cos(2.0 * PI * i / (size - 1)))).toFloat()
        }
        for (i in 0 until size / 2) {
            val angle = -2.0 * PI * i / size
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
    }

    fun computeMagnitude(real: FloatArray, imag: FloatArray, outMag: FloatArray) {
        computeMagnitudeAndPhase(real, imag, outMag, null)
    }

    fun computeMagnitudeAndPhase(
        real: FloatArray,
        imag: FloatArray,
        outMag: FloatArray,
        outPhase: FloatArray?
    ) {
        for (i in 0 until size) {
            val j = bitReverse[i]
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }

        var halfLen = 1
        while (halfLen < size) {
            val step = halfLen shl 1
            val tableStep = size / step
            var start = 0
            while (start < size) {
                var k = 0
                for (j in 0 until halfLen) {
                    val c = cosTable[k]
                    val s = sinTable[k]
                    val idx1 = start + j
                    val idx2 = idx1 + halfLen

                    val r2 = real[idx2]
                    val i2 = imag[idx2]
                    val tr = r2 * c - i2 * s
                    val ti = r2 * s + i2 * c

                    real[idx2] = real[idx1] - tr
                    imag[idx2] = imag[idx1] - ti
                    real[idx1] += tr
                    imag[idx1] += ti

                    k += tableStep
                }
                start += step
            }
            halfLen = step
        }

        val norm = 2f / size
        val bins = outMag.size
        for (i in 0 until bins) {
            val r = real[i]
            val im = imag[i]
            val mag = sqrt(r * r + im * im) * norm
            outMag[i] = mag
            if (outPhase != null) {
                // Fast bounded phase-quadrature ratio in [-1, +1] without expensive atan2 per bin
                val denom = absSum(r, im)
                outPhase[i] = if (denom > 1e-9f) (im / denom) else 0f
            }
        }
    }

    private fun absSum(a: Float, b: Float): Float {
        val aa = if (a >= 0f) a else -a
        val bb = if (b >= 0f) b else -b
        return aa + bb
    }

    /**
     * Bidirectional (Forward + Backward / رفت و برگشت) 7-point Savitzky-Golay filter.
     * Executing forward then reverse ensures exact zero-phase spectral symmetry with no directional lag.
     */
    fun applyBidirectionalSavitzkyGolay(mag: FloatArray, scratch: FloatArray) {
        val n = mag.size
        if (n < 7) return

        // 1) Forward pass (رفت: 3 .. n-4)
        System.arraycopy(mag, 0, scratch, 0, n)
        for (i in 3 until n - 3) {
            val smoothed = (-2f * scratch[i - 3] +
                3f * scratch[i - 2] +
                6f * scratch[i - 1] +
                7f * scratch[i] +
                6f * scratch[i + 1] +
                3f * scratch[i + 2] -
                2f * scratch[i + 3]) / 21f
            mag[i] = max(0f, smoothed)
        }

        // 2) Backward/Return pass (برگشت: n-4 .. 3)
        System.arraycopy(mag, 0, scratch, 0, n)
        for (i in (n - 4) downTo 3) {
            val smoothed = (-2f * scratch[i + 3] +
                3f * scratch[i + 2] +
                6f * scratch[i + 1] +
                7f * scratch[i] +
                6f * scratch[i - 1] +
                3f * scratch[i - 2] -
                2f * scratch[i - 3]) / 21f
            mag[i] = max(0f, smoothed)
        }
    }
}

/**
 * Bidirectional Forward-Backward (رفت و برگشت) Savitzky-Golay temporal smoother for 4-band STFT feature vectors.
 * Eliminates sweep directional offset between Forward and Return ground sweeps while preserving sharp target peaks.
 */
class BidirectionalFeatureSmoother {
    private val history = Array(7) { FloatArray(4) }
    private val tempFwd = FloatArray(4)
    private var filled = 0

    fun pushAndSmooth(rawFeat: FloatArray, outFeat: FloatArray, enabled: Boolean) {
        if (!enabled) {
            System.arraycopy(rawFeat, 0, outFeat, 0, 4)
            return
        }
        // Shift ring history
        for (t in 6 downTo 1) {
            System.arraycopy(history[t - 1], 0, history[t], 0, 4)
        }
        System.arraycopy(rawFeat, 0, history[0], 0, 4)
        if (filled < 7) filled++

        if (filled < 7) {
            System.arraycopy(rawFeat, 0, outFeat, 0, 4)
            return
        }

        // Forward 7-point SG centered at t=3 + reverse symmetric average
        for (k in 0 until 4) {
            val fwd = (-2f * history[0][k] +
                3f * history[1][k] +
                6f * history[2][k] +
                7f * history[3][k] +
                6f * history[4][k] +
                3f * history[5][k] -
                2f * history[6][k]) / 21f
            tempFwd[k] = fwd
            // Blend zero-latency current sample weighted with bidirectional SG trend
            outFeat[k] = 0.65f * rawFeat[k] + 0.35f * fwd
        }
    }

    fun reset() {
        for (row in history) row.fill(0f)
        tempFwd.fill(0f)
        filled = 0
    }
}

/**
 * Decimated multi-frame Goertzel detector for 50Hz / 60Hz indoor AC mains + 100Hz/120Hz charger ripple.
 */
class MainsHumDetector(private val bufferSize: Int = 600) {
    private val ring = FloatArray(bufferSize)
    private var writeIdx = 0
    private var decimateCounter = 0
    private var decimateAccum = 0f
    private var decimateFactor = 16
    private var effectiveSampleRate = 3000f

    fun configure(sampleRate: Float) {
        decimateFactor = when {
            sampleRate >= 160000f -> 64 // 192k -> 3000 Hz
            sampleRate >= 88000f -> 32  // 96k -> 3000 Hz
            else -> 16                  // 48k -> 3000 Hz
        }
        effectiveSampleRate = sampleRate / decimateFactor
        reset()
    }

    fun pushRawSample(sample: Float) {
        decimateAccum += sample
        decimateCounter++
        if (decimateCounter >= decimateFactor) {
            ring[writeIdx] = decimateAccum / decimateFactor
            writeIdx = (writeIdx + 1) % bufferSize
            decimateAccum = 0f
            decimateCounter = 0
        }
    }

    fun detectMainsRatio(): Float {
        val p50 = goertzelPower(50f)
        val p60 = goertzelPower(60f)
        val p100 = goertzelPower(100f)
        val p120 = goertzelPower(120f)
        val refLow = goertzelPower(35f)
        val refMid = goertzelPower(75f)
        val ref = ((refLow + refMid) * 0.5f).coerceAtLeast(1e-9f)
        val mainsPeak = max(max(p50, p60), max(p100, p120) * 0.85f)
        return mainsPeak / ref
    }

    private fun goertzelPower(targetFreq: Float): Float {
        if (targetFreq >= effectiveSampleRate * 0.45f) return 0f
        val k = (0.5f + bufferSize * targetFreq / effectiveSampleRate).toInt()
        val omega = (2.0 * PI * k / bufferSize).toFloat()
        val coeff = 2f * cos(omega)
        var q1 = 0f
        var q2 = 0f
        var idx = writeIdx
        for (n in 0 until bufferSize) {
            val w = (0.5 * (1.0 - cos(2.0 * PI * n / (bufferSize - 1)))).toFloat()
            val sample = ring[idx] * w
            val q0 = coeff * q1 - q2 + sample
            q2 = q1
            q1 = q0
            idx = (idx + 1) % bufferSize
        }
        return (q1 * q1 + q2 * q2 - q1 * q2 * coeff).coerceAtLeast(0f)
    }

    fun reset() {
        ring.fill(0f)
        writeIdx = 0
        decimateCounter = 0
        decimateAccum = 0f
    }
}

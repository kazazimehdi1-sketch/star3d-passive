package com.example.passive.dsp

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Zero-allocation, lock-free Single-Producer / Single-Consumer (SPSC) circular ring buffer
 * designed for 192 kHz low-latency AudioRecord DMA acquisition -> real-time STFT processing.
 *
 * Producer (THREAD_PRIORITY_URGENT_AUDIO) never blocks: if the consumer lags behind,
 * the oldest unread frames are gracefully skipped so STFT & UI always process live field signal.
 */
class LockFreeAudioRingBuffer(
    requestedCapacity: Int = DEFAULT_CAPACITY
) {
    val capacity: Int = nextPowerOfTwo(requestedCapacity.coerceAtLeast(1024))
    private val mask: Int = capacity - 1
    private val buffer = FloatArray(capacity)

    private val writePos = AtomicInteger(0)
    private val readPos = AtomicInteger(0)
    private val overrunCount = AtomicLong(0L)
    private val totalWrittenCount = AtomicLong(0L)

    fun write(src: FloatArray, offset: Int, count: Int): Int {
        if (count <= 0) return 0
        val toWrite = min(count, capacity)
        val srcOffset = offset + (count - toWrite)

        var r = readPos.get()
        var w = writePos.get()
        val buffered = w - r
        val free = capacity - buffered

        if (toWrite > free) {
            val drop = toWrite - free
            // Advance read index to overwrite oldest unread samples instead of blocking AudioRecord
            readPos.lazySet(r + drop)
            overrunCount.addAndGet(drop.toLong())
        }

        val startIdx = w and mask
        val firstPart = min(toWrite, capacity - startIdx)
        System.arraycopy(src, srcOffset, buffer, startIdx, firstPart)
        val remaining = toWrite - firstPart
        if (remaining > 0) {
            System.arraycopy(src, srcOffset + firstPart, buffer, 0, remaining)
        }

        writePos.lazySet(w + toWrite)
        totalWrittenCount.addAndGet(toWrite.toLong())
        return toWrite
    }

    fun read(dst: FloatArray, maxCount: Int): Int {
        if (maxCount <= 0) return 0
        val w = writePos.get()
        val r = readPos.get()
        val avail = (w - r).coerceAtLeast(0)
        if (avail == 0) return 0

        val toRead = min(avail, min(maxCount, dst.size))
        val startIdx = r and mask
        val firstPart = min(toRead, capacity - startIdx)
        System.arraycopy(buffer, startIdx, dst, 0, firstPart)
        val remaining = toRead - firstPart
        if (remaining > 0) {
            System.arraycopy(buffer, 0, dst, firstPart, remaining)
        }

        readPos.lazySet(r + toRead)
        return toRead
    }

    /**
     * Drops stale queued audio beyond [maxLagSamples] so STFT & visual radar never lag behind real time.
     */
    fun skipStaleIfLagging(maxLagSamples: Int): Int {
        val clampedLag = maxLagSamples.coerceIn(256, capacity)
        val w = writePos.get()
        val r = readPos.get()
        val avail = w - r
        if (avail > clampedLag) {
            val skip = avail - clampedLag
            readPos.lazySet(r + skip)
            overrunCount.addAndGet(skip.toLong())
            return skip
        }
        return 0
    }

    fun availableRead(): Int = (writePos.get() - readPos.get()).coerceIn(0, capacity)

    fun fillPercent(): Int = ((availableRead() * 100f) / capacity).toInt().coerceIn(0, 100)

    fun totalOverruns(): Long = overrunCount.get()

    fun totalWritten(): Long = totalWrittenCount.get()

    fun clear() {
        readPos.set(0)
        writePos.set(0)
        overrunCount.set(0L)
        totalWrittenCount.set(0L)
        buffer.fill(0f)
    }

    companion object {
        // 65,536 floats = 2^16 (~341ms @ 192kHz, 256 KB static allocation)
        const val DEFAULT_CAPACITY = 65536

        private fun nextPowerOfTwo(n: Int): Int {
            var v = n - 1
            v = v or (v shr 1)
            v = v or (v shr 2)
            v = v or (v shr 4)
            v = v or (v shr 8)
            v = v or (v shr 16)
            return v + 1
        }
    }
}

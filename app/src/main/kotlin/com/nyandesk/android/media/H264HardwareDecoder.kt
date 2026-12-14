package com.nyandesk.android.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.nyandesk.android.core.VideoFrameMsg
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-latency hardware H.264 (Annex-B) decoder backed by Android `MediaCodec`,
 * rendering directly to a `Surface` for zero-copy 60 FPS desktop streaming.
 *
 * Low-latency upgrades:
 * - Configures `KEY_PRIORITY = 0`, `KEY_OPERATING_RATE = Short.MAX_VALUE`, and `KEY_LOW_LATENCY = 1` (API 30+)
 * - Latest-frame rendering: drops queued intermediate output buffers (`render = false`) so latency never piles up
 * - Tracks EWMA decode time for closed-loop `NetworkFeedback (0x0107)` telemetry
 */
class H264HardwareDecoder(
    private val onNeedKeyframe: () -> Unit,
    private val onHardwareFailure: (String) -> Unit,
) {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var width: Int = 0
    private var height: Int = 0
    private var waitingForKeyFrame = true
    private var ptsUs = 0L
    private val bufferInfo = MediaCodec.BufferInfo()
    private val failed = AtomicBoolean(false)
    private val ewmaDecodeMs = AtomicInteger(0)

    val averageDecodeTimeMs: Int get() = ewmaDecodeMs.get()

    fun attachSurface(newSurface: Surface?) {
        synchronized(lock) {
            if (surface === newSurface) return
            releaseCodecLocked()
            surface = newSurface
            waitingForKeyFrame = true
            failed.set(false)
            if (newSurface != null && newSurface.isValid) {
                onNeedKeyframe()
            }
        }
    }

    fun decode(frame: VideoFrameMsg): Boolean {
        if (failed.get() || frame.width <= 0 || frame.height <= 0 || frame.payload.isEmpty()) {
            return false
        }

        val startNs = System.nanoTime()
        synchronized(lock) {
            val targetSurface = surface
            if (targetSurface == null || !targetSurface.isValid) {
                return false
            }

            if (codec == null || width != frame.width || height != frame.height) {
                if (!configureLocked(frame.width, frame.height, targetSurface)) {
                    return false
                }
                waitingForKeyFrame = true
                if (!frame.isKeyFrame && !containsKeyNal(frame.payload)) {
                    onNeedKeyframe()
                    return false
                }
            }

            val isKey = frame.isKeyFrame || containsKeyNal(frame.payload)
            if (waitingForKeyFrame) {
                if (!isKey) {
                    onNeedKeyframe()
                    return false
                }
                waitingForKeyFrame = false
            }

            val mc = codec ?: return false
            return try {
                val inputIdx = mc.dequeueInputBuffer(12_000L)
                if (inputIdx >= 0) {
                    val buf = mc.getInputBuffer(inputIdx)
                    if (buf != null) {
                        buf.clear()
                        if (buf.capacity() >= frame.payload.size) {
                            buf.put(frame.payload)
                            val flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            ptsUs += 16_667L
                            mc.queueInputBuffer(inputIdx, 0, frame.payload.size, ptsUs, flags)
                        } else {
                            // Oversized payload cannot fit in input buffer; request clean keyframe
                            mc.queueInputBuffer(inputIdx, 0, 0, 0, 0)
                            waitingForKeyFrame = true
                            onNeedKeyframe()
                            return false
                        }
                    }
                } else {
                    // Decoder stalled; drain pending outputs first and request recovery if stuck
                    drainOutputsLatestOnlyLocked(mc)
                    return false
                }

                val rendered = drainOutputsLatestOnlyLocked(mc)
                if (rendered) {
                    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceIn(0, 500)
                    val prev = ewmaDecodeMs.get()
                    val next = if (prev == 0) elapsedMs else ((prev * 3 + elapsedMs) / 4)
                    ewmaDecodeMs.set(next)
                }
                rendered
            } catch (e: Exception) {
                releaseCodecLocked()
                waitingForKeyFrame = true
                if (failed.compareAndSet(false, true)) {
                    onHardwareFailure(e.message ?: "H.264 硬件解码异常")
                }
                false
            }
        }
    }

    /**
     * Drains all immediately available output buffers from MediaCodec, dropping stale intermediate
     * frames (`render = false`) and rendering only the newest decoded frame (`render = true`).
     */
    private fun drainOutputsLatestOnlyLocked(mc: MediaCodec): Boolean {
        var latestOutIdx = -1
        for (attempt in 0 until 8) {
            val timeoutUs = if (attempt == 0 && latestOutIdx < 0) 3_000L else 0L
            val outIdx = mc.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIdx >= 0 -> {
                    if (latestOutIdx >= 0) {
                        // Drop stale intermediate buffer so visual latency never accumulates
                        mc.releaseOutputBuffer(latestOutIdx, false)
                    }
                    latestOutIdx = outIdx
                }

                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                else -> break
            }
        }
        return if (latestOutIdx >= 0) {
            mc.releaseOutputBuffer(latestOutIdx, true)
            true
        } else {
            false
        }
    }

    fun reset() {
        synchronized(lock) {
            releaseCodecLocked()
            waitingForKeyFrame = true
            failed.set(false)
            ewmaDecodeMs.set(0)
        }
    }

    fun release() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
        }
    }

    private fun configureLocked(w: Int, h: Int, targetSurface: Surface): Boolean {
        releaseCodecLocked()
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time priority
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(w * h, 1024 * 1024))

            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.configure(format, targetSurface, null, 0)
            mc.start()
            codec = mc
            width = w
            height = h
            ptsUs = 0L
            true
        } catch (e: Exception) {
            releaseCodecLocked()
            if (failed.compareAndSet(false, true)) {
                onHardwareFailure(e.message ?: "无法初始化 H.264 硬解器")
            }
            false
        }
    }

    private fun releaseCodecLocked() {
        val mc = codec ?: return
        codec = null
        width = 0
        height = 0
        runCatching { mc.stop() }
        runCatching { mc.release() }
    }

    companion object {
        fun containsKeyNal(annexB: ByteArray): Boolean {
            val n = annexB.size
            var i = 0
            while (i + 4 < n) {
                if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0) {
                    val nalPos = when {
                        annexB[i + 2].toInt() == 1 -> i + 3
                        annexB[i + 2].toInt() == 0 && annexB[i + 3].toInt() == 1 -> i + 4
                        else -> -1
                    }
                    if (nalPos in 0 until n) {
                        val nalType = annexB[nalPos].toInt() and 0x1F
                        if (nalType == 5 || nalType == 7) return true
                    }
                }
                i++
            }
            return false
        }
    }
}

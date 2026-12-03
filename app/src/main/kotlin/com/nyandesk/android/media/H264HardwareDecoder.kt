package com.nyandesk.android.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.nyandesk.android.core.VideoFrameMsg
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency hardware H.264 (Annex-B) decoder backed by Android `MediaCodec`,
 * rendering directly to a `Surface` for zero-copy 60 FPS desktop streaming.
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
                val inputIdx = mc.dequeueInputBuffer(15_000L)
                if (inputIdx >= 0) {
                    val buf = mc.getInputBuffer(inputIdx)
                    if (buf != null) {
                        buf.clear()
                        if (buf.capacity() >= frame.payload.size) {
                            buf.put(frame.payload)
                            val flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            ptsUs += 33_333L
                            mc.queueInputBuffer(inputIdx, 0, frame.payload.size, ptsUs, flags)
                        } else {
                            mc.queueInputBuffer(inputIdx, 0, 0, 0, 0)
                        }
                    }
                }

                var rendered = false
                for (attempt in 0 until 8) {
                    val outIdx = mc.dequeueOutputBuffer(bufferInfo, if (attempt == 0) 4_000L else 0L)
                    when {
                        outIdx >= 0 -> {
                            mc.releaseOutputBuffer(outIdx, true)
                            rendered = true
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                        else -> break
                    }
                }
                rendered || true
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

    fun reset() {
        synchronized(lock) {
            releaseCodecLocked()
            waitingForKeyFrame = true
            failed.set(false)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(w * h, 512 * 1024))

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

package com.nyandesk.android.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Low-latency RFC 6716 Opus audio decoder backed by Android's native `MediaCodec` (`audio/opus`, API 29+).
 * Decodes 48 kHz Stereo 20ms Opus frames from Windows `libopus` into interleaved S16LE PCM for AudioTrack.
 */
class OpusAudioDecoder {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var configuredRate: Int = 0
    private var configuredChannels: Int = 0
    private var ptsUs: Long = 0L
    @Volatile
    private var failed: Boolean = false

    val isFailed: Boolean get() = failed

    @Synchronized
    fun decode(opusPacket: ByteArray, sampleRate: Int = 48000, channels: Int = 2): ShortArray? {
        if (opusPacket.isEmpty() || failed || !isSupported()) return null
        val mc = ensureCodecLocked(sampleRate, channels) ?: return null

        return try {
            val inIdx = mc.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    inBuf.put(opusPacket)
                    mc.queueInputBuffer(inIdx, 0, opusPacket.size, ptsUs, 0)
                    ptsUs += 20_000L
                }
            }

            val info = MediaCodec.BufferInfo()
            val outChunks = ArrayList<ShortArray>(2)
            var totalShorts = 0
            while (true) {
                val outIdx = mc.dequeueOutputBuffer(info, if (totalShorts == 0) 8_000L else 0L)
                if (outIdx >= 0) {
                    val outBuf = mc.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size >= 2) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val count = info.size / 2
                        val shorts = ShortArray(count)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        outChunks += shorts
                        totalShorts += count
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue
                } else {
                    break
                }
            }

            if (totalShorts == 0) {
                null
            } else if (outChunks.size == 1) {
                outChunks[0]
            } else {
                val merged = ShortArray(totalShorts)
                var pos = 0
                for (c in outChunks) {
                    System.arraycopy(c, 0, merged, pos, c.size)
                    pos += c.size
                }
                merged
            }
        } catch (_: Exception) {
            releaseInternal()
            failed = true
            null
        }
    }

    @Synchronized
    fun reset() {
        releaseInternal()
        ptsUs = 0L
        failed = false
    }

    @Synchronized
    fun release() {
        releaseInternal()
    }

    private fun ensureCodecLocked(sampleRate: Int, channels: Int): MediaCodec? {
        if (codec != null && configuredRate == sampleRate && configuredChannels == channels) {
            return codec
        }
        releaseInternal()
        if (!isSupported()) return null

        val safeRate = sampleRate.coerceIn(8000, 48000)
        val safeChannels = channels.coerceIn(1, 2)
        return try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, safeRate, safeChannels).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHeadCsd0(safeChannels, safeRate)))
                setByteBuffer("csd-1", ByteBuffer.wrap(longToLittleEndian8(PRE_SKIP_NS)))
                setByteBuffer("csd-2", ByteBuffer.wrap(longToLittleEndian8(SEEK_PREROLL_NS)))
            }
            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            mc.configure(format, null, null, 0)
            mc.start()
            codec = mc
            configuredRate = safeRate
            configuredChannels = safeChannels
            ptsUs = 0L
            mc
        } catch (_: Exception) {
            failed = true
            null
        }
    }

    private fun releaseInternal() {
        val mc = codec
        codec = null
        configuredRate = 0
        configuredChannels = 0
        if (mc != null) {
            runCatching { mc.stop() }
            runCatching { mc.release() }
        }
    }

    companion object {
        private const val PRE_SKIP_SAMPLES = 312
        private const val PRE_SKIP_NS = 6_500_000L     // 312 samples @ 48 kHz
        private const val SEEK_PREROLL_NS = 80_000_000L // 80 ms RFC 7845 standard

        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        /** Builds RFC 7845 19-byte OpusHead identification header for Android MediaCodec csd-0. */
        fun buildOpusHeadCsd0(channels: Int = 2, sampleRate: Int = 48000): ByteArray {
            val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("OpusHead".toByteArray(StandardCharsets.US_ASCII))
            buf.put(1) // Version 1
            buf.put(channels.toByte())
            buf.putShort(PRE_SKIP_SAMPLES.toShort())
            buf.putInt(sampleRate)
            buf.putShort(0) // Output gain 0 dB
            buf.put(0) // Channel mapping family 0 (mono/stereo)
            return buf.array()
        }

        fun longToLittleEndian8(v: Long): ByteArray {
            val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            buf.putLong(v)
            return buf.array()
        }
    }
}

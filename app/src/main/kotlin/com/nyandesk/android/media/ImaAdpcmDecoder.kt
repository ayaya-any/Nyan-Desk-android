package com.nyandesk.android.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Stereo IMA-ADPCM decoder bit-for-bit compatible with `Nyan-Desk/src/codec/AudioCodec.cpp`.
 *
 * Packet header (12 bytes on x86_64 MSVC, little-endian):
 * - `[0..3]` uint32 frameCount
 * - `[4..5]` int16 predL
 * - `[6..7]` int16 predR
 * - `[8]` uint8 indexL
 * - `[9]` uint8 indexR
 * - `[10..11]` 2-byte struct alignment padding
 * Followed by `(frameCount - 1)` bytes: low nibble = Left, high nibble = Right.
 */
object ImaAdpcmStereoDecoder {
    private const val HEADER_SIZE = 12

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8,
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
    )

    private class State(var predictor: Int, var index: Int)

    private fun decodeSample(code: Int, st: State): Short {
        val step = STEP_TABLE[st.index]
        var vpdiff = step shr 3
        if ((code and 4) != 0) vpdiff += step
        if ((code and 2) != 0) vpdiff += (step shr 1)
        if ((code and 1) != 0) vpdiff += (step shr 2)

        if ((code and 8) != 0) {
            st.predictor -= vpdiff
        } else {
            st.predictor += vpdiff
        }
        st.predictor = st.predictor.coerceIn(-32768, 32767)
        st.index = (st.index + INDEX_TABLE[code and 0x0F]).coerceIn(0, 88)
        return st.predictor.toShort()
    }

    fun decode(packet: ByteArray): ShortArray? {
        if (packet.size < HEADER_SIZE) return null
        val bb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val frameCount = bb.int.toLong() and 0xFFFFFFFFL
        if (frameCount <= 0L || frameCount > 48_000L) return null
        val count = frameCount.toInt()
        val bodyFrames = if (count > 1) count - 1 else 0
        if (packet.size < HEADER_SIZE + bodyFrames) return null

        val predL = bb.short.toInt()
        val predR = bb.short.toInt()
        val idxL = (bb.get().toInt() and 0xFF).coerceIn(0, 88)
        val idxR = (bb.get().toInt() and 0xFF).coerceIn(0, 88)

        val out = ShortArray(count * 2)
        out[0] = predL.toShort()
        out[1] = predR.toShort()

        val stL = State(predL, idxL)
        val stR = State(predR, idxR)
        for (i in 1 until count) {
            val packed = packet[HEADER_SIZE + i - 1].toInt() and 0xFF
            out[i * 2] = decodeSample(packed and 0x0F, stL)
            out[i * 2 + 1] = decodeSample((packed ushr 4) and 0x0F, stR)
        }
        return out
    }

    /** Companion encoder for unit testing round-trip accuracy. */
    fun encode(interleavedStereo: ShortArray): ByteArray {
        val frames = interleavedStereo.size / 2
        if (frames <= 0) return ByteArray(0)
        val bodyFrames = if (frames > 1) frames - 1 else 0
        val out = ByteArray(HEADER_SIZE + bodyFrames)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(frames)
        bb.putShort(interleavedStereo[0])
        bb.putShort(interleavedStereo[1])
        bb.put(0)
        bb.put(0)
        bb.putShort(0) // 2-byte alignment padding

        val stL = State(interleavedStereo[0].toInt(), 0)
        val stR = State(interleavedStereo[1].toInt(), 0)
        for (i in 1 until frames) {
            val nL = encodeSample(interleavedStereo[i * 2].toInt(), stL)
            val nR = encodeSample(interleavedStereo[i * 2 + 1].toInt(), stR)
            out[HEADER_SIZE + i - 1] = ((nL and 0x0F) or ((nR and 0x0F) shl 4)).toByte()
        }
        return out
    }

    private fun encodeSample(sample: Int, st: State): Int {
        var diff = sample - st.predictor
        var code = 0
        if (diff < 0) {
            code = 8
            diff = -diff
        }
        var step = STEP_TABLE[st.index]
        var vpdiff = step shr 3
        if (diff >= step) {
            code = code or 4
            diff -= step
            vpdiff += step
        }
        step = step shr 1
        if (diff >= step) {
            code = code or 2
            diff -= step
            vpdiff += step
        }
        step = step shr 1
        if (diff >= step) {
            code = code or 1
            vpdiff += step
        }
        if ((code and 8) != 0) st.predictor -= vpdiff else st.predictor += vpdiff
        st.predictor = st.predictor.coerceIn(-32768, 32767)
        st.index = (st.index + INDEX_TABLE[code]).coerceIn(0, 88)
        return code
    }
}

class AudioPlaybackEngine {
    private val lock = Any()
    private var track: AudioTrack? = null
    private var currentSampleRate = 0
    private var currentChannels = 0

    @Volatile
    var muted: Boolean = false
        set(value) {
            field = value
            synchronized(lock) {
                track?.setVolume(if (value) 0f else volume)
            }
        }

    @Volatile
    var volume: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            synchronized(lock) {
                track?.setVolume(if (muted) 0f else field)
            }
        }

    fun playPcm16(samples: ShortArray, sampleRate: Int = 48000, channels: Int = 2) {
        if (samples.isEmpty() || muted) return
        synchronized(lock) {
            val t = ensureTrackLocked(sampleRate, channels) ?: return
            runCatching {
                t.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
            }
        }
    }

    fun playRawPcm16Le(bytes: ByteArray, sampleRate: Int = 48000, channels: Int = 2) {
        if (bytes.size < 4 || muted) return
        val shorts = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        playPcm16(shorts, sampleRate, channels)
    }

    fun stop() {
        synchronized(lock) {
            runCatching {
                track?.pause()
                track?.flush()
                track?.release()
            }
            track = null
            currentSampleRate = 0
            currentChannels = 0
        }
    }

    private fun ensureTrackLocked(sampleRate: Int, channels: Int): AudioTrack? {
        if (track != null && currentSampleRate == sampleRate && currentChannels == channels) {
            return track
        }
        runCatching {
            track?.pause()
            track?.release()
        }
        track = null

        val rate = sampleRate.coerceIn(8000, 96000)
        val chMask = if (channels <= 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null

        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(chMask)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, rate * 2 * 2 / 25))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrNull() ?: return null

        created.setVolume(if (muted) 0f else volume)
        created.play()
        track = created
        currentSampleRate = sampleRate
        currentChannels = channels
        return created
    }
}

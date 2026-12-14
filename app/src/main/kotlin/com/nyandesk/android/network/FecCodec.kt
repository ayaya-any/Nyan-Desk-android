package com.nyandesk.android.network

import com.nyandesk.android.core.Aes256GcmCipher
import com.nyandesk.android.core.MsgType
import java.util.TreeMap
import kotlin.math.ceil

/**
 * GF(256) Cauchy Reed-Solomon Erasure FEC and zero-HoL media datagram reassembler,
 * bit-identical to `Nyan-Desk-Core/crates/nyan-transport/src/fec.rs`:
 * - Primitive polynomial `0x11D` (x^8 + x^4 + x^3 + x^2 + 1), generator `2`.
 * - Systematic Cauchy encoding matrix `C[p][d] = gfInv(p xor (M + d))`.
 * - Disjoint high-bit AES-256-GCM nonce space `(1L shl 63) or (mediaPktSeq and 0xFFFF_FFFFL)`.
 */
object FecCodec {
    const val PKT_MEDIA_DATAGRAM: Int = 7
    const val PKT_MEDIA_ACK: Int = 8

    const val MAX_MEDIA_SHARD_BYTES: Int = 1100
    const val MAX_DATA_SHARDS: Int = 128
    const val MAX_PARITY_SHARDS: Int = 32
    const val MEDIA_DATAGRAM_META_SIZE: Int = 5 // u8 parityShards + u32 BE origFrameLen
    const val MEDIA_NONCE_HIGH_BIT: Long = 1L shl 63

    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) {
                x = x xor 0x11D
            }
        }
        for (i in 255 until 512) {
            gfExp[i] = gfExp[i - 255]
        }
    }

    fun gfMul(a: Int, b: Int): Int {
        val ua = a and 0xFF
        val ub = b and 0xFF
        if (ua == 0 || ub == 0) return 0
        return gfExp[gfLog[ua] + gfLog[ub]]
    }

    fun gfInv(a: Int): Int {
        val ua = a and 0xFF
        if (ua == 0) return 0
        return gfExp[255 - gfLog[ua]]
    }

    private fun cauchyCoeff(parityRow: Int, dataCol: Int, parityCount: Int): Int {
        val x = parityRow and 0xFF
        val y = (parityCount + dataCol) and 0xFF
        return gfInv(x xor y)
    }

    fun recommendedParity(dataShards: Int, lossRate: Float, isKeyframe: Boolean): Int {
        if (dataShards <= 0 || dataShards > MAX_DATA_SHARDS) return 0
        val loss = lossRate.coerceIn(0f, 0.5f)
        val raw = when {
            loss < 0.005f -> if (isKeyframe && dataShards >= 2) 1 else 0
            loss < 0.02f -> maxOf(1, ceil(dataShards * 0.12).toInt())
            loss < 0.05f -> maxOf(1, ceil(dataShards * 0.22).toInt())
            else -> maxOf(2, ceil(dataShards * 0.35).toInt())
        }
        val maxAllowed = minOf(MAX_PARITY_SHARDS, (255 - dataShards).coerceAtLeast(0))
        return minOf(raw, maxAllowed)
    }

    data class FecEncodedFrame(
        val dataShards: Int,
        val parityShards: Int,
        val shards: List<ByteArray>,
    )

    fun encodeFrame(payload: ByteArray, parityShards: Int): FecEncodedFrame? {
        if (payload.isEmpty()) return null
        val dataShards = (payload.size + MAX_MEDIA_SHARD_BYTES - 1) / MAX_MEDIA_SHARD_BYTES
        if (dataShards <= 0 || dataShards > MAX_DATA_SHARDS) return null
        val shardLen = (payload.size + dataShards - 1) / dataShards
        val m = parityShards.coerceIn(0, minOf(MAX_PARITY_SHARDS, 255 - dataShards))

        val shards = ArrayList<ByteArray>(dataShards + m)
        for (d in 0 until dataShards) {
            val s = ByteArray(shardLen)
            val start = d * shardLen
            val end = minOf(start + shardLen, payload.size)
            if (start < end) {
                System.arraycopy(payload, start, s, 0, end - start)
            }
            shards.add(s)
        }

        for (p in 0 until m) {
            val parity = ByteArray(shardLen)
            for (d in 0 until dataShards) {
                val c = cauchyCoeff(p, d, m)
                val src = shards[d]
                if (c == 1) {
                    for (i in 0 until shardLen) {
                        parity[i] = (parity[i].toInt() xor src[i].toInt()).toByte()
                    }
                } else if (c != 0) {
                    for (i in 0 until shardLen) {
                        parity[i] = (parity[i].toInt() xor gfMul(c, src[i].toInt() and 0xFF)).toByte()
                    }
                }
            }
            shards.add(parity)
        }
        return FecEncodedFrame(dataShards, m, shards)
    }

    data class FecDecodedFrame(
        val payload: ByteArray,
        val usedFec: Boolean,
    )

    fun decodeFrame(
        dataShards: Int,
        parityShards: Int,
        origLen: Int,
        received: Array<ByteArray?>,
    ): FecDecodedFrame? {
        if (dataShards <= 0 || dataShards > MAX_DATA_SHARDS || received.size < dataShards) {
            return null
        }

        // Fast path: all K data shards present — zero matrix math!
        var allDataPresent = true
        for (d in 0 until dataShards) {
            if (received[d] == null) {
                allDataPresent = false
                break
            }
        }
        if (allDataPresent) {
            val out = ByteArray(origLen)
            var written = 0
            for (d in 0 until dataShards) {
                val s = received[d] ?: return null
                val remain = origLen - written
                if (remain <= 0) break
                val take = minOf(remain, s.size)
                System.arraycopy(s, 0, out, written, take)
                written += take
            }
            return if (written == origLen) FecDecodedFrame(out, false) else null
        }

        // Collect exactly K available shards
        val availIdx = IntArray(dataShards)
        var availCount = 0
        var shardLen = 0
        for (idx in received.indices) {
            val bytes = received[idx] ?: continue
            if (shardLen == 0) {
                shardLen = bytes.size
            } else if (bytes.size != shardLen) {
                return null
            }
            availIdx[availCount++] = idx
            if (availCount == dataShards) break
        }
        if (availCount < dataShards || shardLen == 0) return null

        val k = dataShards
        val m = parityShards
        val mat = IntArray(k * k)
        val inv = IntArray(k * k)
        for (row in 0 until k) {
            inv[row * k + row] = 1
            val idx = availIdx[row]
            if (idx < k) {
                mat[row * k + idx] = 1
            } else {
                val p = idx - k
                if (p >= m) return null
                for (col in 0 until k) {
                    mat[row * k + col] = cauchyCoeff(p, col, m)
                }
            }
        }

        // Gauss-Jordan inversion over GF(256)
        for (col in 0 until k) {
            var pivot = col
            while (pivot < k && mat[pivot * k + col] == 0) {
                pivot++
            }
            if (pivot == k) return null
            if (pivot != col) {
                for (c in 0 until k) {
                    val tmpM = mat[col * k + c]
                    mat[col * k + c] = mat[pivot * k + c]
                    mat[pivot * k + c] = tmpM
                    val tmpI = inv[col * k + c]
                    inv[col * k + c] = inv[pivot * k + c]
                    inv[pivot * k + c] = tmpI
                }
            }
            val invDiag = gfInv(mat[col * k + col])
            if (invDiag != 1) {
                for (c in 0 until k) {
                    mat[col * k + c] = gfMul(mat[col * k + c], invDiag)
                    inv[col * k + c] = gfMul(inv[col * k + c], invDiag)
                }
            }
            for (row in 0 until k) {
                if (row == col) continue
                val factor = mat[row * k + col]
                if (factor != 0) {
                    for (c in 0 until k) {
                        mat[row * k + c] = mat[row * k + c] xor gfMul(factor, mat[col * k + c])
                        inv[row * k + c] = inv[row * k + c] xor gfMul(factor, inv[col * k + c])
                    }
                }
            }
        }

        val out = ByteArray(origLen)
        var written = 0
        val rebuilt = ByteArray(shardLen)
        for (d in 0 until k) {
            val remain = origLen - written
            if (remain <= 0) break
            val direct = received[d]
            if (direct != null) {
                val take = minOf(remain, direct.size)
                System.arraycopy(direct, 0, out, written, take)
                written += take
            } else {
                rebuilt.fill(0)
                for (r in 0 until k) {
                    val coeff = inv[d * k + r]
                    if (coeff == 0) continue
                    val src = received[availIdx[r]] ?: return null
                    if (coeff == 1) {
                        for (i in 0 until shardLen) {
                            rebuilt[i] = (rebuilt[i].toInt() xor src[i].toInt()).toByte()
                        }
                    } else {
                        for (i in 0 until shardLen) {
                            rebuilt[i] = (rebuilt[i].toInt() xor gfMul(coeff, src[i].toInt() and 0xFF)).toByte()
                        }
                    }
                }
                val take = minOf(remain, shardLen)
                System.arraycopy(rebuilt, 0, out, written, take)
                written += take
            }
        }
        return if (written == origLen) FecDecodedFrame(out, true) else null
    }

    fun buildMediaShardAad(
        msgTypeCode: Int,
        mediaFrameId: Long,
        mediaPktSeq: Long,
        shardIdx: Int,
        dataShards: Int,
    ): ByteArray {
        val aad = ByteArray(14)
        aad[0] = 'M'.code.toByte()
        aad[1] = 'D'.code.toByte()
        aad[2] = ((msgTypeCode ushr 8) and 0xFF).toByte()
        aad[3] = (msgTypeCode and 0xFF).toByte()
        aad[4] = ((mediaFrameId ushr 24) and 0xFFL).toByte()
        aad[5] = ((mediaFrameId ushr 16) and 0xFFL).toByte()
        aad[6] = ((mediaFrameId ushr 8) and 0xFFL).toByte()
        aad[7] = (mediaFrameId and 0xFFL).toByte()
        aad[8] = ((mediaPktSeq ushr 24) and 0xFFL).toByte()
        aad[9] = ((mediaPktSeq ushr 16) and 0xFFL).toByte()
        aad[10] = ((mediaPktSeq ushr 8) and 0xFFL).toByte()
        aad[11] = (mediaPktSeq and 0xFFL).toByte()
        aad[12] = (shardIdx and 0xFF).toByte()
        aad[13] = (dataShards and 0xFF).toByte()
        return aad
    }

    fun packMediaHeaderMeta(msgTypeCode: Int, shardIdx: Int, dataShards: Int): Long =
        (((msgTypeCode.toLong() and 0xFFFFL) shl 16) or
            ((shardIdx.toLong() and 0xFFL) shl 8) or
            (dataShards.toLong() and 0xFFL))

    fun unpackMediaHeaderMeta(meta: Long): Triple<Int, Int, Int> = Triple(
        ((meta ushr 16) and 0xFFFFL).toInt(),
        ((meta ushr 8) and 0xFFL).toInt(),
        (meta and 0xFFL).toInt(),
    )
}

data class ReassembledMediaFrame(
    val mediaFrameId: Long,
    val msgType: MsgType,
    val payload: ByteArray,
    val fecRecovered: Boolean,
)

data class MediaDatagramStats(
    val highestCompletedFrameId: Long,
    val receivedDatagramsDelta: Long,
    val lostDatagramsDelta: Long,
    val fecRecoveredFramesDelta: Long,
)

/**
 * Bounded zero-HoL reassembly buffer for incoming `PKT_MEDIA_DATAGRAM` packets with GF(256) RS-FEC.
 */
class MediaDatagramReassembler {
    private class PendingFrame(
        val msgType: MsgType,
        val dataShards: Int,
        val parityShards: Int,
        val origLen: Int,
        val shards: Array<ByteArray?>,
        var receivedCount: Int = 0,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val pending = TreeMap<Long, PendingFrame>()
    private var highestCompletedVideoFrameId: Long = 0L
    private var highestCompletedFrameId: Long = 0L
    private var highestSeenPktSeq: Long = -1L
    private var rxPktsSinceAck: Long = 0L
    private var lostPktsSinceAck: Long = 0L
    private var fecRecoveredSinceAck: Long = 0L

    fun ingestShard(
        cipher: Aes256GcmCipher,
        mediaPktSeq: Long,
        mediaFrameId: Long,
        headerMeta: Long,
        payload: ByteArray,
    ): ReassembledMediaFrame? {
        if (payload.size <= FecCodec.MEDIA_DATAGRAM_META_SIZE + 16) return null
        val (msgTypeCode, shardIdx, dataShards) = FecCodec.unpackMediaHeaderMeta(headerMeta)
        val msgType = MsgType.fromCode(msgTypeCode) ?: return null
        val parityShards = payload[0].toInt() and 0xFF
        val origLen = (((payload[1].toInt() and 0xFF) shl 24) or
            ((payload[2].toInt() and 0xFF) shl 16) or
            ((payload[3].toInt() and 0xFF) shl 8) or
            (payload[4].toInt() and 0xFF))
        val totalShards = dataShards + parityShards

        if (dataShards <= 0 ||
            dataShards > FecCodec.MAX_DATA_SHARDS ||
            parityShards > FecCodec.MAX_PARITY_SHARDS ||
            shardIdx < 0 ||
            shardIdx >= totalShards ||
            origLen <= 0 ||
            origLen > dataShards * FecCodec.MAX_MEDIA_SHARD_BYTES
        ) {
            return null
        }

        val aad = FecCodec.buildMediaShardAad(
            msgTypeCode = msgTypeCode,
            mediaFrameId = mediaFrameId,
            mediaPktSeq = mediaPktSeq,
            shardIdx = shardIdx,
            dataShards = dataShards,
        )
        val nonceSeq = FecCodec.MEDIA_NONCE_HIGH_BIT or (mediaPktSeq and 0xFFFF_FFFFL)
        val ciphertext = payload.copyOfRange(FecCodec.MEDIA_DATAGRAM_META_SIZE, payload.size)
        val plainShard = runCatching { cipher.decrypt(nonceSeq, aad, ciphertext) }.getOrNull() ?: return null

        // Packet-level reception & gap tracking for PKT_MEDIA_ACK loss telemetry
        rxPktsSinceAck++
        if (highestSeenPktSeq < 0L) {
            highestSeenPktSeq = mediaPktSeq
        } else {
            val diff = (mediaPktSeq - highestSeenPktSeq) and 0xFFFF_FFFFL
            if (diff in 1L..9_999L) {
                if (diff > 1L) {
                    lostPktsSinceAck += (diff - 1L)
                }
                highestSeenPktSeq = mediaPktSeq
            } else if (diff == 0L || diff >= 10_000L) {
                if (lostPktsSinceAck > 0L) lostPktsSinceAck--
            }
        }

        // Zero-HoL: drop stale video shards older than an already-completed video frame
        if (msgType == MsgType.VideoFrame && mediaFrameId <= highestCompletedVideoFrameId) {
            return null
        }

        val now = System.currentTimeMillis()
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.createdAtMs >= 180L) {
                it.remove()
            }
        }
        while (pending.size >= 12) {
            val oldest = pending.firstKey()
            if (oldest == mediaFrameId) break
            pending.remove(oldest)
        }

        val entry = pending.getOrPut(mediaFrameId) {
            PendingFrame(
                msgType = msgType,
                dataShards = dataShards,
                parityShards = parityShards,
                origLen = origLen,
                shards = arrayOfNulls(totalShards),
            )
        }
        if (entry.dataShards != dataShards ||
            entry.parityShards != parityShards ||
            entry.origLen != origLen ||
            shardIdx >= entry.shards.size
        ) {
            return null
        }

        if (entry.shards[shardIdx] == null) {
            entry.shards[shardIdx] = plainShard
            entry.receivedCount++
        }

        if (entry.receivedCount < entry.dataShards) {
            return null
        }

        val completed = pending.remove(mediaFrameId) ?: return null
        val decoded = FecCodec.decodeFrame(
            dataShards = completed.dataShards,
            parityShards = completed.parityShards,
            origLen = completed.origLen,
            received = completed.shards,
        ) ?: return null

        if (decoded.usedFec) {
            fecRecoveredSinceAck++
        }
        if (mediaFrameId > highestCompletedFrameId) {
            highestCompletedFrameId = mediaFrameId
        }
        if (completed.msgType == MsgType.VideoFrame && mediaFrameId > highestCompletedVideoFrameId) {
            highestCompletedVideoFrameId = mediaFrameId
            // Drop older incomplete video frames immediately (zero-HoL!)
            val vit = pending.entries.iterator()
            while (vit.hasNext()) {
                val e = vit.next()
                if (e.value.msgType == MsgType.VideoFrame && e.key < mediaFrameId) {
                    vit.remove()
                }
            }
        }

        return ReassembledMediaFrame(
            mediaFrameId = mediaFrameId,
            msgType = completed.msgType,
            payload = decoded.payload,
            fecRecovered = decoded.usedFec,
        )
    }

    fun takeAckStats(): MediaDatagramStats {
        val stats = MediaDatagramStats(
            highestCompletedFrameId = highestCompletedFrameId,
            receivedDatagramsDelta = rxPktsSinceAck,
            lostDatagramsDelta = lostPktsSinceAck,
            fecRecoveredFramesDelta = fecRecoveredSinceAck,
        )
        rxPktsSinceAck = 0L
        lostPktsSinceAck = 0L
        fecRecoveredSinceAck = 0L
        return stats
    }

    fun reset() {
        pending.clear()
        highestCompletedVideoFrameId = 0L
        highestCompletedFrameId = 0L
        highestSeenPktSeq = -1L
        rxPktsSinceAck = 0L
        lostPktsSinceAck = 0L
        fecRecoveredSinceAck = 0L
    }
}

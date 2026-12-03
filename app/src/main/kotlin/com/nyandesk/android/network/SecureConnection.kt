package com.nyandesk.android.network

import com.nyandesk.android.core.Aes256GcmCipher
import com.nyandesk.android.core.MsgType
import com.nyandesk.android.core.PacketPriority
import com.nyandesk.android.core.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Framed & AES-256-GCM encrypted connection matching `Nyan-Desk/src/network/SecureConnection.cpp`.
 *
 * Protocol v2 upgrade:
 * - 3-tier priority outgoing scheduler (`Critical > Media > Bulk`)
 * - Flush-time AES-256-GCM sequencing so Critical input/ping safely preempts queued Bulk file transfers
 *   without violating monotonic GCM sequence numbers
 * - Bulk backpressure pause (`>= 64 KB`) so file uploads never starve control or audio/video frames
 */
class SecureConnection(
    private val transport: ByteTransport,
) {
    private data class PendingFrame(val type: MsgType, val payload: ByteArray)

    private val queueLock = Any()
    private val writeLock = Any()
    private val queues = Array(3) { ArrayDeque<PendingFrame>() }
    private var draining = false
    private var retryJob: Job? = null
    private var activeScope: CoroutineScope? = null

    private val recvBuffer = ByteArrayOutputStream(65536)

    @Volatile
    private var encrypted: Boolean = false
    private var sendCipher: Aes256GcmCipher? = null
    private var recvCipher: Aes256GcmCipher? = null
    private var sendSeq: Long = 0L
    private var recvSeq: Long = 0L

    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val queuedBytes = AtomicLong(0L)

    val transportLabel: String get() = transport.transportKind.label
    val transportKind: TransportKind get() = transport.transportKind
    val peerAddress: String get() = transport.peerAddress
    val peerPort: Int get() = transport.peerPort
    val isOpen: Boolean get() = transport.isOpen
    val totalBytesSent: Long get() = bytesSent.get()
    val totalBytesReceived: Long get() = bytesReceived.get()
    val pendingBytesToWrite: Long get() = transport.pendingBytesToWrite + queuedBytes.get()

    fun enableEncryption(
        sendKey32: ByteArray,
        sendSalt4: ByteArray,
        recvKey32: ByteArray,
        recvSalt4: ByteArray,
    ) {
        // Flush any remaining unencrypted handshake frames before switching ciphers
        drainOutgoingQueues(forceAll = true)
        synchronized(writeLock) {
            sendCipher = Aes256GcmCipher(sendKey32, sendSalt4)
            recvCipher = Aes256GcmCipher(recvKey32, recvSalt4)
            sendSeq = 0L
            recvSeq = 0L
            encrypted = true
        }
    }

    fun sendMessage(type: MsgType, payload: ByteArray = ByteArray(0)): Boolean {
        if (!isOpen) return false
        if (payload.size > ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE) return false

        val priority = PacketPriority.forMsgType(type)
        synchronized(queueLock) {
            queues[priority.level].addLast(PendingFrame(type, payload))
            queuedBytes.addAndGet((payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong())
        }
        return drainOutgoingQueues(forceAll = false)
    }

    /** Manually triggers a flush pass (primarily useful when transport backlog drains). */
    fun flushOutgoing(): Boolean = drainOutgoingQueues(forceAll = false)

    private fun drainOutgoingQueues(forceAll: Boolean): Boolean {
        synchronized(queueLock) {
            if (draining) return true
            draining = true
        }

        var allOk = true
        try {
            while (isOpen) {
                val next: PendingFrame = synchronized(queueLock) {
                    val backlog = transport.pendingBytesToWrite
                    val criticalQ = queues[PacketPriority.Critical.level]
                    val mediaQ = queues[PacketPriority.Media.level]
                    val bulkQ = queues[PacketPriority.Bulk.level]

                    val picked = when {
                        criticalQ.isNotEmpty() -> criticalQ.removeFirst()
                        mediaQ.isNotEmpty() && (forceAll || backlog < MEDIA_BACKPRESSURE_BYTES) -> mediaQ.removeFirst()
                        bulkQ.isNotEmpty() && (forceAll || backlog < BULK_BACKPRESSURE_BYTES) -> bulkQ.removeFirst()
                        else -> null
                    }
                    if (picked != null) {
                        queuedBytes.addAndGet(-(picked.payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong())
                        picked
                    } else {
                        draining = false
                        scheduleRetryLockedIfNeeded()
                        return allOk
                    }
                }

                if (!encodeAndWriteFrame(next.type, next.payload)) {
                    allOk = false
                    break
                }
            }
        } finally {
            synchronized(queueLock) {
                draining = false
                if (isOpen) {
                    scheduleRetryLockedIfNeeded()
                }
            }
        }
        return allOk
    }

    private fun scheduleRetryLockedIfNeeded() {
        val hasPending = queues.any { it.isNotEmpty() }
        val scope = activeScope
        if (hasPending && scope != null && (retryJob == null || !retryJob!!.isActive)) {
            retryJob = scope.launch(Dispatchers.IO) {
                while (isActive && isOpen) {
                    delay(10)
                    drainOutgoingQueues(forceAll = false)
                    val stillPending = synchronized(queueLock) { queues.any { it.isNotEmpty() } }
                    if (!stillPending) break
                }
            }
        }
    }

    private fun encodeAndWriteFrame(type: MsgType, payload: ByteArray): Boolean {
        val rawType = type.code
        val frame: ByteArray
        synchronized(writeLock) {
            val body = if (encrypted) {
                val seq = sendSeq++
                val cipher = sendCipher ?: return false
                try {
                    cipher.encrypt(seq, buildAad(rawType, seq), payload)
                } catch (_: Exception) {
                    return false
                }
            } else {
                payload
            }

            if (body.size > ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE) {
                return false
            }

            frame = ByteArray(ProtocolConstants.FRAME_HEADER_SIZE + body.size)
            writeIntBE(frame, 0, ProtocolConstants.FRAME_MAGIC)
            writeShortBE(frame, 4, rawType)
            writeIntBE(frame, 6, body.size)
            if (body.isNotEmpty()) {
                System.arraycopy(body, 0, frame, ProtocolConstants.FRAME_HEADER_SIZE, body.size)
            }

            val ok = transport.write(frame)
            if (ok) {
                bytesSent.addAndGet(frame.size.toLong())
            }
            return ok
        }
    }

    fun start(
        scope: CoroutineScope,
        onMessage: (MsgType, ByteArray) -> Unit,
        onDisconnected: () -> Unit,
        onError: (String) -> Unit,
    ) {
        activeScope = scope
        transport.startReading(
            scope = scope,
            onData = { chunk -> processIncomingBytes(chunk, onMessage, onError) },
            onClosed = onDisconnected,
            onError = onError,
        )
    }

    fun close() {
        retryJob?.cancel()
        retryJob = null
        synchronized(queueLock) {
            queues.forEach { it.clear() }
            queuedBytes.set(0L)
        }
        transport.close()
    }

    private fun processIncomingBytes(
        chunk: ByteArray,
        onMessage: (MsgType, ByteArray) -> Unit,
        onError: (String) -> Unit,
    ) {
        bytesReceived.addAndGet(chunk.size.toLong())
        recvBuffer.write(chunk)

        val data = recvBuffer.toByteArray()
        var offset = 0

        while (data.size - offset >= ProtocolConstants.FRAME_HEADER_SIZE) {
            val magic = readIntBE(data, offset)
            val rawType = readUShortBE(data, offset + 4)
            val bodyLen = readIntBE(data, offset + 6)

            if (magic != ProtocolConstants.FRAME_MAGIC || bodyLen < 0 || bodyLen > ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE) {
                onError("协议帧头校验失败")
                close()
                return
            }

            val totalLen = ProtocolConstants.FRAME_HEADER_SIZE + bodyLen
            if (data.size - offset < totalLen) {
                break
            }

            val body = data.copyOfRange(offset + ProtocolConstants.FRAME_HEADER_SIZE, offset + totalLen)
            offset += totalLen

            val plaintext = if (encrypted) {
                val seq = recvSeq++
                val cipher = recvCipher
                if (cipher == null) {
                    onError("加密会话未初始化")
                    close()
                    return
                }
                try {
                    cipher.decrypt(seq, buildAad(rawType, seq), body)
                } catch (_: Exception) {
                    onError("AES-GCM 加密校验失败，连接已终止")
                    close()
                    return
                }
            } else {
                body
            }

            val msgType = MsgType.fromCode(rawType)
            if (msgType != null) {
                onMessage(msgType, plaintext)
            }
            if (!isOpen) return
        }

        recvBuffer.reset()
        if (offset < data.size) {
            recvBuffer.write(data, offset, data.size - offset)
        }
    }

    companion object {
        const val BULK_BACKPRESSURE_BYTES: Long = 64L * 1024L
        const val MEDIA_BACKPRESSURE_BYTES: Long = 512L * 1024L

        fun buildAad(msgType: Int, seq: Long): ByteArray {
            val aad = ByteArray(10)
            aad[0] = ((msgType ushr 8) and 0xFF).toByte()
            aad[1] = (msgType and 0xFF).toByte()
            for (i in 0 until 8) {
                aad[2 + i] = ((seq ushr ((7 - i) * 8)) and 0xFFL).toByte()
            }
            return aad
        }

        private fun writeShortBE(dst: ByteArray, off: Int, v: Int) {
            dst[off] = ((v ushr 8) and 0xFF).toByte()
            dst[off + 1] = (v and 0xFF).toByte()
        }

        private fun writeIntBE(dst: ByteArray, off: Int, v: Int) {
            dst[off] = ((v ushr 24) and 0xFF).toByte()
            dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
            dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
            dst[off + 3] = (v and 0xFF).toByte()
        }

        private fun readUShortBE(src: ByteArray, off: Int): Int =
            ((src[off].toInt() and 0xFF) shl 8) or (src[off + 1].toInt() and 0xFF)

        private fun readIntBE(src: ByteArray, off: Int): Int =
            ((src[off].toInt() and 0xFF) shl 24) or
                ((src[off + 1].toInt() and 0xFF) shl 16) or
                ((src[off + 2].toInt() and 0xFF) shl 8) or
                (src[off + 3].toInt() and 0xFF)
    }
}

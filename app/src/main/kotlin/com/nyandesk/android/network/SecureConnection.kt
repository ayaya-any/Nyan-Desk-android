package com.nyandesk.android.network

import com.nyandesk.android.core.Aes256GcmCipher
import com.nyandesk.android.core.MouseAction
import com.nyandesk.android.core.MsgType
import com.nyandesk.android.core.PacketPriority
import com.nyandesk.android.core.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Framed & AES-256-GCM encrypted connection aligned with `Nyan-Desk-Core/crates/nyan-transport`.
 *
 * Low-bandwidth & low-latency guarantees:
 * - 4-tier strict priority outgoing scheduler (`Critical > Audio > Video > Bulk`)
 * - Flush-time AES-256-GCM sequencing so Critical input/feedback/audio safely preempts Bulk
 * - Coalesces consecutive `MouseAction.Move` frames at the tail of Critical without crossing clicks/keys
 * - Bounded Audio queue (8 packets) & keyframe preemption on Video queue
 * - O(N) growable receive byte buffer with read/write cursor (no per-chunk full-buffer copies)
 */
class SecureConnection(
    @Volatile
    private var transport: ByteTransport,
    initialTransportLabel: String? = null,
) {
    private data class PendingFrame(val type: MsgType, val payload: ByteArray)

    private val queueLock = Any()
    private val writeLock = Any()
    private val recvLock = Any()
    private val queues = Array(PacketPriority.TIER_COUNT) { ArrayDeque<PendingFrame>() }
    private val tierBytes = LongArray(PacketPriority.TIER_COUNT)
    private var draining = false
    private var retryJob: Job? = null
    private var activeScope: CoroutineScope? = null
    private val transportGeneration = AtomicLong(1L)

    private class DrainingTransportState(
        val gen: Long,
        val encrypted: Boolean,
        val cipher: Aes256GcmCipher?,
        var seq: Long,
        var buf: ByteArray,
        var readPos: Int,
        var writePos: Int,
        val deadlineMs: Long,
        @Volatile var active: Boolean = true,
    ) {
        val lock = Any()
    }

    @Volatile
    private var drainingState: DrainingTransportState? = null

    @Volatile
    private var customTransportLabel: String? = initialTransportLabel
    @Volatile
    private var onMessageCb: ((MsgType, ByteArray) -> Unit)? = null
    @Volatile
    private var onDisconnectedCb: (() -> Unit)? = null
    @Volatile
    private var onErrorCb: ((String) -> Unit)? = null

    // O(N) growable receive ring/linear buffer with cursor
    private var recvBuf = ByteArray(65536)
    private var recvReadPos = 0
    private var recvWritePos = 0

    @Volatile
    private var encrypted: Boolean = false
    private var sendCipher: Aes256GcmCipher? = null
    @Volatile
    private var recvCipher: Aes256GcmCipher? = null
    private var sendSeq: Long = 0L
    private var recvSeq: Long = 0L

    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val queuedBytes = AtomicLong(0L)
    private val fecRecoveredRx = AtomicLong(0L)

    @Volatile
    private var udpMediaDatagramsEnabled = false
    private val mediaReassemblerLock = Any()
    private val mediaReassembler = MediaDatagramReassembler()
    private var lastMediaAckSentMs = 0L

    val transportLabel: String get() = customTransportLabel ?: transport.transportKind.label

    fun setCustomTransportLabel(label: String?) {
        customTransportLabel = label
    }
    val transportKind: TransportKind get() = transport.transportKind
    val peerAddress: String get() = transport.peerAddress
    val peerPort: Int get() = transport.peerPort
    val isOpen: Boolean get() = transport.isOpen
    val totalBytesSent: Long get() = bytesSent.get()
    val totalBytesReceived: Long get() = bytesReceived.get()
    val fecRecoveredRxFrames: Long get() = fecRecoveredRx.get()
    val isUdpMediaDatagramsEnabled: Boolean get() = udpMediaDatagramsEnabled && transport is ReliableUdpChannel
    val pendingBytesToWrite: Long get() = transport.pendingBytesToWrite + queuedBytes.get()

    fun enableUdpMediaDatagrams(enabled: Boolean) {
        udpMediaDatagramsEnabled = enabled && transport is ReliableUdpChannel
    }

    /** Exposes queued audio/video + transport bytes excluding Bulk file transfers. */
    val mediaBacklogBytes: Long
        get() = synchronized(queueLock) {
            transport.pendingBytesToWrite +
                tierBytes[PacketPriority.Audio.level] +
                tierBytes[PacketPriority.Video.level]
        }

    fun udpChannelOrNull(): ReliableUdpChannel? = transport as? ReliableUdpChannel

    fun enableEncryption(
        sendKey32: ByteArray,
        sendSalt4: ByteArray,
        recvKey32: ByteArray,
        recvSalt4: ByteArray,
    ) {
        // Flush any remaining unencrypted handshake frames before switching ciphers
        drainOutgoingQueues(forceAll = true)
        // Lock order is strictly recvLock -> writeLock everywhere to avoid ABBA deadlock
        // with processIncomingBytes(recvLock) -> onMessage -> sendMessage(writeLock).
        synchronized(recvLock) {
            synchronized(writeLock) {
                sendCipher = Aes256GcmCipher(sendKey32, sendSalt4)
                recvCipher = Aes256GcmCipher(recvKey32, recvSalt4)
                sendSeq = 0L
                recvSeq = 0L
                encrypted = true
            }
        }
    }

    fun sendMessage(type: MsgType, payload: ByteArray = ByteArray(0)): Boolean {
        if (!isOpen) return false
        if (payload.size > ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE) return false

        val priority = PacketPriority.forMsgType(type)
        val frameCost = (payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong()

        synchronized(queueLock) {
            val q = queues[priority.level]
            when (priority) {
                PacketPriority.Critical -> {
                    // Coalesce consecutive MouseAction.Move events without ever crossing clicks/keys
                    if (isMouseMove(type, payload) && q.isNotEmpty() && isMouseMove(q.peekLast()!!.type, q.peekLast()!!.payload)) {
                        val old = q.removeLast()
                        val oldCost = (old.payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong()
                        tierBytes[priority.level] -= oldCost
                        queuedBytes.addAndGet(-oldCost)
                    }
                }

                PacketPriority.Audio -> {
                    while (q.size >= MAX_QUEUED_AUDIO_PACKETS) {
                        val dropped = q.removeFirst()
                        val droppedCost = (dropped.payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong()
                        tierBytes[priority.level] -= droppedCost
                        queuedBytes.addAndGet(-droppedCost)
                    }
                }

                PacketPriority.Video -> {
                    // If a new keyframe arrives, purge stale queued video frames ahead of it
                    if (type == MsgType.VideoFrame && isVideoKeyframePayload(payload) && q.isNotEmpty()) {
                        var droppedBytes = 0L
                        while (q.isNotEmpty()) {
                            val old = q.removeFirst()
                            droppedBytes += (old.payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong()
                        }
                        tierBytes[priority.level] -= droppedBytes
                        queuedBytes.addAndGet(-droppedBytes)
                    }
                }

                PacketPriority.Bulk -> Unit
            }

            q.addLast(PendingFrame(type, payload))
            tierBytes[priority.level] += frameCost
            queuedBytes.addAndGet(frameCost)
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
                    val audioQ = queues[PacketPriority.Audio.level]
                    val videoQ = queues[PacketPriority.Video.level]
                    val bulkQ = queues[PacketPriority.Bulk.level]

                    val pickedTier: Int
                    val picked: PendingFrame?
                    when {
                        criticalQ.isNotEmpty() -> {
                            pickedTier = PacketPriority.Critical.level
                            picked = criticalQ.removeFirst()
                        }

                        audioQ.isNotEmpty() && (forceAll || backlog < AUDIO_BACKPRESSURE_BYTES) -> {
                            pickedTier = PacketPriority.Audio.level
                            picked = audioQ.removeFirst()
                        }

                        videoQ.isNotEmpty() && (forceAll || backlog < VIDEO_BACKPRESSURE_BYTES) -> {
                            pickedTier = PacketPriority.Video.level
                            picked = videoQ.removeFirst()
                        }

                        bulkQ.isNotEmpty() && (forceAll || backlog < BULK_BACKPRESSURE_BYTES) -> {
                            pickedTier = PacketPriority.Bulk.level
                            picked = bulkQ.removeFirst()
                        }

                        else -> {
                            pickedTier = -1
                            picked = null
                        }
                    }

                    if (picked != null) {
                        val cost = (picked.payload.size + ProtocolConstants.FRAME_HEADER_SIZE).toLong()
                        tierBytes[pickedTier] = (tierBytes[pickedTier] - cost).coerceAtLeast(0L)
                        queuedBytes.addAndGet(-cost)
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
                    delay(8)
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

            if (body.size > MAX_WIRE_FRAME_BODY_SIZE) {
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
        onMessageCb = onMessage
        onDisconnectedCb = onDisconnected
        onErrorCb = onError
        val gen = transportGeneration.get()
        attachTransportCallbacks(scope, transport, gen)
    }

    private fun attachTransportCallbacks(
        scope: CoroutineScope,
        target: ByteTransport,
        gen: Long,
    ) {
        (target as? ReliableUdpChannel)?.setMediaDatagramCallback { dgram ->
            if (transportGeneration.get() != gen) return@setMediaDatagramCallback
            onMessageCb?.let { processIncomingMediaDatagram(dgram, it) }
        }
        target.startReading(
            scope = scope,
            onData = { chunk ->
                val onMsg = onMessageCb ?: return@startReading
                if (transportGeneration.get() != gen) {
                    val ds = drainingState
                    if (ds != null && ds.gen == gen && ds.active && System.currentTimeMillis() < ds.deadlineMs) {
                        processDrainingBytes(ds, chunk, onMsg)
                    }
                    return@startReading
                }
                val onErr = onErrorCb ?: return@startReading
                synchronized(recvLock) {
                    if (transportGeneration.get() != gen) {
                        val ds = drainingState
                        if (ds != null && ds.gen == gen && ds.active && System.currentTimeMillis() < ds.deadlineMs) {
                            processDrainingBytes(ds, chunk, onMsg)
                        }
                        return@synchronized
                    }
                    processIncomingBytes(chunk, onMsg, onErr)
                }
            },
            onClosed = {
                if (transportGeneration.get() == gen) {
                    onDisconnectedCb?.invoke()
                } else {
                    val ds = drainingState
                    if (ds != null && ds.gen == gen) ds.active = false
                }
            },
            onError = { err ->
                if (transportGeneration.get() == gen) {
                    onErrorCb?.invoke(err)
                } else {
                    val ds = drainingState
                    if (ds != null && ds.gen == gen) ds.active = false
                }
            },
        )
    }

    /**
     * Atomically hot-swaps the active encrypted transport (e.g., Relay TCP -> authenticated P2P
     * UDP or P2P TCP) using Make-Before-Break old-transport draining (500ms) so in-flight Relay
     * control/file frames are never dropped and retiring the old Relay socket never disconnects.
     */
    fun hotSwapTransport(
        newTransport: ByteTransport,
        sendKey32: ByteArray,
        sendSalt4: ByteArray,
        recvKey32: ByteArray,
        recvSalt4: ByteArray,
        initialBytes: ByteArray = ByteArray(0),
        overrideLabel: String? = null,
    ): Boolean {
        val scope = activeScope ?: return false
        val oldTransport = transport
        val oldGen: Long
        val nextGen: Long
        val oldDrainer: DrainingTransportState

        // Lock order is strictly recvLock -> writeLock to match processIncomingBytes -> sendMessage.
        synchronized(recvLock) {
            synchronized(writeLock) {
                oldGen = transportGeneration.get()
                val unread = (recvWritePos - recvReadPos).coerceAtLeast(0)
                val leftoverBuf = ByteArray(maxOf(65536, unread))
                if (unread > 0) {
                    System.arraycopy(recvBuf, recvReadPos, leftoverBuf, 0, unread)
                }
                oldDrainer = DrainingTransportState(
                    gen = oldGen,
                    encrypted = encrypted,
                    cipher = recvCipher,
                    seq = recvSeq,
                    buf = leftoverBuf,
                    readPos = 0,
                    writePos = unread,
                    deadlineMs = System.currentTimeMillis() + 500L,
                )
                drainingState = oldDrainer
                nextGen = transportGeneration.incrementAndGet()

                (oldTransport as? ReliableUdpChannel)?.setMediaDatagramCallback(null)
                synchronized(mediaReassemblerLock) {
                    mediaReassembler.reset()
                }
                sendCipher = Aes256GcmCipher(sendKey32, sendSalt4)
                recvCipher = Aes256GcmCipher(recvKey32, recvSalt4)
                sendSeq = 0L
                recvSeq = 0L
                encrypted = true
                recvReadPos = 0
                recvWritePos = 0
                transport = newTransport
                customTransportLabel = overrideLabel
                if (newTransport !is ReliableUdpChannel) {
                    udpMediaDatagramsEnabled = false
                }
            }
        }

        // Process any complete frames already sitting in the old transport's buffer before swap.
        onMessageCb?.let { cb ->
            if (oldDrainer.writePos > oldDrainer.readPos) {
                processDrainingBytes(oldDrainer, ByteArray(0), cb)
            }
        }

        // Process any caller-supplied leading bytes BEFORE attaching newTransport's callbacks so
        // pre-buffered chunks on newTransport always follow initialBytes in strict stream order.
        if (initialBytes.isNotEmpty()) {
            val onMsg = onMessageCb
            val onErr = onErrorCb
            if (onMsg != null && onErr != null) {
                synchronized(recvLock) {
                    if (transportGeneration.get() == nextGen) {
                        processIncomingBytes(initialBytes, onMsg, onErr)
                    }
                }
            }
        }

        if (isOpen && transportGeneration.get() == nextGen) {
            attachTransportCallbacks(scope, newTransport, nextGen)
        }

        // Flush any queued frames over the new P2P transport immediately
        drainOutgoingQueues(forceAll = false)

        // Make-Before-Break: stop draining old Relay after 550ms and close socket after 1500ms
        // so the slower peer finishes NYUP + hot-swap before seeing TCP FIN on Relay.
        scope.launch(Dispatchers.IO) {
            delay(550)
            oldDrainer.active = false
            if (drainingState === oldDrainer) drainingState = null
            delay(950)
            runCatching { oldTransport.close() }
        }
        return true
    }

    private fun processDrainingBytes(
        ds: DrainingTransportState,
        chunk: ByteArray,
        onMessage: (MsgType, ByteArray) -> Unit,
    ) {
        synchronized(ds.lock) {
            if (!ds.active) return
            if (chunk.isNotEmpty()) {
                bytesReceived.addAndGet(chunk.size.toLong())
                val unread = ds.writePos - ds.readPos
                if (ds.readPos > 0 && (ds.buf.size - ds.writePos < chunk.size || ds.readPos > ds.buf.size / 2)) {
                    if (unread > 0) System.arraycopy(ds.buf, ds.readPos, ds.buf, 0, unread)
                    ds.readPos = 0
                    ds.writePos = unread
                }
                val required = ds.writePos + chunk.size
                if (required > ds.buf.size) {
                    val grown = ByteArray(maxOf(ds.buf.size * 2, required))
                    if (unread > 0) System.arraycopy(ds.buf, ds.readPos, grown, 0, unread)
                    ds.buf = grown
                    ds.readPos = 0
                    ds.writePos = unread
                }
                System.arraycopy(chunk, 0, ds.buf, ds.writePos, chunk.size)
                ds.writePos += chunk.size
            }

            while (ds.active && ds.writePos - ds.readPos >= ProtocolConstants.FRAME_HEADER_SIZE) {
                val magic = readIntBE(ds.buf, ds.readPos)
                val rawType = readUShortBE(ds.buf, ds.readPos + 4)
                val bodyLen = readIntBE(ds.buf, ds.readPos + 6)
                if (magic != ProtocolConstants.FRAME_MAGIC || bodyLen < 0 || bodyLen > MAX_WIRE_FRAME_BODY_SIZE) {
                    ds.active = false
                    return
                }
                val totalLen = ProtocolConstants.FRAME_HEADER_SIZE + bodyLen
                if (ds.writePos - ds.readPos < totalLen) break

                val bodyStart = ds.readPos + ProtocolConstants.FRAME_HEADER_SIZE
                val body = ds.buf.copyOfRange(bodyStart, bodyStart + bodyLen)
                ds.readPos += totalLen

                val plaintext = if (ds.encrypted) {
                    val seq = ds.seq++
                    val cipher = ds.cipher ?: run {
                        ds.active = false
                        return
                    }
                    try {
                        cipher.decrypt(seq, buildAad(rawType, seq), body)
                    } catch (_: Exception) {
                        ds.active = false
                        return
                    }
                } else {
                    body
                }

                val msgType = MsgType.fromCode(rawType)
                if (msgType != null) {
                    onMessage(msgType, plaintext)
                }
            }
        }
    }

    private fun processIncomingMediaDatagram(
        dgram: IncomingMediaDatagram,
        onMessage: (MsgType, ByteArray) -> Unit,
    ) {
        if (!encrypted) return
        val cipher = recvCipher ?: return
        bytesReceived.addAndGet((ReliableUdpChannel.HEADER_SIZE + dgram.payload.size).toLong())

        val assembled: ReassembledMediaFrame?
        val ackStats: MediaDatagramStats?
        synchronized(mediaReassemblerLock) {
            assembled = mediaReassembler.ingestShard(
                cipher = cipher,
                mediaPktSeq = dgram.mediaPktSeq,
                mediaFrameId = dgram.mediaFrameId,
                headerMeta = dgram.headerMeta,
                payload = dgram.payload,
            )
            val now = System.currentTimeMillis()
            ackStats = if (now - lastMediaAckSentMs >= 100L) {
                lastMediaAckSentMs = now
                mediaReassembler.takeAckStats()
            } else {
                null
            }
        }

        if (ackStats != null && (ackStats.receivedDatagramsDelta > 0L || ackStats.lostDatagramsDelta > 0L)) {
            (transport as? ReliableUdpChannel)?.sendMediaAck(
                highestCompletedFrameId = ackStats.highestCompletedFrameId,
                rxDelta = ackStats.receivedDatagramsDelta,
                lostDelta = ackStats.lostDatagramsDelta,
                fecRecoveredDelta = ackStats.fecRecoveredFramesDelta,
            )
        }

        if (assembled != null) {
            if (assembled.fecRecovered) {
                fecRecoveredRx.incrementAndGet()
            }
            if (isOpen) {
                onMessage(assembled.msgType, assembled.payload)
            }
        }
    }

    fun close() {
        retryJob?.cancel()
        retryJob = null
        (transport as? ReliableUdpChannel)?.setMediaDatagramCallback(null)
        synchronized(mediaReassemblerLock) {
            mediaReassembler.reset()
        }
        synchronized(queueLock) {
            queues.forEach { it.clear() }
            tierBytes.fill(0L)
            queuedBytes.set(0L)
        }
        transport.close()
    }

    private fun appendToRecvBuffer(chunk: ByteArray) {
        val unread = recvWritePos - recvReadPos
        if (recvReadPos > 0 && (recvBuf.size - recvWritePos < chunk.size || recvReadPos > recvBuf.size / 2)) {
            if (unread > 0) {
                System.arraycopy(recvBuf, recvReadPos, recvBuf, 0, unread)
            }
            recvReadPos = 0
            recvWritePos = unread
        }
        val required = recvWritePos + chunk.size
        if (required > recvBuf.size) {
            var newCap = maxOf(recvBuf.size * 2, required)
            val maxAllowed = ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE + ProtocolConstants.FRAME_HEADER_SIZE + 65536
            if (newCap > maxAllowed) newCap = maxOf(required, maxAllowed)
            val grown = ByteArray(newCap)
            if (unread > 0) {
                System.arraycopy(recvBuf, recvReadPos, grown, 0, unread)
            }
            recvBuf = grown
            recvReadPos = 0
            recvWritePos = unread
        }
        System.arraycopy(chunk, 0, recvBuf, recvWritePos, chunk.size)
        recvWritePos += chunk.size
    }

    private fun processIncomingBytes(
        chunk: ByteArray,
        onMessage: (MsgType, ByteArray) -> Unit,
        onError: (String) -> Unit,
    ) {
        bytesReceived.addAndGet(chunk.size.toLong())
        appendToRecvBuffer(chunk)

        while (recvWritePos - recvReadPos >= ProtocolConstants.FRAME_HEADER_SIZE) {
            val magic = readIntBE(recvBuf, recvReadPos)
            val rawType = readUShortBE(recvBuf, recvReadPos + 4)
            val bodyLen = readIntBE(recvBuf, recvReadPos + 6)

            if (magic != ProtocolConstants.FRAME_MAGIC || bodyLen < 0 || bodyLen > MAX_WIRE_FRAME_BODY_SIZE) {
                onError("协议帧头校验失败")
                close()
                return
            }

            val totalLen = ProtocolConstants.FRAME_HEADER_SIZE + bodyLen
            if (recvWritePos - recvReadPos < totalLen) {
                break
            }

            val bodyStart = recvReadPos + ProtocolConstants.FRAME_HEADER_SIZE
            val body = recvBuf.copyOfRange(bodyStart, bodyStart + bodyLen)
            recvReadPos += totalLen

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

        if (recvReadPos == recvWritePos) {
            recvReadPos = 0
            recvWritePos = 0
            // Shrink oversized buffer once drained to avoid holding multi-MB memory indefinitely
            if (recvBuf.size > 512 * 1024) {
                recvBuf = ByteArray(65536)
            }
        }
    }

    companion object {
        const val MAX_WIRE_FRAME_BODY_SIZE: Int = ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE + 64
        const val BULK_BACKPRESSURE_BYTES: Long = 64L * 1024L
        const val VIDEO_BACKPRESSURE_BYTES: Long = 384L * 1024L
        const val AUDIO_BACKPRESSURE_BYTES: Long = 512L * 1024L
        const val MAX_QUEUED_AUDIO_PACKETS: Int = 8

        private fun isMouseMove(type: MsgType, payload: ByteArray): Boolean =
            type == MsgType.MouseEvent && payload.isNotEmpty() && (payload[0].toInt() and 0xFF) == MouseAction.Move.code

        private fun isVideoKeyframePayload(payload: ByteArray): Boolean {
            // VideoFrameMsg header layout: frameId(8) + timestampMs(8) + codec(1) + w(2) + h(2) + mon(4) + isKeyFrame(1)
            return payload.size >= 26 && payload[25].toInt() != 0
        }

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

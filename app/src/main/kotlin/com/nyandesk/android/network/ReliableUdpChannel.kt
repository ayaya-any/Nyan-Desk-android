package com.nyandesk.android.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean

data class UdpEndpoint(
    val address: InetAddress,
    val port: Int,
)

/**
 * NAT-punched P2P reliable ordered byte stream over UDP, wire-compatible with
 * `Nyan-Desk/src/network/ReliableUdpChannel.cpp` (Selective-Repeat ARQ + SACK + NAT keepalive).
 */
class ReliableUdpChannel(
    private val socket: DatagramSocket = DatagramSocket(),
) : ByteTransport {
    companion object {
        const val MAGIC: Int = 0x4E55 // "NU"
        const val HEADER_SIZE: Int = 18
        const val MAX_CHUNK_SIZE: Int = 1160
        const val WINDOW_SIZE: Long = 64L

        const val PKT_PUNCH = 1
        const val PKT_PUNCH_ACK = 2
        const val PKT_DATA = 3
        const val PKT_ACK = 4
        const val PKT_KEEP_ALIVE = 5
        const val PKT_CLOSE = 6

        fun parseEndpoints(addrStrings: List<String>): List<UdpEndpoint> {
            val out = mutableListOf<UdpEndpoint>()
            val seen = HashSet<String>()
            for (raw in addrStrings) {
                val s = raw.trim()
                val colon = s.lastIndexOf(':')
                if (colon <= 0) continue
                val port = s.substring(colon + 1).toIntOrNull() ?: continue
                if (port !in 1..65535) continue
                val host = s.substring(0, colon)
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: continue
                val key = "${addr.hostAddress}:$port"
                if (seen.add(key)) {
                    out += UdpEndpoint(addr, port)
                }
            }
            return out
        }

        fun buildPacket(
            type: Int,
            seq: Long,
            ack: Long,
            sackMask: Long,
            payload: ByteArray = ByteArray(0),
        ): ByteArray {
            val pkt = ByteArray(HEADER_SIZE + payload.size)
            pkt[0] = ((MAGIC ushr 8) and 0xFF).toByte()
            pkt[1] = (MAGIC and 0xFF).toByte()
            pkt[2] = (type and 0xFF).toByte()
            pkt[3] = 0
            writeUInt32BE(pkt, 4, seq)
            writeUInt32BE(pkt, 8, ack)
            writeUInt32BE(pkt, 12, sackMask)
            pkt[16] = ((payload.size ushr 8) and 0xFF).toByte()
            pkt[17] = (payload.size and 0xFF).toByte()
            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, pkt, HEADER_SIZE, payload.size)
            }
            return pkt
        }

        private fun writeUInt32BE(dst: ByteArray, off: Int, v: Long) {
            dst[off] = ((v ushr 24) and 0xFFL).toByte()
            dst[off + 1] = ((v ushr 16) and 0xFFL).toByte()
            dst[off + 2] = ((v ushr 8) and 0xFFL).toByte()
            dst[off + 3] = (v and 0xFFL).toByte()
        }

        private fun readUInt16BE(src: ByteArray, off: Int): Int =
            ((src[off].toInt() and 0xFF) shl 8) or (src[off + 1].toInt() and 0xFF)

        private fun readUInt32BE(src: ByteArray, off: Int): Long =
            (((src[off].toLong() and 0xFFL) shl 24) or
                ((src[off + 1].toLong() and 0xFFL) shl 16) or
                ((src[off + 2].toLong() and 0xFFL) shl 8) or
                (src[off + 3].toLong() and 0xFFL))
    }

    private data class InFlightPacket(
        val seq: Long,
        val rawDatagram: ByteArray,
        var lastSentMs: Long,
        var retries: Int = 0,
    )

    private val stateLock = Any()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var established = false

    @Volatile
    private var remoteAddr: InetAddress? = null

    @Volatile
    private var remotePort: Int = 0

    private var tokenBytes = ByteArray(0)
    private var gotPeerPunch = false
    private var gotPeerAck = false

    private var nextSendSeq: Long = 1L
    private var sendUnackedBase: Long = 1L
    private var expectedRecvSeq: Long = 1L
    private var lastPeerActivityMs: Long = 0L

    private val sendPending = ArrayDeque<ByteArray>()
    private val inFlight = TreeMap<Long, InFlightPacket>()
    private val recvReorder = TreeMap<Long, ByteArray>()

    private val bufferedPreAttachData = ArrayDeque<ByteArray>()
    @Volatile
    private var dataCallback: ((ByteArray) -> Unit)? = null
    @Volatile
    private var closedCallback: (() -> Unit)? = null

    private var recvJob: Job? = null
    private var arqJob: Job? = null
    private var keepAliveJob: Job? = null

    override val transportKind: TransportKind = TransportKind.P2pUdp
    override val peerAddress: String get() = remoteAddr?.hostAddress ?: ""
    override val peerPort: Int get() = remotePort
    override val isOpen: Boolean get() = established && !closed.get()

    val localPort: Int get() = socket.localPort

    /**
     * Performs simultaneous UDP hole punching against [candidates].
     * Suspends until bidirectional punch succeeds or [timeoutMs] expires.
     */
    suspend fun punch(
        scope: CoroutineScope,
        sessionToken: String,
        candidates: List<UdpEndpoint>,
        timeoutMs: Int = 2800,
    ): Boolean {
        if (candidates.isEmpty()) return false
        tokenBytes = sessionToken.toByteArray(StandardCharsets.US_ASCII)
        socket.soTimeout = 100

        val punched = CompletableDeferred<Boolean>()
        startReceiveLoop(scope, punched)

        val punchSenderJob = scope.launch(Dispatchers.IO) {
            val punchPkt = buildPacket(PKT_PUNCH, 0, 0, 0, tokenBytes)
            while (isActive && !established && !closed.get()) {
                for (ep in candidates) {
                    sendRaw(punchPkt, ep.address, ep.port)
                }
                val peer = remoteAddr
                val port = remotePort
                if (gotPeerPunch && peer != null && port > 0) {
                    sendRaw(buildPacket(PKT_PUNCH_ACK, 0, 0, 0, tokenBytes), peer, port)
                }
                delay(60)
            }
        }

        val ok = try {
            withTimeout(timeoutMs.coerceAtLeast(600).toLong()) {
                punched.await()
            }
        } catch (_: Exception) {
            false
        } finally {
            punchSenderJob.cancel()
        }

        if (ok) {
            startArqAndKeepAlive(scope)
        } else {
            close()
        }
        return ok
    }

    override fun startReading(
        scope: CoroutineScope,
        onData: (ByteArray) -> Unit,
        onClosed: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val backlog = mutableListOf<ByteArray>()
        synchronized(stateLock) {
            dataCallback = onData
            closedCallback = onClosed
            while (bufferedPreAttachData.isNotEmpty()) {
                backlog += bufferedPreAttachData.removeFirst()
            }
        }
        for (chunk in backlog) {
            onData(chunk)
        }
        if (closed.get()) {
            onClosed()
        }
    }

    override fun write(bytes: ByteArray): Boolean {
        if (!isOpen || bytes.isEmpty()) return false
        synchronized(stateLock) {
            var offset = 0
            while (offset < bytes.size) {
                val len = minOf(MAX_CHUNK_SIZE, bytes.size - offset)
                sendPending.addLast(bytes.copyOfRange(offset, offset + len))
                offset += len
            }
            flushSendWindowLocked()
        }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val wasEstablished = established
        val addr = remoteAddr
        val port = remotePort
        established = false

        if (wasEstablished && addr != null && port > 0) {
            val bye = buildPacket(PKT_CLOSE, 0, expectedRecvSeq, 0)
            sendRaw(bye, addr, port)
            sendRaw(bye, addr, port)
        }

        arqJob?.cancel()
        keepAliveJob?.cancel()
        recvJob?.cancel()
        runCatching { socket.close() }

        synchronized(stateLock) {
            sendPending.clear()
            inFlight.clear()
            recvReorder.clear()
            bufferedPreAttachData.clear()
        }
        closedCallback?.invoke()
    }

    private fun startReceiveLoop(scope: CoroutineScope, punchSignal: CompletableDeferred<Boolean>) {
        recvJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            while (isActive && !closed.get()) {
                try {
                    packet.length = buf.size
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    if (!closed.get()) {
                        punchSignal.complete(false)
                        close()
                    }
                    break
                }

                val n = packet.length
                if (n < HEADER_SIZE) continue
                if (readUInt16BE(buf, 0) != MAGIC) continue

                val pktType = buf[2].toInt() and 0xFF
                val seq = readUInt32BE(buf, 4)
                val ack = readUInt32BE(buf, 8)
                val sack = readUInt32BE(buf, 12)
                val payloadLen = readUInt16BE(buf, 16)
                if (HEADER_SIZE + payloadLen > n) continue

                val payload = buf.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen)
                val sender = packet.address
                val senderPort = packet.port

                if (!established) {
                    if (pktType == PKT_PUNCH && payload.contentEquals(tokenBytes)) {
                        remoteAddr = sender
                        remotePort = senderPort
                        gotPeerPunch = true
                        val ackPkt = buildPacket(PKT_PUNCH_ACK, 0, 0, 0, tokenBytes)
                        sendRaw(ackPkt, sender, senderPort)
                        sendRaw(ackPkt, sender, senderPort)
                    } else if (pktType == PKT_PUNCH_ACK && payload.contentEquals(tokenBytes)) {
                        remoteAddr = sender
                        remotePort = senderPort
                        gotPeerAck = true
                        sendRaw(buildPacket(PKT_PUNCH_ACK, 0, 0, 0, tokenBytes), sender, senderPort)
                    }
                    if (gotPeerAck && !established) {
                        established = true
                        lastPeerActivityMs = System.currentTimeMillis()
                        punchSignal.complete(true)
                    }
                    continue
                }

                // Verify packet originates from punched peer
                if (sender.hostAddress != remoteAddr?.hostAddress || senderPort != remotePort) {
                    continue
                }
                lastPeerActivityMs = System.currentTimeMillis()

                when (pktType) {
                    PKT_PUNCH -> {
                        if (payload.contentEquals(tokenBytes)) {
                            sendRaw(buildPacket(PKT_PUNCH_ACK, 0, 0, 0, tokenBytes), sender, senderPort)
                        }
                    }

                    PKT_PUNCH_ACK -> Unit

                    PKT_DATA -> handleIncomingData(seq, ack, sack, payload)

                    PKT_ACK, PKT_KEEP_ALIVE -> synchronized(stateLock) {
                        handleAckInfoLocked(ack, sack)
                    }

                    PKT_CLOSE -> {
                        close()
                        return@launch
                    }
                }
            }
        }
    }

    private fun handleIncomingData(seq: Long, ack: Long, sack: Long, payload: ByteArray) {
        var readyBytes: ByteArray? = null
        var cb: ((ByteArray) -> Unit)? = null

        synchronized(stateLock) {
            handleAckInfoLocked(ack, sack)
            if (seq == expectedRecvSeq) {
                val out = ByteArrayOutputStream(payload.size * 2)
                out.write(payload)
                expectedRecvSeq++
                while (true) {
                    val next = recvReorder.remove(expectedRecvSeq) ?: break
                    out.write(next)
                    expectedRecvSeq++
                }
                sendAckLocked()
                val assembled = out.toByteArray()
                if (assembled.isNotEmpty()) {
                    cb = dataCallback
                    if (cb != null) {
                        readyBytes = assembled
                    } else {
                        bufferedPreAttachData.addLast(assembled)
                    }
                }
            } else if (seq > expectedRecvSeq && seq < expectedRecvSeq + 256) {
                recvReorder.putIfAbsent(seq, payload)
                sendAckLocked()
            } else {
                sendAckLocked()
            }
        }

        if (readyBytes != null && cb != null) {
            cb!!.invoke(readyBytes!!)
        }
    }

    private fun startArqAndKeepAlive(scope: CoroutineScope) {
        arqJob = scope.launch(Dispatchers.IO) {
            while (isActive && established && !closed.get()) {
                delay(12)
                val now = System.currentTimeMillis()
                synchronized(stateLock) {
                    var resent = 0
                    val addr = remoteAddr
                    val port = remotePort
                    if (addr != null && port > 0) {
                        for (pkt in inFlight.values) {
                            val rto = minOf(40L + pkt.retries * 35L, 300L)
                            if (now - pkt.lastSentMs >= rto) {
                                sendRaw(pkt.rawDatagram, addr, port)
                                pkt.lastSentMs = now
                                pkt.retries++
                                if (++resent >= 16) break
                            }
                        }
                    }
                    flushSendWindowLocked()
                }
            }
        }

        keepAliveJob = scope.launch(Dispatchers.IO) {
            while (isActive && established && !closed.get()) {
                delay(3000)
                val now = System.currentTimeMillis()
                if (lastPeerActivityMs > 0 && now - lastPeerActivityMs > 20_000L) {
                    close()
                    break
                }
                val addr = remoteAddr
                val port = remotePort
                if (addr != null && port > 0) {
                    val ka = synchronized(stateLock) {
                        buildPacket(PKT_KEEP_ALIVE, 0, expectedRecvSeq, computeSackMaskLocked())
                    }
                    sendRaw(ka, addr, port)
                }
            }
        }
    }

    private fun computeSackMaskLocked(): Long {
        var mask = 0L
        for (seq in recvReorder.keys) {
            if (seq > expectedRecvSeq && seq <= expectedRecvSeq + 32) {
                mask = mask or (1L shl (seq - expectedRecvSeq - 1).toInt())
            }
        }
        return mask
    }

    private fun sendAckLocked() {
        val addr = remoteAddr ?: return
        val port = remotePort
        if (port <= 0) return
        val pkt = buildPacket(PKT_ACK, 0, expectedRecvSeq, computeSackMaskLocked())
        sendRaw(pkt, addr, port)
    }

    private fun flushSendWindowLocked() {
        if (!established || closed.get()) return
        val addr = remoteAddr ?: return
        val port = remotePort
        if (port <= 0) return
        val now = System.currentTimeMillis()
        val sack = computeSackMaskLocked()

        while (sendPending.isNotEmpty() && (nextSendSeq - sendUnackedBase) < WINDOW_SIZE) {
            val chunk = sendPending.removeFirst()
            val seq = nextSendSeq++
            val dgram = buildPacket(PKT_DATA, seq, expectedRecvSeq, sack, chunk)
            sendRaw(dgram, addr, port)
            inFlight[seq] = InFlightPacket(seq, dgram, now)
        }
    }

    private fun handleAckInfoLocked(cumAck: Long, sackMask: Long) {
        if (cumAck > sendUnackedBase) {
            sendUnackedBase = cumAck
            val it = inFlight.entries.iterator()
            while (it.hasNext()) {
                if (it.next().key < cumAck) it.remove() else break
            }
        }
        if (sackMask != 0L) {
            for (bit in 0 until 32) {
                if ((sackMask and (1L shl bit)) != 0L) {
                    inFlight.remove(cumAck + 1L + bit)
                }
            }
        }
        flushSendWindowLocked()
    }

    private fun sendRaw(datagram: ByteArray, addr: InetAddress, port: Int) {
        if (closed.get() || port <= 0) return
        runCatching {
            socket.send(DatagramPacket(datagram, datagram.size, addr, port))
        }
    }
}

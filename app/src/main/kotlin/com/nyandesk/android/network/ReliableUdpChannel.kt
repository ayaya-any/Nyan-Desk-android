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
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

data class UdpEndpoint(
    val address: InetAddress,
    val port: Int,
)

/**
 * NAT-punched P2P reliable ordered byte stream over UDP, wire-compatible with
 * `Nyan-Desk/src/network/ReliableUdpChannel.cpp`.
 *
 * Protocol v2 upgrades:
 * - IPv6-first candidate priority (`[ipv6]:port` parsing + `2000::/3` global unicast sorting)
 * - RFC 6298 Jacobson/Karels EWMA RTT/RTO estimator
 * - AIMD dynamic congestion window (`cwnd` 16..192 packets, slow start + congestion avoidance)
 * - SACK fast-retransmit when >= 2 higher packets are selectively acknowledged
 */
class ReliableUdpChannel(
    private val socket: DatagramSocket = DatagramSocket(),
) : ByteTransport {
    companion object {
        const val MAGIC: Int = 0x4E55 // "NU"
        const val HEADER_SIZE: Int = 18
        const val MAX_CHUNK_SIZE: Int = 1160
        const val MIN_CWND: Double = 16.0
        const val INITIAL_CWND: Double = 32.0
        const val INITIAL_SSTHRESH: Double = 64.0
        const val MAX_CWND: Double = 192.0
        const val MIN_RTO_MS: Double = 45.0
        const val MAX_RTO_MS: Double = 600.0

        const val PKT_PUNCH = 1
        const val PKT_PUNCH_ACK = 2
        const val PKT_DATA = 3
        const val PKT_ACK = 4
        const val PKT_KEEP_ALIVE = 5
        const val PKT_CLOSE = 6

        fun formatEndpoint(ip: String, port: Int): String {
            val clean = ip.trim().substringBefore('%')
            return if (clean.contains(':') && !clean.startsWith('[')) {
                "[$clean]:$port"
            } else {
                "$clean:$port"
            }
        }

        private fun priorityBucket(addr: InetAddress): Int = when {
            LanDiscovery.isGlobalUnicastIpv6(addr) -> 0
            addr is Inet6Address -> 1
            else -> 2
        }

        /** Parses IPv4 `"a.b.c.d:port"` and bracketed IPv6 `"[2001:db8::1]:port"`, sorting Global IPv6 first. */
        fun parseEndpoints(addrStrings: List<String>): List<UdpEndpoint> {
            val out = mutableListOf<UdpEndpoint>()
            val seen = HashSet<String>()
            for (raw in addrStrings) {
                val s = raw.trim()
                if (s.isEmpty()) continue
                val host: String
                val portStr: String
                if (s.startsWith('[')) {
                    val close = s.indexOf(']')
                    if (close <= 1 || close + 2 >= s.length || s[close + 1] != ':') continue
                    host = s.substring(1, close)
                    portStr = s.substring(close + 2)
                } else {
                    val firstColon = s.indexOf(':')
                    val lastColon = s.lastIndexOf(':')
                    if (firstColon <= 0 || firstColon != lastColon) continue
                    host = s.substring(0, lastColon)
                    portStr = s.substring(lastColon + 1)
                }
                val port = portStr.toIntOrNull() ?: continue
                if (port !in 1..65535) continue
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: continue
                val key = "${addr.hostAddress?.substringBefore('%')}:$port"
                if (seen.add(key)) {
                    out += UdpEndpoint(addr, port)
                }
            }
            return out.sortedBy { priorityBucket(it.address) }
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
        val firstSentMs: Long,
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

    // RFC 6298 EWMA RTT/RTO & AIMD cwnd state
    private var srttMs: Double = 40.0
    private var rttvarMs: Double = 20.0
    private var rtoMs: Double = 120.0
    private var hasRttSample: Boolean = false
    private var cwnd: Double = INITIAL_CWND
    private var ssthresh: Double = INITIAL_SSTHRESH
    private var lastCongestionEpochMs: Long = 0L

    private val estimatedRttAtomic = AtomicInteger(0)
    private val cwndAtomic = AtomicInteger(INITIAL_CWND.toInt())
    private val pendingBytesAtomic = AtomicLong(0L)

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
    override val peerAddress: String get() = remoteAddr?.hostAddress?.substringBefore('%') ?: ""
    override val peerPort: Int get() = remotePort
    override val isOpen: Boolean get() = established && !closed.get()
    override val pendingBytesToWrite: Long get() = pendingBytesAtomic.get()

    val localPort: Int get() = socket.localPort
    val estimatedRttMs: Int get() = estimatedRttAtomic.get()
    val currentCwnd: Int get() = cwndAtomic.get()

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
            updatePendingBytesLocked()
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
            pendingBytesAtomic.set(0L)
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

                if (sender.hostAddress?.substringBefore('%') != remoteAddr?.hostAddress?.substringBefore('%') ||
                    senderPort != remotePort
                ) {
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

        val ready = readyBytes
        val callback = cb
        if (ready != null && callback != null) {
            callback.invoke(ready)
        }
    }

    private fun startArqAndKeepAlive(scope: CoroutineScope) {
        arqJob = scope.launch(Dispatchers.IO) {
            while (isActive && established && !closed.get()) {
                delay(12)
                val now = System.currentTimeMillis()
                synchronized(stateLock) {
                    var resent = 0
                    var hadTimeoutLoss = false
                    val addr = remoteAddr
                    val port = remotePort
                    if (addr != null && port > 0) {
                        for (pkt in inFlight.values) {
                            val backoff = 1.5.pow(minOf(pkt.retries, 4))
                            val rto = minOf((rtoMs * backoff).toLong(), 1200L)
                            if (now - pkt.lastSentMs >= rto) {
                                sendRaw(pkt.rawDatagram, addr, port)
                                pkt.lastSentMs = now
                                pkt.retries++
                                hadTimeoutLoss = true
                                if (++resent >= 16) break
                            }
                        }
                    }
                    if (hadTimeoutLoss) {
                        onCongestionEventLocked(now)
                    }
                    flushSendWindowLocked()
                    updatePendingBytesLocked()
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

    private fun updateRttSampleLocked(sampleMs: Long) {
        val rtt = sampleMs.toDouble().coerceIn(1.0, 2000.0)
        if (!hasRttSample) {
            srttMs = rtt
            rttvarMs = rtt * 0.5
            hasRttSample = true
        } else {
            rttvarMs = 0.75 * rttvarMs + 0.25 * abs(srttMs - rtt)
            srttMs = 0.875 * srttMs + 0.125 * rtt
        }
        rtoMs = (srttMs + maxOf(15.0, 4.0 * rttvarMs)).coerceIn(MIN_RTO_MS, MAX_RTO_MS)
        estimatedRttAtomic.set(srttMs.roundToInt())
    }

    private fun onCongestionEventLocked(nowMs: Long) {
        val minEpoch = maxOf(50L, srttMs.toLong())
        if (nowMs - lastCongestionEpochMs < minEpoch) return
        lastCongestionEpochMs = nowMs
        ssthresh = maxOf(MIN_CWND, cwnd * 0.5)
        cwnd = maxOf(MIN_CWND, cwnd * 0.7)
        cwndAtomic.set(cwnd.toInt())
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
        val effectiveCwnd = cwnd.toInt().coerceIn(MIN_CWND.toInt(), MAX_CWND.toInt())

        while (sendPending.isNotEmpty() &&
            inFlight.size < effectiveCwnd &&
            (nextSendSeq - sendUnackedBase) < 256L
        ) {
            val chunk = sendPending.removeFirst()
            val seq = nextSendSeq++
            val dgram = buildPacket(PKT_DATA, seq, expectedRecvSeq, sack, chunk)
            sendRaw(dgram, addr, port)
            inFlight[seq] = InFlightPacket(seq, dgram, firstSentMs = now, lastSentMs = now)
        }
    }

    private fun handleAckInfoLocked(cumAck: Long, sackMask: Long) {
        val now = System.currentTimeMillis()
        var newlyAcked = 0

        if (cumAck > sendUnackedBase) {
            sendUnackedBase = cumAck
            val it = inFlight.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key < cumAck) {
                    if (entry.value.retries == 0 && entry.value.firstSentMs > 0L) {
                        updateRttSampleLocked(now - entry.value.firstSentMs)
                    }
                    it.remove()
                    newlyAcked++
                } else {
                    break
                }
            }
        }

        if (sackMask != 0L) {
            for (bit in 0 until 32) {
                if ((sackMask and (1L shl bit)) != 0L) {
                    val removed = inFlight.remove(cumAck + 1L + bit)
                    if (removed != null) {
                        if (removed.retries == 0 && removed.firstSentMs > 0L) {
                            updateRttSampleLocked(now - removed.firstSentMs)
                        }
                        newlyAcked++
                    }
                }
            }

            // Fast retransmit when >= 2 packets beyond cumAck are selectively ACKed
            if (java.lang.Long.bitCount(sackMask and 0xFFFFFFFFL) >= 2) {
                val hole = inFlight[cumAck]
                val addr = remoteAddr
                val port = remotePort
                if (hole != null && addr != null && port > 0) {
                    val minGap = maxOf(15L, (srttMs * 0.5).toLong())
                    if (now - hole.lastSentMs >= minGap) {
                        sendRaw(hole.rawDatagram, addr, port)
                        hole.lastSentMs = now
                        hole.retries++
                        onCongestionEventLocked(now)
                    }
                }
            }
        }

        // AIMD cwnd growth
        if (newlyAcked > 0) {
            repeat(newlyAcked) {
                cwnd = if (cwnd < ssthresh) cwnd + 1.0 else cwnd + (1.0 / maxOf(1.0, cwnd))
            }
            cwnd = cwnd.coerceIn(MIN_CWND, MAX_CWND)
            cwndAtomic.set(cwnd.toInt())
        }

        flushSendWindowLocked()
        updatePendingBytesLocked()
    }

    private fun updatePendingBytesLocked() {
        var total = 0L
        for (c in sendPending) total += c.size
        for (p in inFlight.values) total += p.rawDatagram.size
        pendingBytesAtomic.set(total)
    }

    private fun sendRaw(datagram: ByteArray, addr: InetAddress, port: Int) {
        if (closed.get() || port <= 0) return
        runCatching {
            socket.send(DatagramPacket(datagram, datagram.size, addr, port))
        }
    }
}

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

data class IncomingMediaDatagram(
    val flags: Int,
    val mediaPktSeq: Long,
    val mediaFrameId: Long,
    val headerMeta: Long,
    val payload: ByteArray,
)

/**
 * NAT-punched P2P reliable ordered byte stream over UDP, wire-compatible with
 * `Nyan-Desk-Core/crates/nyan-transport/src/reliable_udp.rs`.
 *
 * Low-bandwidth & low-latency transport upgrades:
 * - IPv6-first candidate priority (`[ipv6]:port` parsing + `2000::/3` global unicast sorting)
 * - 512 KB UDP send/receive socket buffers
 * - Windowed 20s `minRttMs` + delay-aware congestion trimming before router bufferbloat occurs
 * - 4 ms token-bucket pacing (burst cap 4 packets) to prevent micro-burst packet drops on low-BW links
 * - Early Retransmit + Tail Loss Probe (PTO) + SACK fast-retransmit
 * - Delayed/coalesced ACK (every 2nd in-order packet or 8 ms; immediate on SACK gap)
 */
class ReliableUdpChannel(
    private val socket: DatagramSocket = DatagramSocket(),
) : ByteTransport {
    companion object {
        const val MAGIC: Int = 0x4E55 // "NU"
        const val HEADER_SIZE: Int = 18
        const val MAX_CHUNK_SIZE: Int = 1160
        const val MIN_CWND: Double = 4.0
        const val INITIAL_CWND: Double = 14.0
        const val INITIAL_SSTHRESH: Double = 48.0
        const val MAX_CWND: Double = 192.0
        const val MIN_RTO_MS: Double = 45.0
        const val MAX_RTO_MS: Double = 600.0
        const val DELAY_TRIM_THRESHOLD_MS: Double = 25.0
        const val MIN_RTT_WINDOW_MS: Long = 20_000L
        const val PACING_TICK_MS: Long = 4L
        const val PACING_MAX_BURST_PKTS: Double = 4.0
        const val DELAYED_ACK_MAX_MS: Long = 8L
        const val UDP_SOCKET_BUF_BYTES: Int = 512 * 1024

        const val PKT_PUNCH = 1
        const val PKT_PUNCH_ACK = 2
        const val PKT_DATA = 3
        const val PKT_ACK = 4
        const val PKT_KEEP_ALIVE = 5
        const val PKT_CLOSE = 6
        const val PKT_MEDIA_DATAGRAM = 7
        const val PKT_MEDIA_ACK = 8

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

    init {
        runCatching {
            socket.sendBufferSize = UDP_SOCKET_BUF_BYTES
            socket.receiveBufferSize = UDP_SOCKET_BUF_BYTES
        }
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

    // RFC 6298 EWMA RTT/RTO + windowed minRTT + delay-aware cwnd + token-bucket pacing
    private var srttMs: Double = 40.0
    private var rttvarMs: Double = 20.0
    private var rtoMs: Double = 120.0
    private var minRttMs: Double = 0.0
    private var minRttUpdatedMs: Long = 0L
    private var hasRttSample: Boolean = false
    private var cwnd: Double = INITIAL_CWND
    private var ssthresh: Double = INITIAL_SSTHRESH
    private var lastCongestionEpochMs: Long = 0L
    private var lastDelayTrimMs: Long = 0L

    // Pacing token bucket (in packet units)
    private var pacingTokens: Double = PACING_MAX_BURST_PKTS
    private var lastPacingRefillMs: Long = 0L

    // Delayed ACK state
    private var unackedInOrderCount: Int = 0
    private var firstUnackedDataMs: Long = 0L

    private val estimatedRttAtomic = AtomicInteger(0)
    private val minRttAtomic = AtomicInteger(0)
    private val cwndAtomic = AtomicInteger(INITIAL_CWND.toInt())
    private val estimatedBwBpsAtomic = AtomicLong(0L)
    private val pendingBytesAtomic = AtomicLong(0L)

    private val sendPending = ArrayDeque<ByteArray>()
    private val inFlight = TreeMap<Long, InFlightPacket>()
    private val recvReorder = TreeMap<Long, ByteArray>()

    private val bufferedPreAttachData = ArrayDeque<ByteArray>()
    @Volatile
    private var dataCallback: ((ByteArray) -> Unit)? = null
    @Volatile
    private var mediaDatagramCallback: ((IncomingMediaDatagram) -> Unit)? = null
    @Volatile
    private var closedCallback: (() -> Unit)? = null

    private val fecRecoveredFramesAtomic = AtomicLong(0L)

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
    val estimatedMinRttMs: Int get() = minRttAtomic.get()
    val currentCwnd: Int get() = cwndAtomic.get()
    val estimatedBandwidthBps: Long get() = estimatedBwBpsAtomic.get()
    val fecRecoveredFrames: Long get() = fecRecoveredFramesAtomic.get()

    fun setMediaDatagramCallback(callback: ((IncomingMediaDatagram) -> Unit)?) {
        mediaDatagramCallback = callback
    }

    /** Sends a zero-HoL `PKT_MEDIA_DATAGRAM` directly over the NAT-punched socket without ARQ blocking. */
    fun sendMediaDatagram(
        mediaPktSeq: Long,
        mediaFrameId: Long,
        headerMeta: Long,
        payload: ByteArray,
    ): Boolean {
        val addr = remoteAddr ?: return false
        val port = remotePort
        if (!isOpen || port <= 0) return false
        val pkt = buildPacket(PKT_MEDIA_DATAGRAM, mediaPktSeq, mediaFrameId, headerMeta, payload)
        sendRaw(pkt, addr, port)
        return true
    }

    /** Sends lightweight `PKT_MEDIA_ACK` reporting datagram reception, loss, and FEC recovery counts. */
    fun sendMediaAck(
        highestCompletedFrameId: Long,
        rxDelta: Long,
        lostDelta: Long,
        fecRecoveredDelta: Long,
    ) {
        val addr = remoteAddr ?: return
        val port = remotePort
        if (!isOpen || port <= 0) return
        val payload = ByteArray(4)
        writeUInt32BE(payload, 0, fecRecoveredDelta)
        val pkt = buildPacket(PKT_MEDIA_ACK, highestCompletedFrameId, rxDelta, lostDelta, payload)
        sendRaw(pkt, addr, port)
    }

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
            flushSendWindowLocked(System.currentTimeMillis())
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
                val pktFlags = buf[3].toInt() and 0xFF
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
                        val now = System.currentTimeMillis()
                        established = true
                        lastPeerActivityMs = now
                        lastPacingRefillMs = now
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

                    PKT_MEDIA_DATAGRAM -> {
                        mediaDatagramCallback?.invoke(
                            IncomingMediaDatagram(
                                flags = pktFlags,
                                mediaPktSeq = seq,
                                mediaFrameId = ack,
                                headerMeta = sack,
                                payload = payload,
                            ),
                        )
                    }

                    PKT_MEDIA_ACK -> {
                        if (payload.size >= 4) {
                            val fecDelta = readUInt32BE(payload, 0)
                            if (fecDelta > 0L) {
                                fecRecoveredFramesAtomic.addAndGet(fecDelta)
                            }
                        }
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
        val now = System.currentTimeMillis()

        synchronized(stateLock) {
            handleAckInfoLocked(ack, sack)
            if (seq == expectedRecvSeq) {
                val out = ByteArrayOutputStream(payload.size * 2)
                out.write(payload)
                expectedRecvSeq++
                var filledGap = false
                while (true) {
                    val next = recvReorder.remove(expectedRecvSeq) ?: break
                    out.write(next)
                    expectedRecvSeq++
                    filledGap = true
                }
                // Delayed/coalesced ACK: immediate if filling a gap or >= 2 in-order packets received
                unackedInOrderCount++
                if (firstUnackedDataMs == 0L) firstUnackedDataMs = now
                if (filledGap || recvReorder.isNotEmpty() || unackedInOrderCount >= 2) {
                    sendAckLocked()
                }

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
                // Immediate SACK on out-of-order arrival so sender fast-retransmits quickly
                sendAckLocked()
            } else {
                // Duplicate packet: ack immediately to heal lost ACK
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
                delay(PACING_TICK_MS)
                val now = System.currentTimeMillis()
                synchronized(stateLock) {
                    // Flush delayed ACK if >= DELAYED_ACK_MAX_MS elapsed
                    if (unackedInOrderCount > 0 && firstUnackedDataMs > 0L &&
                        now - firstUnackedDataMs >= DELAYED_ACK_MAX_MS
                    ) {
                        sendAckLocked()
                    }

                    var resent = 0
                    var hadTimeoutLoss = false
                    val addr = remoteAddr
                    val port = remotePort
                    if (addr != null && port > 0 && inFlight.isNotEmpty()) {
                        for (pkt in inFlight.values) {
                            val backoff = 1.5.pow(minOf(pkt.retries, 4))
                            val rto = minOf((rtoMs * backoff).toLong(), 1200L)
                            if (now - pkt.lastSentMs >= rto) {
                                sendRaw(pkt.rawDatagram, addr, port)
                                pkt.lastSentMs = now
                                pkt.retries++
                                hadTimeoutLoss = true
                                if (++resent >= 8) break
                            }
                        }

                        // Tail Loss Probe (PTO): when queue is empty and small tail inFlight stalls
                        if (resent == 0 && sendPending.isEmpty() && inFlight.size <= 3) {
                            val last = inFlight.lastEntry()?.value
                            val ptoMs = maxOf(25L, (srttMs * 2.0).toLong()).coerceAtMost(250L)
                            if (last != null && last.retries == 0 && now - last.lastSentMs >= ptoMs) {
                                sendRaw(last.rawDatagram, addr, port)
                                last.lastSentMs = now
                                last.retries++
                            }
                        }
                    }
                    if (hadTimeoutLoss) {
                        onCongestionEventLocked(now)
                    }
                    flushSendWindowLocked(now)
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

    private fun updateRttSampleLocked(sampleMs: Long, nowMs: Long) {
        val rtt = sampleMs.toDouble().coerceIn(1.0, 2000.0)
        if (!hasRttSample) {
            srttMs = rtt
            rttvarMs = rtt * 0.5
            minRttMs = rtt
            minRttUpdatedMs = nowMs
            hasRttSample = true
        } else {
            rttvarMs = 0.75 * rttvarMs + 0.25 * abs(srttMs - rtt)
            srttMs = 0.875 * srttMs + 0.125 * rtt
            if (rtt <= minRttMs || nowMs - minRttUpdatedMs >= MIN_RTT_WINDOW_MS) {
                minRttMs = rtt
                minRttUpdatedMs = nowMs
            }
        }
        rtoMs = (srttMs + maxOf(15.0, 4.0 * rttvarMs)).coerceIn(MIN_RTO_MS, MAX_RTO_MS)
        estimatedRttAtomic.set(srttMs.roundToInt())
        minRttAtomic.set(minRttMs.roundToInt())

        // Delay-aware proactive congestion trimming before router queue overflows
        val queueingDelayMs = srttMs - minRttMs
        val trimInterval = maxOf(80L, srttMs.toLong())
        if (queueingDelayMs > DELAY_TRIM_THRESHOLD_MS &&
            cwnd > MIN_CWND &&
            nowMs - lastDelayTrimMs >= trimInterval
        ) {
            lastDelayTrimMs = nowMs
            cwnd = maxOf(MIN_CWND, cwnd * 0.85)
            ssthresh = maxOf(MIN_CWND, minOf(ssthresh, cwnd))
            cwndAtomic.set(cwnd.toInt())
        }

        // Update BWE telemetry: (cwnd * MSS * 8 bits) / srttSec
        val srttSec = maxOf(0.005, srttMs / 1000.0)
        val bwBps = ((cwnd * MAX_CHUNK_SIZE * 8.0) / srttSec).toLong()
        estimatedBwBpsAtomic.set(bwBps)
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
        unackedInOrderCount = 0
        firstUnackedDataMs = 0L
        val pkt = buildPacket(PKT_ACK, 0, expectedRecvSeq, computeSackMaskLocked())
        sendRaw(pkt, addr, port)
    }

    private fun refillPacingTokensLocked(nowMs: Long) {
        if (lastPacingRefillMs == 0L) {
            lastPacingRefillMs = nowMs
            pacingTokens = PACING_MAX_BURST_PKTS
            return
        }
        val elapsedMs = (nowMs - lastPacingRefillMs).coerceAtLeast(0L)
        if (elapsedMs == 0L) return
        lastPacingRefillMs = nowMs

        // Pace rate = 1.25 * cwnd / srtt (packets per ms), floor at 0.25 pkt/ms (~2.3 Mbps / 1 pkt per 4 ms)
        val effectiveRttMs = maxOf(8.0, srttMs)
        val pktsPerMs = maxOf(0.25, (cwnd * 1.25) / effectiveRttMs)
        pacingTokens = minOf(PACING_MAX_BURST_PKTS, pacingTokens + elapsedMs * pktsPerMs)
    }

    private fun flushSendWindowLocked(nowMs: Long) {
        if (!established || closed.get()) return
        val addr = remoteAddr ?: return
        val port = remotePort
        if (port <= 0) return

        refillPacingTokensLocked(nowMs)
        val sack = computeSackMaskLocked()
        val effectiveCwnd = cwnd.toInt().coerceIn(MIN_CWND.toInt(), MAX_CWND.toInt())

        while (sendPending.isNotEmpty() &&
            inFlight.size < effectiveCwnd &&
            (nextSendSeq - sendUnackedBase) < 256L &&
            pacingTokens >= 1.0
        ) {
            val chunk = sendPending.removeFirst()
            val seq = nextSendSeq++
            val dgram = buildPacket(PKT_DATA, seq, expectedRecvSeq, sack, chunk)
            sendRaw(dgram, addr, port)
            inFlight[seq] = InFlightPacket(seq, dgram, firstSentMs = nowMs, lastSentMs = nowMs)
            pacingTokens -= 1.0
            // Piggybacked ACK satisfies pending delayed ACK
            unackedInOrderCount = 0
            firstUnackedDataMs = 0L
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
                        updateRttSampleLocked(now - entry.value.firstSentMs, now)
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
                            updateRttSampleLocked(now - removed.firstSentMs, now)
                        }
                        newlyAcked++
                    }
                }
            }

            // Fast retransmit (2+ SACKed) OR Early Retransmit (small flight <= 3 with >= 1 SACKed)
            val sackedCount = java.lang.Long.bitCount(sackMask and 0xFFFFFFFFL)
            val triggerFastRetx = sackedCount >= 2 || (inFlight.size <= 3 && sackedCount >= 1)
            if (triggerFastRetx) {
                val hole = inFlight[cumAck]
                val addr = remoteAddr
                val port = remotePort
                if (hole != null && addr != null && port > 0) {
                    val minGap = maxOf(12L, (srttMs * 0.45).toLong())
                    if (now - hole.lastSentMs >= minGap) {
                        sendRaw(hole.rawDatagram, addr, port)
                        hole.lastSentMs = now
                        hole.retries++
                        onCongestionEventLocked(now)
                    }
                }
            }
        }

        // AIMD cwnd growth (suppressed if queueing delay is already elevated)
        if (newlyAcked > 0) {
            val queueingElevated = hasRttSample && (srttMs - minRttMs) > (DELAY_TRIM_THRESHOLD_MS * 0.7)
            if (!queueingElevated) {
                repeat(newlyAcked) {
                    cwnd = if (cwnd < ssthresh) cwnd + 1.0 else cwnd + (1.0 / maxOf(1.0, cwnd))
                }
                cwnd = cwnd.coerceIn(MIN_CWND, MAX_CWND)
                cwndAtomic.set(cwnd.toInt())
            }
        }

        flushSendWindowLocked(now)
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

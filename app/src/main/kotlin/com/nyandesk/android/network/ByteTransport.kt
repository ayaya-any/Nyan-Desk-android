package com.nyandesk.android.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

enum class TransportKind(val label: String) {
    DirectTcp("直连 TCP"),
    RelayTcp("中继转发"),
    P2pUdp("P2P 打洞"),
    P2pTcp("P2P TCP"),
}

interface ByteTransport {
    val transportKind: TransportKind
    val peerAddress: String
    val peerPort: Int
    val isOpen: Boolean
    val pendingBytesToWrite: Long get() = 0L

    fun write(bytes: ByteArray): Boolean
    fun startReading(
        scope: CoroutineScope,
        onData: (ByteArray) -> Unit,
        onClosed: () -> Unit,
        onError: (String) -> Unit,
    )

    fun close()
}

class TcpByteTransport(
    private val socket: Socket,
    override val transportKind: TransportKind,
) : ByteTransport {
    private val outputLock = Any()
    private val closed = AtomicBoolean(false)
    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()
    private var readJob: Job? = null

    init {
        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = 0
            socket.receiveBufferSize = 1024 * 1024
            socket.sendBufferSize = 1024 * 1024
        }
    }

    override val peerAddress: String
        get() = socket.inetAddress?.hostAddress ?: ""

    override val peerPort: Int
        get() = socket.port

    override val isOpen: Boolean
        get() = !closed.get() && socket.isConnected && !socket.isClosed

    override fun write(bytes: ByteArray): Boolean {
        if (!isOpen) return false
        return try {
            synchronized(outputLock) {
                output.write(bytes)
                output.flush()
            }
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    override fun startReading(
        scope: CoroutineScope,
        onData: (ByteArray) -> Unit,
        onClosed: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (readJob != null) return
        readJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(65536)
            try {
                while (isActive && !closed.get()) {
                    val n = input.read(buf)
                    if (n < 0) {
                        break
                    }
                    if (n > 0) {
                        onData(buf.copyOf(n))
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    onError(e.message ?: "TCP 连接中断")
                }
            } finally {
                val firstClose = closed.compareAndSet(false, true)
                runCatching { socket.close() }
                if (firstClose) {
                    onClosed()
                }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            readJob?.cancel()
            runCatching { socket.shutdownInput() }
            runCatching { socket.shutdownOutput() }
            runCatching { socket.close() }
        }
    }

    companion object {
        fun connect(host: String, port: Int, timeoutMs: Int = 8000): TcpByteTransport {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            runCatching {
                socket.receiveBufferSize = 1024 * 1024
                socket.sendBufferSize = 1024 * 1024
            }
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            return TcpByteTransport(socket, TransportKind.DirectTcp)
        }
    }
}

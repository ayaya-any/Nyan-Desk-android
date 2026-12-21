package com.nyandesk.android.network

import com.nyandesk.android.core.NatType
import com.nyandesk.android.core.NyanCrypto
import com.nyandesk.android.core.PunchStrategy
import com.nyandesk.android.core.ServiceSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.abs

data class AccountLoginResult(
    val sessionToken: String,
    val username: String,
    val displayName: String,
)

data class AccountPeerInfo(
    val deviceId: String,
    val hostName: String,
    val hostEnabled: Boolean,
    val natType: NatType,
    val observedIp: String,
    val tcpListenPort: Int,
    val connectedAtMs: Long,
)

sealed class HotUpgradeTransport {
    abstract val epoch: Int
    abstract val sessionToken: String
    abstract val label: String

    data class P2pUdp(
        val channel: ReliableUdpChannel,
        override val epoch: Int,
        override val sessionToken: String,
        override val label: String,
    ) : HotUpgradeTransport()

    data class P2pTcp(
        val socket: Socket,
        override val epoch: Int,
        override val sessionToken: String,
        override val label: String,
    ) : HotUpgradeTransport()
}

data class NatClassification(
    val natType: NatType,
    val portDelta: Int?,
    val portRandom: Boolean,
)

data class RendezvousConnectOutcome(
    val transport: ByteTransport,
    val sameAccountAuthToken: String = "",
    val upgradeChannel: Channel<HotUpgradeTransport>? = null,
    val customTransportLabel: String? = null,
)

data class RendezvousStatus(
    val enabled: Boolean = false,
    val registered: Boolean = false,
    val tlsEnabled: Boolean = false,
    val peerTlsFingerprint: String = "",
    val statusText: String = "未启用中继服务",
    val natType: NatType = NatType.Unknown,
    val observedIp: String = "",
    val publicUdpAddr: String = "",
    val accountLoggedIn: Boolean = false,
    val accountUsername: String = "",
    val accountDisplayName: String = "",
)

/**
 * Controller-only Rendezvous / Signaling + Dual-port UDP STUN + IPv6-first P2P/Relay connector
 * for `Nyan-Desk-Service` (v1.2.0+).
 *
 * Supports optional TLS 1.3 signaling with optional SHA-256 certificate fingerprint pinning,
 * global IPv6 candidate advertisement, and automatic TCP Relay fallback.
 */
class RendezvousClient(
    private val scope: CoroutineScope,
    private val deviceIdProvider: () -> String,
    private val clientNameProvider: () -> String,
    private val onAccountSessionInvalidated: (String) -> Unit = {},
) {
    private val _status = MutableStateFlow(RendezvousStatus())
    val status: StateFlow<RendezvousStatus> = _status.asStateFlow()

    private val _accountPeers = MutableStateFlow<List<AccountPeerInfo>>(emptyList())
    val accountPeers: StateFlow<List<AccountPeerInfo>> = _accountPeers.asStateFlow()

    @Volatile
    private var settings = ServiceSettings()

    @Volatile
    private var running = false

    private var connectionLoopJob: Job? = null
    private var heartbeatJob: Job? = null
    private var stunRecvJob: Job? = null
    private var stunProbeJob: Job? = null

    private val sendLock = Any()
    @Volatile
    private var signalSocket: Socket? = null
    @Volatile
    private var signalOut: DataOutputStream? = null

    private val warmUdpLock = Any()
    @Volatile
    private var warmUdp: DatagramSocket? = null
    private val nextTxId = AtomicLong(1L)
    @Volatile
    private var txPrimary = 0L
    @Volatile
    private var txSecondary = 0L
    @Volatile
    private var txTertiary = 0L
    @Volatile
    private var txAlt = 0L
    @Volatile
    private var primarySentMs = 0L
    @Volatile
    private var primaryMapped = ""
    @Volatile
    private var secondaryMapped = ""
    @Volatile
    private var tertiaryMapped = ""
    @Volatile
    private var primaryObs: Pair<String, Int>? = null
    @Volatile
    private var secondaryObs: Pair<String, Int>? = null
    @Volatile
    private var tertiaryObs: Pair<String, Int>? = null
    @Volatile
    private var altObs: Pair<String, Int>? = null
    @Volatile
    private var publicUdpAddr = ""
    @Volatile
    private var lastReportedWarmPort: Int = 0
    @Volatile
    private var lastReportedPublicUdpAddr: String = ""
    @Volatile
    private var peerTlsFingerprint = ""
    @Volatile
    private var natType = NatType.Unknown
    @Volatile
    private var natPortDelta: Int? = null
    @Volatile
    private var natPortRandom: Boolean = false
    @Volatile
    private var stunRttMs: Int = 0
    @Volatile
    private var observedIpStr: String = ""
    @Volatile
    private var observedTcpPort: Int = 0
    @Volatile
    private var resolvedServerAddr: InetAddress? = null
    @Volatile
    private var effectiveRelayPort: Int = 19530
    @Volatile
    private var effectiveStunPrimary: Int = 19528
    @Volatile
    private var effectiveStunSecondary: Int = 19529
    @Volatile
    private var effectiveStunTertiary: Int = 0
    @Volatile
    private var stunAltIp: String = ""
    private val activeTrickleChannels = ConcurrentHashMap<String, Channel<TrickleUdpUpdate>>()

    private data class PendingConnectAttempt(
        val targetDeviceId: String,
        val onStatus: (String) -> Unit,
        val result: CompletableDeferred<Result<RendezvousConnectOutcome>> = CompletableDeferred(),
        @Volatile var activePunchToken: String = "",
        @Volatile var activePunchChannel: ReliableUdpChannel? = null,
        @Volatile var activePunchJob: Job? = null,
        @Volatile var sameAccountAuthToken: String = "",
    )

    private fun normDeviceId(raw: String): String = raw.filter { it.isLetterOrDigit() }

    private val attemptLock = Any()
    @Volatile
    private var currentAttempt: PendingConnectAttempt? = null

    private val loginLock = Any()
    @Volatile
    private var pendingLogin: CompletableDeferred<Result<AccountLoginResult>>? = null

    fun configureAndStart(newSettings: ServiceSettings) {
        stop()
        settings = newSettings
        effectiveRelayPort = newSettings.relayPort
        effectiveStunPrimary = newSettings.stunPrimaryPort
        effectiveStunSecondary = newSettings.stunSecondaryPort

        if (!newSettings.enabled || newSettings.serverHost.isBlank()) {
            _status.value = RendezvousStatus(
                enabled = newSettings.enabled,
                registered = false,
                tlsEnabled = newSettings.useTls,
                statusText = if (newSettings.enabled) "未配置中继服务器地址" else "未启用中继服务",
            )
            return
        }

        if (!newSettings.hasAccountSession) {
            _status.value = RendezvousStatus(
                enabled = true,
                registered = false,
                tlsEnabled = newSettings.useTls,
                statusText = "请登录普通成员账号以连接中继服务",
            )
            return
        }

        running = true
        _status.value = RendezvousStatus(
            enabled = true,
            registered = false,
            tlsEnabled = newSettings.useTls,
            statusText = "正在${if (newSettings.useTls) " TLS " else ""}连接服务 ${newSettings.serverHost}:${newSettings.signalPort} ...",
        )
        connectionLoopJob = scope.launch(Dispatchers.IO) {
            runConnectionLoop()
        }
    }

    fun stop() {
        running = false
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        stunRecvJob?.cancel()
        stunRecvJob = null
        stunProbeJob?.cancel()
        stunProbeJob = null

        runCatching { signalSocket?.close() }
        signalSocket = null
        signalOut = null

        synchronized(warmUdpLock) {
            runCatching { warmUdp?.close() }
            warmUdp = null
        }

        synchronized(attemptLock) {
            currentAttempt?.activePunchChannel?.close()
            currentAttempt?.result?.complete(Result.failure(IllegalStateException("中继服务已停止")))
            currentAttempt = null
        }

        synchronized(loginLock) {
            pendingLogin?.complete(Result.failure(IllegalStateException("中继服务已停止")))
            pendingLogin = null
        }

        natType = NatType.Unknown
        natPortDelta = null
        natPortRandom = false
        stunRttMs = 0
        observedIpStr = ""
        observedTcpPort = 0
        publicUdpAddr = ""
        primaryMapped = ""
        secondaryMapped = ""
        tertiaryMapped = ""
        primaryObs = null
        secondaryObs = null
        tertiaryObs = null
        effectiveStunTertiary = 0
        stunAltIp = ""
        activeTrickleChannels.values.forEach { it.close() }
        activeTrickleChannels.clear()
        peerTlsFingerprint = ""
        resolvedServerAddr = null

        _accountPeers.value = emptyList()
        _status.value = RendezvousStatus(
            enabled = settings.enabled,
            registered = false,
            tlsEnabled = settings.useTls,
            statusText = "未连接中继服务",
        )
    }

    fun isSameAccountPeer(deviceId: String): Boolean {
        val norm = deviceId.filter { it.isLetterOrDigit() }
        if (norm.isEmpty()) return false
        return _accountPeers.value.any { it.deviceId == norm }
    }

    fun requestAccountPeers() {
        if (!_status.value.registered) return
        scope.launch(Dispatchers.IO) {
            sendSignalJson(JSONObject().put("type", "list_account_peers"))
        }
    }

    private fun parseAccountPeers(arr: JSONArray?): List<AccountPeerInfo> {
        if (arr == null) return emptyList()
        val list = ArrayList<AccountPeerInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val devId = item.optString("device_id", "")
            if (devId.isBlank()) continue
            list += AccountPeerInfo(
                deviceId = devId,
                hostName = item.optString("host_name", devId),
                hostEnabled = item.optBoolean("host_enabled", false),
                natType = NatType.fromWire(item.optString("nat_type", "unknown")),
                observedIp = item.optString("observed_ip", ""),
                tcpListenPort = item.optInt("tcp_listen_port", 0),
                connectedAtMs = item.optLong("connected_at_ms", 0L),
            )
        }
        return list
    }

    suspend fun loginAccount(username: String, password: String): Result<AccountLoginResult> {
        val cfg = settings
        if (!cfg.isRelayConfigured) {
            return Result.failure(IllegalStateException("请先配置并启用中继服务器"))
        }
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            return Result.failure(IllegalArgumentException("请输入用户名和密码"))
        }

        val reqObj = JSONObject().apply {
            put("type", "account_login")
            put("username", cleanUser)
            put("password", password)
        }

        val hasLiveSocket = signalSocket?.let { !it.isClosed && it.isConnected } == true && signalOut != null
        val outcome = if (hasLiveSocket) {
            val deferred = CompletableDeferred<Result<AccountLoginResult>>()
            synchronized(loginLock) {
                pendingLogin?.complete(Result.failure(IllegalStateException("已发起新的登录请求")))
                pendingLogin = deferred
            }
            withContext(Dispatchers.IO) {
                sendSignalJson(reqObj)
            }
            try {
                withTimeout(10_000L) { deferred.await() }
            } catch (e: Exception) {
                synchronized(loginLock) {
                    if (pendingLogin === deferred) pendingLogin = null
                }
                Result.failure(IllegalStateException("登录超时，请检查中继服务器连接", e))
            }
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val sock = openSignalingSocket(cfg)
                    sock.use { s ->
                        s.soTimeout = 10_000
                        val out = DataOutputStream(s.getOutputStream())
                        val input = DataInputStream(s.getInputStream())
                        val body = reqObj.toString().toByteArray(StandardCharsets.UTF_8)
                        out.writeInt(body.size)
                        out.write(body)
                        out.flush()

                        val len = input.readInt()
                        if (len <= 0 || len > 512 * 1024) {
                            throw IllegalStateException("服务端响应异常")
                        }
                        val respBytes = ByteArray(len)
                        input.readFully(respBytes)
                        val resp = JSONObject(String(respBytes, StandardCharsets.UTF_8))
                        if (resp.optBoolean("ok", false)) {
                            AccountLoginResult(
                                sessionToken = resp.optString("session_token", ""),
                                username = resp.optString("username", cleanUser),
                                displayName = resp.optString("display_name", cleanUser),
                            )
                        } else {
                            throw IllegalStateException(resp.optString("error", "账号登录失败"))
                        }
                    }
                }
            }
        }

        outcome.onSuccess { res ->
            val updated = settings.copy(
                accountToken = res.sessionToken,
                accountUsername = res.username,
                accountDisplayName = res.displayName,
            )
            settings = updated
            _status.value = _status.value.copy(
                accountLoggedIn = true,
                accountUsername = res.username,
                accountDisplayName = res.displayName,
            )
            if (signalSocket?.let { !it.isClosed && it.isConnected } == true && signalOut != null) {
                withContext(Dispatchers.IO) {
                    sendRegister(updated)
                }
            } else {
                configureAndStart(updated)
            }
        }
        return outcome
    }

    suspend fun logoutAccount() {
        val prevTok = settings.accountToken
        val cleared = settings.copy(
            accountToken = "",
            accountUsername = "",
            accountDisplayName = "",
        )
        withContext(Dispatchers.IO) {
            if (signalSocket?.let { !it.isClosed && it.isConnected } == true && signalOut != null) {
                val req = JSONObject().apply {
                    put("type", "account_logout")
                    if (prevTok.isNotBlank()) put("account_token", prevTok)
                }
                sendSignalJson(req)
            }
        }
        settings = cleared
        stop()
        _status.value = RendezvousStatus(
            enabled = cleared.enabled,
            registered = false,
            tlsEnabled = cleared.useTls,
            statusText = "已退出账号，请登录普通成员账号以连接中继服务",
        )
    }

    suspend fun connectToDevice(
        targetDeviceId: String,
        preferP2p: Boolean,
        onStatus: (String) -> Unit,
    ): RendezvousConnectOutcome {
        val normTarget = targetDeviceId.filter { it.isDigit() }
        require(normTarget.length == 9) { "请输入正确的 9 位设备码" }
        check(_status.value.registered) { "中继/打洞服务尚未在线，请先在「设置」中配置并启用 Nyan-Desk-Service" }

        val attempt = PendingConnectAttempt(normTarget, onStatus)
        synchronized(attemptLock) {
            currentAttempt?.activePunchJob?.cancel()
            currentAttempt?.activePunchChannel?.close()
            currentAttempt?.result?.complete(Result.failure(IllegalStateException("已有新的连接请求")))
            currentAttempt = attempt
        }

        withContext(Dispatchers.IO) {
            ensureWarmUdpSocket()
            if (publicUdpAddr.isEmpty()) {
                probeStun()
                var waited = 0
                while (waited < 220 && publicUdpAddr.isEmpty() && running) {
                    delay(20)
                    waited += 20
                }
            }
            val localIps = JSONArray()
            for (ip in LanDiscovery.localIpAddresses()) localIps.put(ip)
            val udpPort = synchronized(warmUdpLock) { warmUdp?.localPort ?: 0 }

            val req = JSONObject().apply {
                put("type", "connect_request")
                put("target_device_id", normTarget)
                put("client_name", clientNameProvider())
                put("local_ips", localIps)
                put("udp_local_port", udpPort)
                if (publicUdpAddr.isNotEmpty()) put("public_udp_addr", publicUdpAddr)
                put("nat_type", natType.wire)
                put("prefer_p2p", preferP2p)
            }
            onStatus("正在向服务器查找设备 $normTarget ...")
            sendSignalJson(req)
        }

        val outcome = try {
            withTimeout(25_000L) {
                attempt.result.await()
            }
        } catch (e: Exception) {
            synchronized(attemptLock) {
                if (currentAttempt === attempt) {
                    currentAttempt = null
                }
            }
            attempt.activePunchJob?.cancel()
            attempt.activePunchChannel?.close()
            throw IllegalStateException("连接远端设备超时，请检查目标是否在线", e)
        }

        return outcome.getOrThrow()
    }

    private fun openSignalingSocket(cfg: ServiceSettings): Socket {
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.keepAlive = true
        raw.connect(InetSocketAddress(cfg.serverHost, cfg.signalPort), 6000)

        if (!cfg.useTls) {
            peerTlsFingerprint = ""
            return raw
        }

        val expectedPin = NyanCrypto.normalizeFingerprint(cfg.certFingerprint)
        var observedFp = ""
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("服务端未提供 TLS 证书")
                observedFp = NyanCrypto.formatSha256Fingerprint(leaf.encoded)
                if (expectedPin.isNotEmpty() && !observedFp.equals(expectedPin, ignoreCase = true)) {
                    throw CertificateException("TLS 证书 SHA-256 指纹不匹配（已拒绝连接）")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslCtx = SSLContext.getInstance("TLS")
        sslCtx.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        val sslSocket = sslCtx.socketFactory.createSocket(raw, cfg.serverHost, cfg.signalPort, true) as SSLSocket
        sslSocket.enabledProtocols = sslSocket.supportedProtocols.filter {
            it == "TLSv1.3" || it == "TLSv1.2"
        }.toTypedArray().ifEmpty { sslSocket.enabledProtocols }
        sslSocket.soTimeout = 6000
        sslSocket.startHandshake()
        sslSocket.soTimeout = 0

        if (observedFp.isEmpty()) {
            val leaf = sslSocket.session.peerCertificates.firstOrNull() as? X509Certificate
            if (leaf != null) {
                observedFp = NyanCrypto.formatSha256Fingerprint(leaf.encoded)
            }
        }
        if (expectedPin.isNotEmpty() && !observedFp.equals(expectedPin, ignoreCase = true)) {
            runCatching { sslSocket.close() }
            throw CertificateException("TLS 证书 SHA-256 指纹校验失败")
        }
        peerTlsFingerprint = observedFp
        return sslSocket
    }

    private suspend fun runConnectionLoop() {
        while (running && scope.isActive) {
            val cfg = settings
            try {
                ensureWarmUdpSocket()
                _status.value = _status.value.copy(
                    enabled = true,
                    registered = false,
                    tlsEnabled = cfg.useTls,
                    statusText = "正在${if (cfg.useTls) " TLS " else ""}连接 ${cfg.serverHost}:${cfg.signalPort} ...",
                )

                val sock = openSignalingSocket(cfg)
                resolvedServerAddr = sock.inetAddress
                signalSocket = sock
                signalOut = DataOutputStream(sock.getOutputStream())
                val input = DataInputStream(sock.getInputStream())

                probeStun()
                var stunWaitMs = 0
                while (stunWaitMs < 220 && publicUdpAddr.isEmpty() && running) {
                    delay(20)
                    stunWaitMs += 20
                }
                sendRegister(cfg)

                while (running && scope.isActive && !sock.isClosed) {
                    val len = input.readInt()
                    if (len <= 0 || len > 512 * 1024) break
                    val body = ByteArray(len)
                    input.readFully(body)
                    val json = JSONObject(String(body, StandardCharsets.UTF_8))
                    handleServerSignal(json)
                }
            } catch (e: Exception) {
                if (running) {
                    _status.value = _status.value.copy(
                        enabled = true,
                        registered = false,
                        tlsEnabled = cfg.useTls,
                        statusText = "服务离线: ${e.message ?: "连接失败"}",
                    )
                }
            } finally {
                heartbeatJob?.cancel()
                heartbeatJob = null
                _accountPeers.value = emptyList()
                val droppedAttempt = synchronized(attemptLock) {
                    val a = currentAttempt
                    currentAttempt = null
                    a
                }
                droppedAttempt?.activePunchJob?.cancel()
                droppedAttempt?.activePunchChannel?.close()
                droppedAttempt?.result?.complete(Result.failure(IllegalStateException("信令连接已断开")))
                val droppedLogin = synchronized(loginLock) {
                    val l = pendingLogin
                    pendingLogin = null
                    l
                }
                droppedLogin?.complete(Result.failure(IllegalStateException("信令连接已断开")))
                runCatching { signalSocket?.close() }
                signalSocket = null
                signalOut = null
            }

            if (running) {
                delay(5000)
            }
        }
    }

    private fun sendRegister(cfg: ServiceSettings) {
        val localIps = JSONArray()
        for (ip in LanDiscovery.localIpAddresses()) localIps.put(ip)
        val udpPort = synchronized(warmUdpLock) { warmUdp?.localPort ?: 0 }

        val obj = JSONObject().apply {
            put("type", "register")
            put("device_id", deviceIdProvider())
            put("host_name", clientNameProvider())
            put("host_enabled", false) // Android controller-only
            put("tcp_listen_port", 0)
            put("local_ips", localIps)
            put("udp_local_port", udpPort)
            if (publicUdpAddr.isNotEmpty()) put("public_udp_addr", publicUdpAddr)
            put("nat_type", natType.wire)
            if (cfg.accountToken.isNotBlank()) {
                put("account_token", cfg.accountToken)
            }
        }
        sendSignalJson(obj)
    }

    private fun sendHeartbeat() {
        if (!_status.value.registered) return
        val udpPort = synchronized(warmUdpLock) { warmUdp?.localPort ?: 0 }
        val hb = JSONObject().apply {
            put("type", "heartbeat")
            put("host_enabled", false)
            put("udp_local_port", udpPort)
            if (publicUdpAddr.isNotEmpty()) put("public_udp_addr", publicUdpAddr)
            put("nat_type", natType.wire)
        }
        sendSignalJson(hb)
    }

    private fun sendSignalJson(obj: JSONObject) {
        val body = obj.toString().toByteArray(StandardCharsets.UTF_8)
        synchronized(sendLock) {
            val out = signalOut ?: return
            runCatching {
                out.writeInt(body.size)
                out.write(body)
                out.flush()
            }
        }
    }

    private fun handleServerSignal(obj: JSONObject) {
        when (obj.optString("type")) {
            "account_login_ack" -> {
                val ok = obj.optBoolean("ok", false)
                val deferred = synchronized(loginLock) {
                    val d = pendingLogin
                    pendingLogin = null
                    d
                }
                if (ok) {
                    val res = AccountLoginResult(
                        sessionToken = obj.optString("session_token", ""),
                        username = obj.optString("username", ""),
                        displayName = obj.optString("display_name", obj.optString("username", "")),
                    )
                    deferred?.complete(Result.success(res))
                } else {
                    val err = obj.optString("error", "账号登录失败")
                    deferred?.complete(Result.failure(IllegalStateException(err)))
                }
            }

            "account_logout_ack" -> Unit

            "register_ack" -> {
                val ok = obj.optBoolean("ok", false)
                val accountInvalid = obj.optBoolean("account_invalid", false)
                if (ok) {
                    val observed = obj.optString("observed_ip", "")
                    observedIpStr = observed
                    obj.optInt("relay_port", 0).takeIf { it > 0 }?.let { effectiveRelayPort = it }
                    obj.optInt("stun_primary_port", 0).takeIf { it > 0 }?.let { effectiveStunPrimary = it }
                    obj.optInt("stun_secondary_port", 0).takeIf { it > 0 }?.let { effectiveStunSecondary = it }

                    val accUser = obj.optString("account_username", "")
                    val accDisplay = obj.optString("account_display_name", accUser)
                    _accountPeers.value = parseAccountPeers(obj.optJSONArray("account_peers"))
                    probeStun()
                    sendNatCapabilities()
                    val tlsTag = if (settings.useTls) " (TLS)" else ""
                    val userTag = if (accUser.isNotBlank()) " · @$accUser" else ""
                    _status.value = RendezvousStatus(
                        enabled = true,
                        registered = true,
                        tlsEnabled = settings.useTls,
                        peerTlsFingerprint = peerTlsFingerprint,
                        statusText = "已上线$tlsTag$userTag · ${formatNatStatusLabel()}",
                        natType = natType,
                        observedIp = observed,
                        publicUdpAddr = publicUdpAddr,
                        accountLoggedIn = accUser.isNotBlank(),
                        accountUsername = accUser,
                        accountDisplayName = accDisplay,
                    )

                    heartbeatJob?.cancel()
                    heartbeatJob = scope.launch(Dispatchers.IO) {
                        delay(450)
                        sendNatCapabilities()
                        sendHeartbeat()
                        while (isActive && running) {
                            delay(15_000)
                            probeStun()
                            sendHeartbeat()
                        }
                    }
                } else {
                    val err = obj.optString("error", "服务注册失败")
                    if (accountInvalid) {
                        running = false
                        settings = settings.copy(
                            accountToken = "",
                            accountUsername = "",
                            accountDisplayName = "",
                        )
                        _accountPeers.value = emptyList()
                        runCatching { signalSocket?.close() }
                        onAccountSessionInvalidated(err)
                    } else {
                        // Close signaling socket so runConnectionLoop retries after backoff instead of hanging
                        runCatching { signalSocket?.close() }
                    }
                    _status.value = _status.value.copy(
                        enabled = true,
                        registered = false,
                        statusText = err,
                        accountLoggedIn = if (accountInvalid) false else _status.value.accountLoggedIn,
                        accountUsername = if (accountInvalid) "" else _status.value.accountUsername,
                        accountDisplayName = if (accountInvalid) "" else _status.value.accountDisplayName,
                    )
                }
            }

            "account_peers_updated" -> {
                _accountPeers.value = parseAccountPeers(obj.optJSONArray("peers"))
            }

            "stun_endpoints" -> {
                val tPort = obj.optInt("stun_tertiary_port", 0)
                val alt = obj.optString("stun_alt_ip", "")
                val tcpPort = obj.optInt("observed_tcp_port", 0)
                val prevT = effectiveStunTertiary
                val prevAlt = stunAltIp
                val prevTcp = observedTcpPort
                if (tPort > 0) effectiveStunTertiary = tPort
                if (alt.isNotBlank()) stunAltIp = alt
                if (tcpPort > 0) observedTcpPort = tcpPort
                if ((tPort > 0 && tPort != prevT) || (alt.isNotBlank() && alt != prevAlt)) {
                    scope.launch(Dispatchers.IO) {
                        probeStun()
                        delay(450)
                        sendNatCapabilities()
                        sendHeartbeat()
                    }
                } else if (tcpPort > 0 && tcpPort != prevTcp) {
                    scope.launch(Dispatchers.IO) {
                        sendNatCapabilities()
                    }
                }
            }

            "peer_fresh_candidates" -> {
                val token = obj.optString("session_token", "")
                val ch = activeTrickleChannels[token] ?: return
                val localsArr = obj.optJSONArray("local_udp_addrs")
                val locals = buildList {
                    if (localsArr != null) {
                        for (i in 0 until localsArr.length()) {
                            localsArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                }
                val delta = if (obj.has("nat_port_delta") && !obj.isNull("nat_port_delta")) {
                    obj.optInt("nat_port_delta")
                } else {
                    null
                }
                ch.trySend(
                    TrickleUdpUpdate(
                        publicUdpAddr = obj.optString("public_udp_addr", ""),
                        publicUdpV6Addr = obj.optString("public_udp_v6_addr", ""),
                        portDelta = delta,
                        portRandom = obj.optBoolean("nat_port_random", false),
                        localUdpAddrs = locals,
                    ),
                )
            }

            "nat_punch_plan" -> {
                val role = obj.optString("role")
                if (role != "client") return
                val token = obj.optString("session_token")
                val strategy = PunchStrategy.fromWire(obj.optString("strategy", "direct"))
                val punchDelayMs = obj.optInt("punch_delay_ms", 0)
                val parallelRelayReady = obj.optBoolean("parallel_relay_ready", false)
                val relayPort = obj.optInt("relay_port", effectiveRelayPort).takeIf { it > 0 } ?: effectiveRelayPort
                val timeoutMs = obj.optInt("punch_timeout_ms", 8500).coerceIn(2000, 12_000)
                val peerNat = NatType.fromWire(obj.optString("peer_nat_type", "unknown"))
                val peerDelta = if (obj.has("peer_nat_port_delta") && !obj.isNull("peer_nat_port_delta")) {
                    obj.optInt("peer_nat_port_delta")
                } else {
                    null
                }
                val peerRandom = obj.optBoolean("peer_nat_port_random", false)
                val peerPub = obj.optString("peer_public_udp_addr", "")
                val peerPubV6 = obj.optString("peer_public_udp_v6_addr", "")
                val peerPubTcp = obj.optString("peer_public_tcp_addr", "")
                val sameAccount = obj.optBoolean("same_account", false)
                val authTok = if (sameAccount) obj.optString("account_auth_token", "") else ""

                val peerLocalUdp = buildList {
                    val arr = obj.optJSONArray("peer_local_udp_addrs")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                }
                val peerLocalTcp = buildList {
                    val arr = obj.optJSONArray("peer_local_tcp_addrs")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                }

                val peerId = normDeviceId(obj.optString("peer_device_id", ""))
                val attempt = currentAttempt ?: return
                if (peerId.isNotEmpty() && peerId != attempt.targetDeviceId) return
                attempt.activePunchToken = token
                attempt.sameAccountAuthToken = authTok
                val trickleCh = Channel<TrickleUdpUpdate>(capacity = Channel.UNLIMITED)
                activeTrickleChannels[token] = trickleCh

                val localNatSnap = natType
                val localRandomSnap = natPortRandom
                val sock = takeWarmUdpSocket()

                if (parallelRelayReady) {
                    // Phase 2: Instant Relay TCP (~150 ms) + Background P2P Hot-Upgrade!
                    val upgradeCh = Channel<HotUpgradeTransport>(capacity = 1)
                    attempt.onStatus(
                        if (sameAccount) {
                            "同账号秒连中继中，后台并行执行 ${strategy.label}..."
                        } else {
                            "正在秒连加密中继，后台并行执行 ${strategy.label}..."
                        },
                    )

                    scope.launch(Dispatchers.IO) {
                        try {
                            val won = executeNatPunchPlan(
                                sock = sock,
                                token = token,
                                strategy = strategy,
                                punchDelayMs = punchDelayMs,
                                localNatSnap = localNatSnap,
                                localRandomSnap = localRandomSnap,
                                peerNat = peerNat,
                                peerDelta = peerDelta,
                                peerRandom = peerRandom,
                                peerPub = peerPub,
                                peerPubV6 = peerPubV6,
                                peerPubTcp = peerPubTcp,
                                peerLocalUdp = peerLocalUdp,
                                peerLocalTcp = peerLocalTcp,
                                trickleCh = trickleCh,
                                timeoutMs = timeoutMs,
                            )
                            if (won != null) {
                                sendSignalJson(
                                    JSONObject().apply {
                                        put("type", "punch_result")
                                        put("session_token", token)
                                        put("succeeded", true)
                                    },
                                )
                                if (!upgradeCh.trySend(won).isSuccess) {
                                    when (won) {
                                        is HotUpgradeTransport.P2pUdp -> won.channel.close()
                                        is HotUpgradeTransport.P2pTcp -> runCatching { won.socket.close() }
                                    }
                                }
                            }
                        } finally {
                            activeTrickleChannels.remove(token)
                            trickleCh.close()
                            upgradeCh.close()
                        }
                    }

                    // Immediate Relay TCP dial
                    scope.launch(Dispatchers.IO) {
                        dialRelayAndComplete(
                            attempt = attempt,
                            token = token,
                            relayPort = relayPort,
                            upgradeChannel = upgradeCh,
                            customLabel = "加密中继 (后台穿透升级中...)",
                        )
                    }
                } else {
                    attempt.onStatus("正在执行 ${strategy.label}...")
                    attempt.activePunchJob = scope.launch(Dispatchers.IO) {
                        try {
                            val won = executeNatPunchPlan(
                                sock = sock,
                                token = token,
                                strategy = strategy,
                                punchDelayMs = punchDelayMs,
                                localNatSnap = localNatSnap,
                                localRandomSnap = localRandomSnap,
                                peerNat = peerNat,
                                peerDelta = peerDelta,
                                peerRandom = peerRandom,
                                peerPub = peerPub,
                                peerPubV6 = peerPubV6,
                                peerPubTcp = peerPubTcp,
                                peerLocalUdp = peerLocalUdp,
                                peerLocalTcp = peerLocalTcp,
                                trickleCh = trickleCh,
                                timeoutMs = timeoutMs,
                            )
                            if (won != null) {
                                val transport: ByteTransport = when (won) {
                                    is HotUpgradeTransport.P2pUdp -> won.channel
                                    is HotUpgradeTransport.P2pTcp -> TcpByteTransport(won.socket, TransportKind.P2pTcp)
                                }
                                val accepted = attempt.result.complete(
                                    Result.success(
                                        RendezvousConnectOutcome(
                                            transport = transport,
                                            sameAccountAuthToken = attempt.sameAccountAuthToken,
                                            customTransportLabel = won.label,
                                        ),
                                    ),
                                )
                                if (accepted) {
                                    synchronized(attemptLock) {
                                        if (currentAttempt === attempt) currentAttempt = null
                                    }
                                    sendSignalJson(
                                        JSONObject().apply {
                                            put("type", "punch_result")
                                            put("session_token", token)
                                            put("succeeded", true)
                                        },
                                    )
                                } else {
                                    transport.close()
                                }
                            } else if (!attempt.result.isCompleted) {
                                attempt.onStatus("P2P 穿透未成功，自动切换加密中继...")
                                sendSignalJson(
                                    JSONObject().apply {
                                        put("type", "fallback_to_relay")
                                        put("session_token", token)
                                    },
                                )
                            }
                        } finally {
                            activeTrickleChannels.remove(token)
                            trickleCh.close()
                        }
                    }
                }
            }

            "connect_error" -> {
                val err = obj.optString("error", "连接目标设备失败")
                val errTarget = normDeviceId(obj.optString("target_device_id", ""))
                val attempt = synchronized(attemptLock) {
                    val a = currentAttempt
                    if (a != null && (errTarget.isEmpty() || errTarget == a.targetDeviceId)) {
                        currentAttempt = null
                        a
                    } else {
                        null
                    }
                }
                attempt?.activePunchJob?.cancel()
                attempt?.activePunchChannel?.close()
                attempt?.result?.complete(Result.failure(IllegalStateException(err)))
            }

            "punch_coordinate" -> {
                val role = obj.optString("role")
                if (role != "client") return
                val token = obj.optString("session_token")
                val peerId = normDeviceId(obj.optString("peer_device_id", ""))
                val peerPub = obj.optString("peer_public_udp_addr", "")
                val timeoutMs = obj.optInt("punch_timeout_ms", 2800)
                val sameAccount = obj.optBoolean("same_account", false)
                val authTok = if (sameAccount) obj.optString("account_auth_token", "") else ""
                obj.optInt("relay_port", 0).takeIf { it > 0 }?.let { effectiveRelayPort = it }
                val localArr = obj.optJSONArray("peer_local_udp_addrs")
                val allAddrs = buildList {
                    if (localArr != null) {
                        for (i in 0 until localArr.length()) {
                            localArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                    if (peerPub.isNotBlank()) add(peerPub)
                }
                val attempt = currentAttempt ?: return
                if (peerId.isNotEmpty() && peerId != attempt.targetDeviceId) return
                attempt.activePunchToken = token
                attempt.sameAccountAuthToken = authTok
                attempt.onStatus(
                    if (sameAccount) {
                        "同账号免密直连：正在尝试 IPv6/IPv4 P2P UDP 打洞..."
                    } else {
                        "正在尝试 IPv6/IPv4 P2P UDP NAT 打洞直连..."
                    },
                )

                attempt.activePunchJob = scope.launch(Dispatchers.IO) {
                    val sock = takeWarmUdpSocket()
                    val channel = ReliableUdpChannel(sock)
                    attempt.activePunchChannel = channel
                    // parseEndpoints sorts Global IPv6 candidates FIRST!
                    val candidates = ReliableUdpChannel.parseEndpoints(allAddrs)
                    val ok = channel.punch(scope, token, candidates, timeoutMs)
                    if (ok) {
                        val accepted = attempt.result.complete(
                            Result.success(RendezvousConnectOutcome(channel, attempt.sameAccountAuthToken)),
                        )
                        if (accepted) {
                            synchronized(attemptLock) {
                                if (currentAttempt === attempt) currentAttempt = null
                            }
                            sendSignalJson(
                                JSONObject().apply {
                                    put("type", "punch_result")
                                    put("session_token", token)
                                    put("succeeded", true)
                                },
                            )
                        } else {
                            channel.close()
                        }
                    } else {
                        attempt.activePunchChannel = null
                        if (!attempt.result.isCompleted) {
                            attempt.onStatus("UDP 打洞未成功，正在自动切换至加密中继转发...")
                            sendSignalJson(
                                JSONObject().apply {
                                    put("type", "fallback_to_relay")
                                    put("session_token", token)
                                },
                            )
                        }
                    }
                }
            }

            "relay_ready" -> {
                val role = obj.optString("role")
                if (role != "client") return
                val token = obj.optString("session_token")
                val peerId = normDeviceId(obj.optString("peer_device_id", ""))
                val relayPort = obj.optInt("relay_port", effectiveRelayPort)
                val reason = obj.optString("reason", "relay")
                val sameAccount = obj.optBoolean("same_account", false)
                val authTok = if (sameAccount) obj.optString("account_auth_token", "") else ""
                val attempt = currentAttempt ?: return
                if ((attempt.activePunchToken.isNotEmpty() && token != attempt.activePunchToken) ||
                    (peerId.isNotEmpty() && peerId != attempt.targetDeviceId)
                ) {
                    return
                }

                if (authTok.isNotEmpty()) {
                    attempt.sameAccountAuthToken = authTok
                }
                attempt.activePunchJob?.cancel()
                attempt.activePunchJob = null
                attempt.activePunchChannel?.close()
                attempt.activePunchChannel = null
                attempt.onStatus(
                    if (sameAccount) {
                        "同账号免密直连：正在建立加密中继转发通道 ($reason)..."
                    } else {
                        "正在建立加密中继转发通道 ($reason)..."
                    },
                )

                scope.launch(Dispatchers.IO) {
                    dialRelayAndComplete(
                        attempt = attempt,
                        token = token,
                        relayPort = relayPort,
                        upgradeChannel = null,
                        customLabel = null,
                    )
                }
            }
        }
    }

    private fun dialRelayAndComplete(
        attempt: PendingConnectAttempt,
        token: String,
        relayPort: Int,
        upgradeChannel: Channel<HotUpgradeTransport>?,
        customLabel: String?,
    ) {
        try {
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.keepAlive = true
            runCatching {
                sock.receiveBufferSize = 1024 * 1024
                sock.sendBufferSize = 1024 * 1024
            }
            sock.connect(InetSocketAddress(settings.serverHost, relayPort), 8000)
            sock.soTimeout = 10_000
            val out = sock.getOutputStream()
            out.write(buildRelayHandshake(isClientRole = true, sessionToken = token))
            out.flush()

            val ack = ByteArray(4)
            DataInputStream(sock.getInputStream()).readFully(ack)
            if (ack[0] == 'O'.code.toByte() && ack[1] == 'K'.code.toByte()) {
                sock.soTimeout = 0
                synchronized(attemptLock) {
                    if (currentAttempt === attempt) currentAttempt = null
                }
                attempt.result.complete(
                    Result.success(
                        RendezvousConnectOutcome(
                            transport = TcpByteTransport(sock, TransportKind.RelayTcp),
                            sameAccountAuthToken = attempt.sameAccountAuthToken,
                            upgradeChannel = upgradeChannel,
                            customTransportLabel = customLabel,
                        ),
                    ),
                )
            } else {
                runCatching { sock.close() }
                synchronized(attemptLock) {
                    if (currentAttempt === attempt) currentAttempt = null
                }
                attempt.result.complete(Result.failure(IllegalStateException("中继配对失败或会话已过期")))
            }
        } catch (e: Exception) {
            synchronized(attemptLock) {
                if (currentAttempt === attempt) currentAttempt = null
            }
            attempt.result.complete(
                Result.failure(IllegalStateException("连接中继端口失败: ${e.message ?: "网络异常"}", e)),
            )
        }
    }

    private fun localGlobalIpv6UdpAddr(udpPort: Int): String {
        if (udpPort <= 0) return ""
        val v6 = LanDiscovery.localIpAddresses().firstOrNull { it.contains(':') } ?: return ""
        return ReliableUdpChannel.formatEndpoint(v6, udpPort)
    }

    private fun sendNatCapabilities() {
        val warmPort = synchronized(warmUdpLock) { warmUdp?.localPort ?: 0 }
        val v6Addr = localGlobalIpv6UdpAddr(warmPort)
        val obj = JSONObject().apply {
            put("type", "nat_capabilities")
            natPortDelta?.let { put("nat_port_delta", it) }
            if (natPortRandom) put("nat_port_random", true)
            if (v6Addr.isNotBlank()) put("public_udp_v6_addr", v6Addr)
            if (observedIpStr.isNotBlank() && observedTcpPort > 0) {
                put("public_tcp_addr", ReliableUdpChannel.formatEndpoint(observedIpStr, observedTcpPort))
            }
            if (stunRttMs > 0) put("rtt_ms", stunRttMs)
            put("supports_parallel_relay", true)
            put("supports_birthday_spray", true)
            put("supports_tcp_punch", true)
        }
        sendSignalJson(obj)
    }

    private fun formatNatStatusLabel(): String = when (natType) {
        NatType.OpenOrCone -> "Cone NAT (支持打洞)"
        NatType.Symmetric -> when {
            natPortDelta != null -> "Symmetric NAT (线性${if (natPortDelta!! >= 0) "+${natPortDelta}" else "$natPortDelta"})"
            natPortRandom -> "Symmetric NAT (随机/多口穿透)"
            else -> "Symmetric NAT (穿透+热升级)"
        }
        NatType.Unknown -> "NAT 探测中"
    }

    private data class FreshStunSnapshot(
        val publicAddr: String,
        val natType: NatType,
        val portDelta: Int?,
        val portRandom: Boolean,
    )

    private fun quickFreshStunProbe(sock: DatagramSocket): FreshStunSnapshot? {
        val serverIp = resolvedServerAddr ?: return null
        val targets = buildList {
            if (effectiveStunPrimary > 0) add(serverIp to effectiveStunPrimary)
            if (effectiveStunSecondary > 0 && effectiveStunSecondary != effectiveStunPrimary) {
                add(serverIp to effectiveStunSecondary)
            }
            if (effectiveStunTertiary > 0 &&
                effectiveStunTertiary != effectiveStunPrimary &&
                effectiveStunTertiary != effectiveStunSecondary
            ) {
                add(serverIp to effectiveStunTertiary)
            }
            val alt = stunAltIp.trim()
            if (alt.isNotEmpty() && effectiveStunPrimary > 0) {
                runCatching { InetAddress.getByName(alt) }.getOrNull()?.let { altAddr ->
                    if (altAddr != serverIp) add(altAddr to effectiveStunPrimary)
                }
            }
        }
        if (targets.isEmpty()) return null
        val obs = ArrayList<Pair<String, Int>>(targets.size)
        val buf = ByteArray(512)
        val dp = DatagramPacket(buf, buf.size)
        val prevTimeout = runCatching { sock.soTimeout }.getOrDefault(0)
        runCatching { sock.soTimeout = 120 }
        try {
            for ((targetIp, port) in targets) {
                val tx = nextTxId.getAndIncrement()
                val req = ByteArray(12)
                req[0] = 'N'.code.toByte(); req[1] = 'Y'.code.toByte(); req[2] = 'S'.code.toByte(); req[3] = 'T'.code.toByte()
                for (i in 0 until 8) req[4 + i] = ((tx ushr ((7 - i) * 8)) and 0xFFL).toByte()
                runCatching { sock.send(DatagramPacket(req, req.size, targetIp, port)) }
                val endAt = System.currentTimeMillis() + 140L
                while (System.currentTimeMillis() < endAt) {
                    try {
                        dp.length = buf.size
                        sock.receive(dp)
                    } catch (_: Exception) {
                        break
                    }
                    val n = dp.length
                    if (n < 6 || buf[0] != 'N'.code.toByte() || buf[1] != 'Y'.code.toByte() ||
                        buf[2] != 'S'.code.toByte() || buf[3] != 'T'.code.toByte()
                    ) continue
                    val j = runCatching { JSONObject(String(buf, 4, n - 4, StandardCharsets.UTF_8)) }.getOrNull() ?: continue
                    if (j.optLong("tx_id", -1L) == tx) {
                        val ip = j.optString("public_ip", "")
                        val p = j.optInt("public_port", 0)
                        if (ip.isNotBlank() && p > 0) {
                            obs += ip to p
                            break
                        }
                    }
                }
            }
        } finally {
            runCatching { sock.soTimeout = prevTimeout }
        }
        if (obs.isEmpty()) return null
        val cls = classifyNatObservations(obs)
        val last = obs.last()
        return FreshStunSnapshot(
            publicAddr = ReliableUdpChannel.formatEndpoint(last.first, last.second),
            natType = cls.natType,
            portDelta = cls.portDelta,
            portRandom = cls.portRandom,
        )
    }

    private fun sendFreshCandidates(token: String, localUdpPort: Int, fresh: FreshStunSnapshot?) {
        val localArr = JSONArray()
        for (ip in LanDiscovery.localIpAddresses()) {
            localArr.put(ReliableUdpChannel.formatEndpoint(ip, localUdpPort))
        }
        val v6Addr = localGlobalIpv6UdpAddr(localUdpPort)
        val obj = JSONObject().apply {
            put("type", "fresh_candidates")
            put("session_token", token)
            val pub = fresh?.publicAddr?.takeIf { it.isNotBlank() } ?: publicUdpAddr
            if (pub.isNotBlank()) put("public_udp_addr", pub)
            if (v6Addr.isNotBlank()) put("public_udp_v6_addr", v6Addr)
            (fresh?.portDelta ?: natPortDelta)?.let { put("nat_port_delta", it) }
            if (fresh?.portRandom ?: natPortRandom) put("nat_port_random", true)
            put("local_udp_addrs", localArr)
        }
        sendSignalJson(obj)
    }

    /**
     * Unified multi-strategy NAT punch executor (matching Windows `rendezvous.rs::execute_nat_punch_plan`):
     * runs fresh STUN + trickle `FreshCandidates`, then races UDP hole-punching alongside delayed
     * TCP Simultaneous Open (or immediate TCP Simultaneous Open when `strategy == TcpSimultaneous`).
     */
    private suspend fun executeNatPunchPlan(
        sock: DatagramSocket,
        token: String,
        strategy: PunchStrategy,
        punchDelayMs: Int,
        localNatSnap: NatType,
        localRandomSnap: Boolean,
        peerNat: NatType,
        peerDelta: Int?,
        peerRandom: Boolean,
        peerPub: String,
        peerPubV6: String,
        peerPubTcp: String,
        peerLocalUdp: List<String>,
        peerLocalTcp: List<String>,
        trickleCh: Channel<TrickleUdpUpdate>,
        timeoutMs: Int,
    ): HotUpgradeTransport? {
        val fresh = quickFreshStunProbe(sock)
        sendFreshCandidates(token, sock.localPort, fresh)
        val effLocalNat = fresh?.natType ?: localNatSnap
        val effLocalRand = fresh?.portRandom ?: localRandomSnap

        // Only include peerPublicTcpAddr for NYTP simultaneous open; peerLocalTcp points at
        // Host's NyanWire v2 listener (19527) which does not speak the 36-byte NYTP handshake.
        val tcpCands = buildList {
            if (peerPubTcp.isNotBlank()) add(peerPubTcp)
        }
        val runUdp = strategy != PunchStrategy.TcpSimultaneous
        val tcpDelayMs = if (strategy == PunchStrategy.TcpSimultaneous) 0L else 3200L
        val tcpBudgetMs = (timeoutMs.toLong() - tcpDelayMs).coerceAtLeast(0L)
        val canTryTcp = tcpCands.isNotEmpty() && tcpBudgetMs >= 400L

        val remaining = AtomicInteger((if (runUdp) 1 else 0) + (if (canTryTcp) 1 else 0))
        if (remaining.get() == 0) {
            runCatching { sock.close() }
            return null
        }

        val winner = CompletableDeferred<HotUpgradeTransport?>()
        var udpJob: Job? = null
        var tcpJob: Job? = null

        if (runUdp) {
            udpJob = scope.launch(Dispatchers.IO) {
                val wonUdp = ReliableUdpChannel.punchWithPlan(
                    scope = scope,
                    primarySocket = sock,
                    sessionToken = token,
                    strategy = strategy,
                    punchDelayMs = punchDelayMs,
                    localNatType = effLocalNat,
                    localPortRandom = effLocalRand,
                    peerNatType = peerNat,
                    peerPortDelta = peerDelta,
                    peerPortRandom = peerRandom,
                    peerPublicAddr = peerPub,
                    peerPublicV6Addr = peerPubV6,
                    peerLocalAddrs = peerLocalUdp,
                    trickleChannel = trickleCh,
                    timeoutMs = timeoutMs,
                    birthdaySocketCount = 64,
                    birthdaySprayPorts = 256,
                )
                if (wonUdp != null) {
                    val candidate = HotUpgradeTransport.P2pUdp(
                        channel = wonUdp,
                        epoch = 1,
                        sessionToken = token,
                        label = "P2P UDP (${strategy.label})",
                    )
                    if (winner.complete(candidate)) {
                        tcpJob?.cancel()
                    } else {
                        wonUdp.close()
                    }
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        } else {
            runCatching { sock.close() }
        }

        if (canTryTcp) {
            tcpJob = scope.launch(Dispatchers.IO) {
                if (tcpDelayMs > 0L) {
                    delay(tcpDelayMs)
                } else if (punchDelayMs > 0) {
                    delay(punchDelayMs.coerceAtMost(500).toLong())
                }
                if (!isActive || winner.isCompleted) {
                    if (remaining.decrementAndGet() == 0) winner.complete(null)
                    return@launch
                }
                val tcpSock = tryTcpSimultaneousPunch(token, tcpCands, tcpBudgetMs.toInt())
                if (tcpSock != null) {
                    val candidate = HotUpgradeTransport.P2pTcp(
                        socket = tcpSock,
                        epoch = 1,
                        sessionToken = token,
                        label = "P2P TCP (同时打开)",
                    )
                    if (winner.complete(candidate)) {
                        udpJob?.cancel()
                    } else {
                        runCatching { tcpSock.close() }
                    }
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }

        val won = try {
            winner.await()
        } finally {
            udpJob?.cancel()
            tcpJob?.cancel()
        }
        return won
    }

    private suspend fun tryTcpSimultaneousPunch(token: String, candidates: List<String>, timeoutMs: Int): Socket? {
        val eps = ReliableUdpChannel.parseEndpoints(candidates).take(12)
        if (eps.isEmpty()) return null
        val expected = ByteArray(36)
        expected[0] = 'N'.code.toByte(); expected[1] = 'Y'.code.toByte(); expected[2] = 'T'.code.toByte(); expected[3] = 'P'.code.toByte()
        val tokBytes = token.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(tokBytes, 0, expected, 4, minOf(tokBytes.size, 32))

        val deadline = System.currentTimeMillis() + timeoutMs.toLong()
        for (round in 0 until 8) {
            val now = System.currentTimeMillis()
            if (now >= deadline || !kotlinx.coroutines.currentCoroutineContext().isActive) break
            for (ep in eps) {
                val remMs = deadline - System.currentTimeMillis()
                if (remMs <= 0L || !kotlinx.coroutines.currentCoroutineContext().isActive) break
                val sock = Socket()
                try {
                    sock.reuseAddress = true
                    sock.tcpNoDelay = true
                    val connectTimeout = remMs.coerceIn(250L, 900L).toInt()
                    sock.connect(InetSocketAddress(ep.address, ep.port), connectTimeout)
                    sock.soTimeout = 1000
                    val out = sock.getOutputStream()
                    out.write(expected)
                    out.flush()
                    val remote = ByteArray(36)
                    DataInputStream(sock.getInputStream()).readFully(remote)
                    if (remote.contentEquals(expected)) {
                        sock.soTimeout = 0
                        return sock
                    }
                    runCatching { sock.close() }
                } catch (_: Exception) {
                    runCatching { sock.close() }
                }
            }
            if (round < 7 && System.currentTimeMillis() + 220L < deadline) {
                delay(220)
            }
        }
        return null
    }

    private fun ensureWarmUdpSocket() {
        synchronized(warmUdpLock) {
            if (warmUdp != null && !warmUdp!!.isClosed) return
            val sock = DatagramSocket()
            sock.soTimeout = 250
            warmUdp = sock
            primaryMapped = ""
            secondaryMapped = ""
            tertiaryMapped = ""
            primaryObs = null
            secondaryObs = null
            tertiaryObs = null
            altObs = null
            publicUdpAddr = ""
            stunRecvJob?.cancel()
            stunRecvJob = scope.launch(Dispatchers.IO) {
                listenStunResponses(sock)
            }
        }
    }

    private fun takeWarmUdpSocket(): DatagramSocket {
        val taken = synchronized(warmUdpLock) {
            stunProbeJob?.cancel()
            stunProbeJob = null
            stunRecvJob?.cancel()
            stunRecvJob = null
            val existing = warmUdp
            warmUdp = null
            existing ?: DatagramSocket()
        }
        ensureWarmUdpSocket()
        probeStun()
        return taken
    }

    private fun probeStun() {
        if (!running) return
        val serverIp = resolvedServerAddr ?: runCatching {
            InetAddress.getByName(settings.serverHost)
        }.getOrNull() ?: return

        val sock = synchronized(warmUdpLock) { warmUdp } ?: return
        if (sock.isClosed) return

        fun sendProbe(targetIp: InetAddress, port: Int, txId: Long) {
            if (port <= 0) return
            val pkt = ByteArray(12)
            pkt[0] = 'N'.code.toByte()
            pkt[1] = 'Y'.code.toByte()
            pkt[2] = 'S'.code.toByte()
            pkt[3] = 'T'.code.toByte()
            for (i in 0 until 8) {
                pkt[4 + i] = ((txId ushr ((7 - i) * 8)) and 0xFFL).toByte()
            }
            runCatching { sock.send(DatagramPacket(pkt, pkt.size, targetIp, port)) }
        }

        stunProbeJob?.cancel()
        stunProbeJob = scope.launch(Dispatchers.IO) {
            // Reset per-round observations so stale replies from an earlier probe/network never
            // mix with new ones and trigger false random-Symmetric NAT classification.
            primaryObs = null
            secondaryObs = null
            tertiaryObs = null
            altObs = null
            // Space the STUN probes sequentially (35ms apart) so Symmetric NAT port strides
            // are allocated in strict primary -> secondary -> tertiary -> alt order.
            txPrimary = nextTxId.getAndIncrement()
            primarySentMs = System.currentTimeMillis()
            sendProbe(serverIp, effectiveStunPrimary, txPrimary)
            if (effectiveStunSecondary > 0 && effectiveStunSecondary != effectiveStunPrimary) {
                delay(35)
                if (!running || sock.isClosed) return@launch
                txSecondary = nextTxId.getAndIncrement()
                sendProbe(serverIp, effectiveStunSecondary, txSecondary)
            }
            if (effectiveStunTertiary > 0 &&
                effectiveStunTertiary != effectiveStunPrimary &&
                effectiveStunTertiary != effectiveStunSecondary
            ) {
                delay(35)
                if (!running || sock.isClosed) return@launch
                txTertiary = nextTxId.getAndIncrement()
                sendProbe(serverIp, effectiveStunTertiary, txTertiary)
            }
            val alt = stunAltIp.trim()
            if (alt.isNotEmpty() && effectiveStunPrimary > 0) {
                val altAddr = runCatching { InetAddress.getByName(alt) }.getOrNull()
                if (altAddr != null && altAddr != serverIp) {
                    delay(35)
                    if (!running || sock.isClosed) return@launch
                    txAlt = nextTxId.getAndIncrement()
                    sendProbe(altAddr, effectiveStunPrimary, txAlt)
                }
            }
        }
    }

    private fun listenStunResponses(sock: DatagramSocket) {
        val buf = ByteArray(1024)
        val pkt = DatagramPacket(buf, buf.size)
        while (running && !sock.isClosed) {
            if (synchronized(warmUdpLock) { warmUdp !== sock }) break
            try {
                pkt.length = buf.size
                sock.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            val n = pkt.length
            if (n < 6 || buf[0] != 'N'.code.toByte() || buf[1] != 'Y'.code.toByte() ||
                buf[2] != 'S'.code.toByte() || buf[3] != 'T'.code.toByte()
            ) {
                continue
            }
            val json = runCatching {
                JSONObject(String(buf, 4, n - 4, StandardCharsets.UTF_8))
            }.getOrNull() ?: continue
            val txId = json.optLong("tx_id", -1L)
            val pubIp = json.optString("public_ip", "")
            val pubPort = json.optInt("public_port", 0)
            if (pubIp.isBlank() || pubPort <= 0) continue

            val mapped = ReliableUdpChannel.formatEndpoint(pubIp, pubPort)
            if (txId == txPrimary) {
                primaryMapped = mapped
                primaryObs = pubIp to pubPort
                publicUdpAddr = mapped
                if (primarySentMs > 0L) {
                    stunRttMs = (System.currentTimeMillis() - primarySentMs).coerceIn(1L, 5000L).toInt()
                }
            } else if (txId == txSecondary) {
                secondaryMapped = mapped
                secondaryObs = pubIp to pubPort
                // Keep freshest observed port as base for 2-port linear symmetric NAT prediction.
                publicUdpAddr = mapped
            } else if (txId == txTertiary) {
                tertiaryMapped = mapped
                tertiaryObs = pubIp to pubPort
                publicUdpAddr = mapped
            } else if (txId == txAlt) {
                altObs = pubIp to pubPort
                publicUdpAddr = mapped
            } else {
                continue
            }

            val orderedObs = buildList {
                primaryObs?.let { add(it) }
                secondaryObs?.let { add(it) }
                tertiaryObs?.let { add(it) }
                altObs?.let { add(it) }
            }
            val prev = natType
            val prevDelta = natPortDelta
            val prevRand = natPortRandom
            val cls = classifyNatObservations(orderedObs)
            natType = cls.natType
            natPortDelta = cls.portDelta
            natPortRandom = cls.portRandom

            val curWarmPort = sock.localPort
            val endpointChanged = curWarmPort != lastReportedWarmPort || publicUdpAddr != lastReportedPublicUdpAddr
            if (_status.value.registered && (natType != prev || natPortDelta != prevDelta || natPortRandom != prevRand || endpointChanged)) {
                lastReportedWarmPort = curWarmPort
                lastReportedPublicUdpAddr = publicUdpAddr
                val tlsTag = if (settings.useTls) " (TLS)" else ""
                _status.value = _status.value.copy(
                    natType = natType,
                    publicUdpAddr = publicUdpAddr,
                    statusText = "已上线$tlsTag · ${formatNatStatusLabel()}",
                )
                sendNatCapabilities()
                sendHeartbeat()
            }
        }
    }

    companion object {
        /**
         * Classifies NAT type, linear port-stride `portDelta`, and randomness from ordered STUN
         * observations (matching `nyan_transport::nat_probe::classify_nat_observations`).
         */
        fun classifyNatObservations(observations: List<Pair<String, Int>>): NatClassification {
            if (observations.isEmpty()) return NatClassification(NatType.Unknown, null, false)
            if (observations.size == 1) return NatClassification(NatType.OpenOrCone, 0, false)

            val firstIp = observations[0].first
            val sameIp = observations.all { it.first == firstIp }
            val ports = observations.map { it.second }

            if (sameIp && ports.all { it == ports[0] }) {
                return NatClassification(NatType.OpenOrCone, 0, false)
            }
            if (!sameIp) {
                return NatClassification(NatType.Symmetric, null, true)
            }
            if (ports.size == 2) {
                val d1 = ((ports[1] - ports[0]) and 0xFFFF).toShort().toInt()
                return if (d1 != 0 && abs(d1) <= 64) {
                    NatClassification(NatType.Symmetric, d1, false)
                } else {
                    NatClassification(NatType.Symmetric, null, true)
                }
            }

            val d1 = ((ports[1] - ports[0]) and 0xFFFF).toShort().toInt()
            val d2 = ((ports[2] - ports[1]) and 0xFFFF).toShort().toInt()
            if (d1 == d2 && d1 != 0 && abs(d1) <= 64) {
                return NatClassification(NatType.Symmetric, d1, false)
            }
            val sign1 = if (d1 > 0) 1 else if (d1 < 0) -1 else 0
            val sign2 = if (d2 > 0) 1 else if (d2 < 0) -1 else 0
            if (sign1 != 0 && sign1 == sign2 && abs(d1) <= 24 && abs(d2) <= 24 && abs(d2 - d1) <= 6) {
                val baseMag = minOf(abs(d1), abs(d2)).coerceAtLeast(1)
                return NatClassification(NatType.Symmetric, sign1 * baseMag, false)
            }
            return NatClassification(NatType.Symmetric, null, true)
        }
        fun buildRelayHandshake(isClientRole: Boolean, sessionToken: String): ByteArray {
            val out = ByteArray(40)
            out[0] = 'N'.code.toByte()
            out[1] = 'Y'.code.toByte()
            out[2] = 'R'.code.toByte()
            out[3] = 'L'.code.toByte()
            out[4] = 1
            out[5] = if (isClientRole) 1 else 0
            val tok = sessionToken.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(tok, 0, out, 8, minOf(tok.size, 32))
            return out
        }
    }
}

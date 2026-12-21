package com.nyandesk.android.ui

import android.app.Application
import android.graphics.Bitmap
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nyandesk.android.core.AppPreferences
import com.nyandesk.android.core.ConnectionMode
import com.nyandesk.android.core.ControlPreferences
import com.nyandesk.android.core.ProtocolConstants
import com.nyandesk.android.core.RecentConnection
import com.nyandesk.android.core.ServiceSettings
import com.nyandesk.android.core.TouchControlMode
import com.nyandesk.android.network.AccountLoginResult
import com.nyandesk.android.network.AccountPeerInfo
import com.nyandesk.android.network.DiscoveredLanPeer
import com.nyandesk.android.network.LanDiscovery
import com.nyandesk.android.network.RemoteClientSession
import com.nyandesk.android.network.RendezvousClient
import com.nyandesk.android.network.RendezvousStatus
import com.nyandesk.android.network.SessionPhase
import com.nyandesk.android.network.SessionUiState
import com.nyandesk.android.transfer.RemoteBrowserState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class LastConnectParams(
    val mode: ConnectionMode,
    val target: String,
    val port: Int,
    val password: String,
    val label: String,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = AppPreferences(application)

    val localDeviceId: String = prefs.deviceId
    private val _clientName = MutableStateFlow(prefs.clientName)
    val clientName: StateFlow<String> = _clientName.asStateFlow()

    private val _serviceSettings = MutableStateFlow(prefs.loadServiceSettings())
    val serviceSettings: StateFlow<ServiceSettings> = _serviceSettings.asStateFlow()

    private val _controlPrefs = MutableStateFlow(prefs.loadControlPreferences())
    val controlPrefs: StateFlow<ControlPreferences> = _controlPrefs.asStateFlow()

    private val _recentConnections = MutableStateFlow(prefs.loadRecentConnections())
    val recentConnections: StateFlow<List<RecentConnection>> = _recentConnections.asStateFlow()

    private val _trustedHostsCount = MutableStateFlow(prefs.trustedHostsCount())
    val trustedHostsCount: StateFlow<Int> = _trustedHostsCount.asStateFlow()

    private val _inSessionScreen = MutableStateFlow(false)
    val inSessionScreen: StateFlow<Boolean> = _inSessionScreen.asStateFlow()

    private val _accountNotice = MutableStateFlow<String?>(null)
    val accountNotice: StateFlow<String?> = _accountNotice.asStateFlow()

    private var lastConnectParams: LastConnectParams? = null

    val rendezvousClient = RendezvousClient(
        scope = viewModelScope,
        deviceIdProvider = { localDeviceId },
        clientNameProvider = { _clientName.value },
        onAccountSessionInvalidated = { reason ->
            val cleared = _serviceSettings.value.copy(
                accountToken = "",
                accountUsername = "",
                accountDisplayName = "",
            )
            prefs.saveServiceSettings(cleared)
            _serviceSettings.value = cleared
            _accountNotice.value = reason
        },
    )
    val rendezvousStatus: StateFlow<RendezvousStatus> = rendezvousClient.status
    val accountPeers: StateFlow<List<AccountPeerInfo>> = rendezvousClient.accountPeers

    val lanDiscovery = LanDiscovery(
        scope = viewModelScope,
        selfDeviceId = { localDeviceId },
    )
    val lanPeers: StateFlow<List<DiscoveredLanPeer>> = lanDiscovery.peers

    val session = RemoteClientSession(
        context = application.applicationContext,
        clientNameProvider = { _clientName.value },
        clientDeviceIdProvider = { localDeviceId },
        trustedHostLookup = { key -> prefs.getTrustedHostFingerprint(key) },
        trustHostRecorder = { key, fp ->
            prefs.trustHostFingerprint(key, fp)
            _trustedHostsCount.value = prefs.trustedHostsCount()
        },
    )
    val sessionState: StateFlow<SessionUiState> = session.uiState
    val tileBitmap: StateFlow<Bitmap?> = session.tileBitmap
    val stillOverlayBitmap: StateFlow<Bitmap?> = session.stillOverlayBitmap
    val fileBrowserState: StateFlow<RemoteBrowserState> = session.fileBrowserState

    init {
        lanDiscovery.start()
        val svc = _serviceSettings.value
        if (svc.enabled && svc.serverHost.isNotBlank()) {
            rendezvousClient.configureAndStart(svc)
        }
    }

    fun updateClientName(name: String) {
        val clean = name.trim().ifBlank { "Android-NyanDesk" }
        prefs.clientName = clean
        _clientName.value = clean
    }

    fun clearAccountNotice() {
        _accountNotice.value = null
    }

    fun refreshAccountPeers() {
        rendezvousClient.requestAccountPeers()
    }

    fun isSameAccountPeer(deviceId: String): Boolean = rendezvousClient.isSameAccountPeer(deviceId)

    fun saveServiceSettings(updated: ServiceSettings) {
        val prev = _serviceSettings.value
        val endpointChanged =
            prev.serverHost.trim() != updated.serverHost.trim() || prev.signalPort != updated.signalPort
        val merged = if (endpointChanged) {
            updated.copy(accountToken = "", accountUsername = "", accountDisplayName = "")
        } else {
            updated.copy(
                accountToken = updated.accountToken.ifBlank { prev.accountToken },
                accountUsername = updated.accountUsername.ifBlank { prev.accountUsername },
                accountDisplayName = updated.accountDisplayName.ifBlank { prev.accountDisplayName },
            )
        }
        prefs.saveServiceSettings(merged)
        _serviceSettings.value = merged
        rendezvousClient.configureAndStart(merged)
    }

    suspend fun loginMemberAccount(username: String, password: String): Result<AccountLoginResult> {
        val result = rendezvousClient.loginAccount(username, password)
        result.onSuccess { res ->
            val updated = _serviceSettings.value.copy(
                accountToken = res.sessionToken,
                accountUsername = res.username,
                accountDisplayName = res.displayName,
            )
            prefs.saveServiceSettings(updated)
            _serviceSettings.value = updated
        }
        return result
    }

    fun logoutMemberAccount() {
        viewModelScope.launch {
            rendezvousClient.logoutAccount()
            val cleared = _serviceSettings.value.copy(
                accountToken = "",
                accountUsername = "",
                accountDisplayName = "",
            )
            prefs.saveServiceSettings(cleared)
            _serviceSettings.value = cleared
        }
    }

    fun saveControlPreferences(updated: ControlPreferences) {
        prefs.saveControlPreferences(updated)
        _controlPrefs.value = updated
        session.setAutoSelectCodec(updated.autoSelectCodec)
        session.setDynamicQualityMode(updated.dynamicQualityMode)
        if (sessionState.value.phase == SessionPhase.Connected) {
            session.updateSessionConfig(updated.toSessionConfig())
        }
    }

    fun setTouchControlMode(mode: TouchControlMode) {
        saveControlPreferences(_controlPrefs.value.copy(touchMode = mode))
    }

    fun connectDirect(
        host: String,
        port: Int = ProtocolConstants.DEFAULT_LISTEN_PORT,
        password: String,
        label: String = host,
    ) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return
        val safePort = port.coerceIn(1, 65535)
        lastConnectParams = LastConnectParams(ConnectionMode.DirectIp, cleanHost, safePort, password, label)

        _recentConnections.value = prefs.recordRecentConnection(
            RecentConnection(
                id = "direct:$cleanHost:$safePort",
                label = label.ifBlank { cleanHost },
                mode = ConnectionMode.DirectIp,
                target = cleanHost,
                port = safePort,
                lastConnectedMs = System.currentTimeMillis(),
            ),
        )
        _inSessionScreen.value = true
        session.setAutoSelectCodec(_controlPrefs.value.autoSelectCodec)
        session.setDynamicQualityMode(_controlPrefs.value.dynamicQualityMode)
        session.connectDirect(cleanHost, safePort, password, _controlPrefs.value.toSessionConfig())
    }

    fun connectByDeviceId(
        deviceId: String,
        password: String,
        label: String = "",
    ) {
        val digits = deviceId.filter { it.isDigit() }
        if (digits.length != 9) return
        val displayLabel = label.ifBlank { "设备 $digits" }
        lastConnectParams = LastConnectParams(ConnectionMode.DeviceId, digits, 0, password, displayLabel)

        _recentConnections.value = prefs.recordRecentConnection(
            RecentConnection(
                id = "device:$digits",
                label = displayLabel,
                mode = ConnectionMode.DeviceId,
                target = digits,
                port = 0,
                lastConnectedMs = System.currentTimeMillis(),
            ),
        )
        _inSessionScreen.value = true
        session.setAutoSelectCodec(_controlPrefs.value.autoSelectCodec)
        session.setDynamicQualityMode(_controlPrefs.value.dynamicQualityMode)
        session.connectViaRendezvous(
            rendezvous = rendezvousClient,
            targetDeviceId = digits,
            password = password,
            initialConfig = _controlPrefs.value.toSessionConfig(),
            preferP2p = _serviceSettings.value.preferP2p,
        )
    }

    fun retryLastConnection() {
        val last = lastConnectParams ?: return
        when (last.mode) {
            ConnectionMode.DirectIp -> connectDirect(last.target, last.port, last.password, last.label)
            ConnectionMode.DeviceId -> connectByDeviceId(last.target, last.password, last.label)
        }
    }

    fun leaveSession() {
        localDialogOpen = false
        session.disconnect()
        _inSessionScreen.value = false
    }

    @Volatile
    var localDialogOpen: Boolean = false

    fun removeRecent(id: String) {
        _recentConnections.value = prefs.removeRecentConnection(id)
    }

    fun clearTrustedHosts() {
        prefs.clearTrustedHosts()
        _trustedHostsCount.value = 0
    }

    fun attachVideoSurface(surface: Surface?) {
        session.attachVideoSurface(surface)
    }

    override fun onCleared() {
        lanDiscovery.stop()
        rendezvousClient.stop()
        session.destroy()
        super.onCleared()
    }
}

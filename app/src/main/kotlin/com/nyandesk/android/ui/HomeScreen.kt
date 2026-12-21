package com.nyandesk.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyandesk.android.R
import com.nyandesk.android.core.AudioCodecType
import com.nyandesk.android.core.ConnectionMode
import com.nyandesk.android.core.ControlPreferences
import com.nyandesk.android.core.DynamicQualityMode
import com.nyandesk.android.core.ProtocolConstants
import com.nyandesk.android.core.QualityPreset
import com.nyandesk.android.core.RecentConnection
import com.nyandesk.android.core.ServiceSettings
import com.nyandesk.android.core.TouchControlMode
import com.nyandesk.android.core.VideoCodecType
import com.nyandesk.android.core.formatDeviceIdDisplay
import com.nyandesk.android.media.OpusAudioDecoder
import com.nyandesk.android.network.AccountPeerInfo
import com.nyandesk.android.network.DiscoveredLanPeer
import com.nyandesk.android.network.RendezvousStatus
import com.nyandesk.android.ui.theme.StatusAmber
import com.nyandesk.android.ui.theme.StatusGreen
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(viewModel: MainViewModel) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val rendezvousStatus by viewModel.rendezvousStatus.collectAsState()
    val accountPeers by viewModel.accountPeers.collectAsState()
    val serviceSettings by viewModel.serviceSettings.collectAsState()
    val controlPrefs by viewModel.controlPrefs.collectAsState()
    val recentConnections by viewModel.recentConnections.collectAsState()
    val lanPeers by viewModel.lanPeers.collectAsState()
    val clientName by viewModel.clientName.collectAsState()
    val trustedHostsCount by viewModel.trustedHostsCount.collectAsState()
    val accountNotice by viewModel.accountNotice.collectAsState()

    var pendingLanPeer by remember { mutableStateOf<DiscoveredLanPeer?>(null) }
    var pendingRecent by remember { mutableStateOf<RecentConnection?>(null) }
    var showAccountDialog by remember { mutableStateOf(false) }

    LaunchedEffect(accountNotice) {
        accountNotice?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearAccountNotice()
        }
    }

    // Close account dialog automatically if relay service gets disabled/unconfigured
    LaunchedEffect(serviceSettings.isRelayConfigured) {
        if (!serviceSettings.isRelayConfigured) {
            showAccountDialog = false
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_nyan_brand),
                            contentDescription = "Nyan-Desk",
                            modifier = Modifier.size(36.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Nyan-Desk", fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    // Client account entry is ONLY shown when Relay Service is configured
                    if (serviceSettings.isRelayConfigured) {
                        IconButton(onClick = { showAccountDialog = true }) {
                            Icon(
                                imageVector = Icons.Rounded.AccountCircle,
                                contentDescription = if (serviceSettings.hasAccountSession) {
                                    "成员账号 ${serviceSettings.accountUsername}"
                                } else {
                                    "登录"
                                },
                                tint = if (serviceSettings.hasAccountSession) StatusGreen else StatusAmber,
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Rounded.CastConnected, contentDescription = null) },
                    label = { Text("远程控制") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Rounded.Radar, contentDescription = null) },
                    label = { Text(if (lanPeers.isEmpty()) "局域网" else "局域网 (${lanPeers.size})") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                    label = { Text("设置") },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedTab) {
                0 -> ConnectTab(
                    serviceSettings = serviceSettings,
                    rendezvousStatus = rendezvousStatus,
                    accountPeers = accountPeers,
                    controlPrefs = controlPrefs,
                    recentConnections = recentConnections,
                    onOpenSettings = { selectedTab = 2 },
                    onOpenAccountDialog = { showAccountDialog = true },
                    onRefreshAccountPeers = {
                        viewModel.refreshAccountPeers()
                        scope.launch { snackbarHostState.showSnackbar("已刷新当前账号下的在线设备") }
                    },
                    onConnectSameAccountPeer = { peer ->
                        viewModel.connectByDeviceId(peer.deviceId, "", peer.hostName)
                    },
                    onUpdateControlPrefs = { viewModel.saveControlPreferences(it) },
                    onConnectDeviceId = { id, pw -> viewModel.connectByDeviceId(id, pw) },
                    onConnectDirect = { host, port, pw -> viewModel.connectDirect(host, port, pw) },
                    onSelectRecent = { recent ->
                        val sameAcctHost = recent.mode == ConnectionMode.DeviceId &&
                            accountPeers.any { it.deviceId == recent.target && it.hostEnabled }
                        if (sameAcctHost && rendezvousStatus.registered) {
                            viewModel.connectByDeviceId(recent.target, "", recent.label)
                        } else {
                            pendingRecent = recent
                        }
                    },
                    onRemoveRecent = { viewModel.removeRecent(it) },
                    onNotify = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                )

                1 -> LanDiscoveryTab(
                    peers = lanPeers,
                    onSelectPeer = { pendingLanPeer = it },
                )

                2 -> SettingsTab(
                    localDeviceId = viewModel.localDeviceId,
                    clientName = clientName,
                    serviceSettings = serviceSettings,
                    rendezvousStatus = rendezvousStatus,
                    controlPrefs = controlPrefs,
                    trustedHostsCount = trustedHostsCount,
                    onSaveClientName = { viewModel.updateClientName(it) },
                    onSaveService = {
                        viewModel.saveServiceSettings(it)
                        scope.launch { snackbarHostState.showSnackbar("中继与打洞服务配置已保存") }
                    },
                    onOpenAccountDialog = { showAccountDialog = true },
                    onLogoutAccount = {
                        viewModel.logoutMemberAccount()
                        scope.launch { snackbarHostState.showSnackbar("已退出普通成员账号") }
                    },
                    onSaveControlPrefs = { viewModel.saveControlPreferences(it) },
                    onClearTrustedHosts = {
                        viewModel.clearTrustedHosts()
                        scope.launch { snackbarHostState.showSnackbar("已清除全部受信任主机指纹") }
                    },
                )
            }
        }
    }

    pendingLanPeer?.let { peer ->
        QuickPasswordDialog(
            title = "连接 ${peer.hostName}",
            subtitle = "${peer.ipAddress}:${peer.listenPort} · ID ${formatDeviceIdDisplay(peer.deviceId)}",
            onDismiss = { pendingLanPeer = null },
            onConfirm = { pw ->
                pendingLanPeer = null
                viewModel.connectDirect(peer.ipAddress, peer.listenPort, pw, peer.hostName)
            },
        )
    }

    pendingRecent?.let { recent ->
        QuickPasswordDialog(
            title = "重新连接 ${recent.label}",
            subtitle = if (recent.mode == ConnectionMode.DirectIp) {
                "直连 ${recent.target}:${recent.port}"
            } else {
                "设备码 ${formatDeviceIdDisplay(recent.target)}"
            },
            onDismiss = { pendingRecent = null },
            onConfirm = { pw ->
                pendingRecent = null
                if (recent.mode == ConnectionMode.DirectIp) {
                    viewModel.connectDirect(recent.target, recent.port, pw, recent.label)
                } else {
                    viewModel.connectByDeviceId(recent.target, pw, recent.label)
                }
            },
        )
    }
    if (showAccountDialog && serviceSettings.isRelayConfigured) {
        MemberAccountDialog(
            serviceSettings = serviceSettings,
            onDismiss = { showAccountDialog = false },
            onLogin = { user, pass ->
                val res = viewModel.loginMemberAccount(user, pass)
                res.onSuccess { info ->
                    showAccountDialog = false
                    scope.launch { snackbarHostState.showSnackbar("已登录普通成员：${info.displayName} (@${info.username})") }
                }
                res
            },
            onLogout = {
                viewModel.logoutMemberAccount()
                scope.launch { snackbarHostState.showSnackbar("已退出普通成员账号") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectTab(
    serviceSettings: ServiceSettings,
    rendezvousStatus: RendezvousStatus,
    accountPeers: List<AccountPeerInfo>,
    controlPrefs: ControlPreferences,
    recentConnections: List<RecentConnection>,
    onOpenSettings: () -> Unit,
    onOpenAccountDialog: () -> Unit,
    onRefreshAccountPeers: () -> Unit,
    onConnectSameAccountPeer: (AccountPeerInfo) -> Unit,
    onUpdateControlPrefs: (ControlPreferences) -> Unit,
    onConnectDeviceId: (String, String) -> Unit,
    onConnectDirect: (String, Int, String) -> Unit,
    onSelectRecent: (RecentConnection) -> Unit,
    onRemoveRecent: (String) -> Unit,
    onNotify: (String) -> Unit,
) {
    var mode by rememberSaveable {
        mutableStateOf(if (rendezvousStatus.enabled) ConnectionMode.DeviceId else ConnectionMode.DirectIp)
    }
    var deviceIdInput by rememberSaveable { mutableStateOf("") }
    var hostInput by rememberSaveable { mutableStateOf("") }
    var portInput by rememberSaveable { mutableStateOf(ProtocolConstants.DEFAULT_LISTEN_PORT.toString()) }
    var passwordInput by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Nyan-Desk-Service Live Status Card
        Card(
            onClick = onOpenSettings,
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (rendezvousStatus.registered) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (rendezvousStatus.registered) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = if (rendezvousStatus.registered) StatusGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Nyan-Desk-Service 中继与打洞",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        rendezvousStatus.registered -> StatusGreen
                                        rendezvousStatus.enabled -> StatusAmber
                                        else -> MaterialTheme.colorScheme.outline
                                    },
                                ),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = rendezvousStatus.statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = "配置服务",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Member Account Entry Card (ONLY rendered when Relay Service is configured)
        if (serviceSettings.isRelayConfigured) {
            val loggedIn = serviceSettings.hasAccountSession
            val needAuth = !loggedIn
            Card(
                onClick = onOpenAccountDialog,
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (needAuth) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(
                                if (loggedIn) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Person,
                            contentDescription = null,
                            tint = if (loggedIn) StatusGreen else StatusAmber,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (loggedIn) {
                                "${serviceSettings.accountDisplayName.ifBlank { serviceSettings.accountUsername }} (@${serviceSettings.accountUsername})"
                            } else {
                                "请登录普通成员账号"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (loggedIn) {
                                "普通成员已登录 · 点击管理账号或退出"
                            } else {
                                "连接中继服务器必须先登录普通成员账号（管理员仅限后台）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    AssistChip(
                        onClick = onOpenAccountDialog,
                        label = { Text(if (loggedIn) "管理" else "登录") },
                    )
                }
            }
        }

        // Same-Account Online Available Devices Card (Passwordless Direct Connect)
        if (serviceSettings.isRelayConfigured && serviceSettings.hasAccountSession) {
            val availablePeers = accountPeers.filter { it.hostEnabled }
            val controllerOnlyCount = accountPeers.size - availablePeers.size
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(vertical = 12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 8.dp, top = 2.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.DesktopWindows,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = StatusGreen,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "我的账号可用设备",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "同账号设备无需密码，点击一键免密直连",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = onRefreshAccountPeers,
                            enabled = rendezvousStatus.registered,
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "刷新账号设备")
                        }
                    }

                    if (!rendezvousStatus.registered) {
                        Text(
                            text = "正在连接中继服务并同步账号下的在线设备…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    } else if (availablePeers.isEmpty()) {
                        Text(
                            text = if (controllerOnlyCount > 0) {
                                "当前账号下暂无可被控的其他在线电脑（另有 $controllerOnlyCount 台仅主控设备在线），请在目标电脑开启「允许控制本机」。"
                            } else {
                                "当前账号下暂无其他在线可用设备。在目标电脑登录同一成员账号并开启被控后，将自动出现在此处。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    } else {
                        availablePeers.forEachIndexed { idx, peer ->
                            if (idx > 0) HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            ListItem(
                                modifier = Modifier.clickable { onConnectSameAccountPeer(peer) },
                                headlineContent = {
                                    Text(
                                        text = peer.hostName.ifBlank { formatDeviceIdDisplay(peer.deviceId) },
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        text = "${formatDeviceIdDisplay(peer.deviceId)} · ${peer.natType.label}",
                                        fontFamily = FontFamily.Monospace,
                                    )
                                },
                                leadingContent = {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        modifier = Modifier.size(40.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Rounded.DesktopWindows,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            )
                                        }
                                    }
                                },
                                trailingContent = {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = StatusGreen.copy(alpha = 0.16f),
                                    ) {
                                        Text(
                                            text = "免密直连",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = StatusGreen,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                },
                            )
                        }
                        if (controllerOnlyCount > 0) {
                            Text(
                                text = "另有 $controllerOnlyCount 台仅主控设备在线（未开启被控）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }

        // Main Remote Connect Card
        Card(
            shape = RoundedCornerShape(26.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "控制远程桌面",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = mode == ConnectionMode.DeviceId,
                        onClick = { mode = ConnectionMode.DeviceId },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    ) { Text("9 位设备码") }
                    SegmentedButton(
                        selected = mode == ConnectionMode.DirectIp,
                        onClick = { mode = ConnectionMode.DirectIp },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    ) { Text("IP 直连") }
                }

                if (mode == ConnectionMode.DeviceId) {
                    OutlinedTextField(
                        value = deviceIdInput,
                        onValueChange = { raw ->
                            val digits = raw.filter { it.isDigit() }.take(9)
                            deviceIdInput = formatDeviceIdDisplay(digits)
                        },
                        label = { Text("远端 9 位设备码") },
                        placeholder = { Text("例如：123 456 789") },
                        leadingIcon = { Icon(Icons.Rounded.Computer, contentDescription = null) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = hostInput,
                            onValueChange = { hostInput = it },
                            label = { Text("主机 IP 或域名") },
                            placeholder = { Text("192.168.1.100") },
                            leadingIcon = { Icon(Icons.Rounded.Lan, contentDescription = null) },
                            singleLine = true,
                            modifier = Modifier.weight(1.7f),
                        )
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { portInput = it.filter { c -> c.isDigit() }.take(5) },
                            label = { Text("端口") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                }

                val currentInputDigits = deviceIdInput.filter { it.isDigit() }
                val isSameAccountTarget = mode == ConnectionMode.DeviceId &&
                    currentInputDigits.length == 9 &&
                    accountPeers.any { it.deviceId == currentInputDigits }

                OutlinedTextField(
                    value = passwordInput,
                    onValueChange = { passwordInput = it },
                    label = {
                        Text(
                            if (isSameAccountTarget) {
                                "访问密码（已匹配同账号设备，可留空免密直连）"
                            } else {
                                "访问密码（同账号设备码可留空免密直连）"
                            },
                        )
                    },
                    leadingIcon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "切换密码可见",
                            )
                        }
                    },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Quick Quality Preset Chips
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "画面预设（${controlPrefs.preferredCodec.label} · ${controlPrefs.targetFps} FPS）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QualityPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = controlPrefs.qualityPreset == preset,
                                onClick = {
                                    onUpdateControlPrefs(controlPrefs.copy(qualityPreset = preset))
                                },
                                label = { Text(preset.label) },
                            )
                        }
                    }
                }

                Button(
                    onClick = {
                        if (mode == ConnectionMode.DeviceId) {
                            val digits = deviceIdInput.filter { it.isDigit() }
                            if (digits.length != 9) {
                                onNotify("请输入完整的 9 位设备码")
                                return@Button
                            }
                            if (!rendezvousStatus.registered) {
                                onNotify("中继服务未在线，请先在「设置」中配置并启用 Nyan-Desk-Service")
                                return@Button
                            }
                            val sameAcct = accountPeers.any { it.deviceId == digits }
                            if (passwordInput.isEmpty() && !sameAcct) {
                                onNotify("请输入被控端的访问密码（同账号在线设备可留空免密直连）")
                                return@Button
                            }
                            onConnectDeviceId(digits, passwordInput)
                        } else {
                            if (passwordInput.isEmpty()) {
                                onNotify("请输入被控端的访问密码")
                                return@Button
                            }
                            val host = hostInput.trim()
                            if (host.isEmpty()) {
                                onNotify("请输入目标主机 IP 地址")
                                return@Button
                            }
                            val port = portInput.toIntOrNull() ?: ProtocolConstants.DEFAULT_LISTEN_PORT
                            onConnectDirect(host, port, passwordInput)
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(vertical = 14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("立即连接", style = MaterialTheme.typography.titleSmall)
                }
            }
        }

        // Recent Connections
        if (recentConnections.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.History,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("最近连接", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                    recentConnections.forEachIndexed { idx, item ->
                        if (idx > 0) HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        ListItem(
                            modifier = Modifier.clickable { onSelectRecent(item) },
                            headlineContent = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(
                                    text = if (item.mode == ConnectionMode.DirectIp) {
                                        "直连 · ${item.target}:${item.port}"
                                    } else {
                                        "设备码 · ${formatDeviceIdDisplay(item.target)}"
                                    },
                                    fontFamily = FontFamily.Monospace,
                                )
                            },
                            leadingContent = {
                                Icon(
                                    imageVector = if (item.mode == ConnectionMode.DirectIp) Icons.Rounded.Lan else Icons.Rounded.Computer,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            },
                            trailingContent = {
                                IconButton(onClick = { onRemoveRecent(item.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "移除记录")
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LanDiscoveryTab(
    peers: List<DiscoveredLanPeer>,
    onSelectPeer: (DiscoveredLanPeer) -> Unit,
) {
    if (peers.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(64.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.Radar,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }
                Text("正在扫描局域网 Windows 主机…", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "确保手机与 Windows 电脑处于同一 Wi-Fi，且电脑端 Nyan-Desk 已开启「允许被控」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(peers, key = { it.deviceId }) { peer ->
            Card(
                onClick = { onSelectPeer(peer) },
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(46.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.DesktopWindows,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(peer.hostName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "${peer.ipAddress}:${peer.listenPort} · ${peer.monitorCount} 显示器",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "设备码 ${formatDeviceIdDisplay(peer.deviceId)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = "连接")
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    localDeviceId: String,
    clientName: String,
    serviceSettings: ServiceSettings,
    rendezvousStatus: RendezvousStatus,
    controlPrefs: ControlPreferences,
    trustedHostsCount: Int,
    onSaveClientName: (String) -> Unit,
    onSaveService: (ServiceSettings) -> Unit,
    onOpenAccountDialog: () -> Unit,
    onLogoutAccount: () -> Unit,
    onSaveControlPrefs: (ControlPreferences) -> Unit,
    onClearTrustedHosts: () -> Unit,
) {
    var enabled by remember(serviceSettings) { mutableStateOf(serviceSettings.enabled) }
    var serverHost by remember(serviceSettings) { mutableStateOf(serviceSettings.serverHost) }
    var signalPort by remember(serviceSettings) { mutableStateOf(serviceSettings.signalPort.toString()) }
    var stunPrimary by remember(serviceSettings) { mutableStateOf(serviceSettings.stunPrimaryPort.toString()) }
    var stunSecondary by remember(serviceSettings) { mutableStateOf(serviceSettings.stunSecondaryPort.toString()) }
    var relayPort by remember(serviceSettings) { mutableStateOf(serviceSettings.relayPort.toString()) }
    var preferP2p by remember(serviceSettings) { mutableStateOf(serviceSettings.preferP2p) }
    var useTls by remember(serviceSettings) { mutableStateOf(serviceSettings.useTls) }
    var certFingerprint by remember(serviceSettings) { mutableStateOf(serviceSettings.certFingerprint) }
    var nameInput by remember(clientName) { mutableStateOf(clientName) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Controller Identity Card
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("本机控制端信息", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "当前 Android 客户端为纯远程控制端模式（不开放被控权限）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("控制端识别码", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = formatDeviceIdDisplay(localDeviceId),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = {
                        nameInput = it
                        onSaveClientName(it)
                    },
                    label = { Text("本机显示名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Nyan-Desk-Service Settings Card
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Nyan-Desk-Service 中继与打洞", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            text = rendezvousStatus.statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }

                OutlinedTextField(
                    value = serverHost,
                    onValueChange = { serverHost = it },
                    label = { Text("服务器 IP 或域名") },
                    placeholder = { Text("例如：192.168.1.50 或 desk.example.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = signalPort,
                        onValueChange = { signalPort = it.filter(Char::isDigit).take(5) },
                        label = { Text("信令端口") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = relayPort,
                        onValueChange = { relayPort = it.filter(Char::isDigit).take(5) },
                        label = { Text("中继端口") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = stunPrimary,
                        onValueChange = { stunPrimary = it.filter(Char::isDigit).take(5) },
                        label = { Text("STUN 主端口") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = stunSecondary,
                        onValueChange = { stunSecondary = it.filter(Char::isDigit).take(5) },
                        label = { Text("STUN 副端口") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("优先尝试 IPv6/IPv4 UDP P2P 打洞直连", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "优先直连公网 IPv6；超时或对称型 NAT 自动无缝切换加密中继",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = preferP2p, onCheckedChange = { preferP2p = it })
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启用信令 TLS 1.3 加密", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (rendezvousStatus.peerTlsFingerprint.isNotEmpty()) {
                                "已连接指纹：${rendezvousStatus.peerTlsFingerprint.take(23)}…"
                            } else {
                                "需服务端开启 --tls-self-signed 或配置 PEM 证书"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = useTls, onCheckedChange = { useTls = it })
                }

                if (useTls) {
                    OutlinedTextField(
                        value = certFingerprint,
                        onValueChange = { certFingerprint = it },
                        label = { Text("TLS 证书 SHA-256 指纹固定（可选）") },
                        placeholder = { Text("留空允许自签证书；填写 AA:BB:... 严格防劫持") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Button(
                    onClick = {
                        onSaveService(
                            ServiceSettings(
                                enabled = enabled,
                                serverHost = serverHost.trim(),
                                signalPort = signalPort.toIntOrNull() ?: ProtocolConstants.DEFAULT_SIGNAL_PORT,
                                stunPrimaryPort = stunPrimary.toIntOrNull() ?: ProtocolConstants.DEFAULT_STUN_PRIMARY_PORT,
                                stunSecondaryPort = stunSecondary.toIntOrNull() ?: ProtocolConstants.DEFAULT_STUN_SECONDARY_PORT,
                                relayPort = relayPort.toIntOrNull() ?: ProtocolConstants.DEFAULT_RELAY_PORT,
                                preferP2p = preferP2p,
                                useTls = useTls,
                                certFingerprint = certFingerprint.trim(),
                            ),
                        )
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Save, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("保存并应用服务配置")
                }

                // Member account entry inside settings (ONLY shown when Relay Service is configured)
                if (serviceSettings.isRelayConfigured) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("中继服务成员账号", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = if (serviceSettings.hasAccountSession) {
                                    "已登录普通成员：${serviceSettings.accountDisplayName.ifBlank { serviceSettings.accountUsername }} (@${serviceSettings.accountUsername})"
                                } else {
                                    "连接中继服务器必须登录普通成员账号（管理员仅限登录后台）"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        if (serviceSettings.hasAccountSession) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = onOpenAccountDialog) {
                                    Text("管理")
                                }
                                TextButton(onClick = onLogoutAccount) {
                                    Text("退出")
                                }
                            }
                        } else {
                            Button(onClick = onOpenAccountDialog) {
                                Text("登录")
                            }
                        }
                    }
                }
            }
        }

        // Video & Touch Preferences Card
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("画面解码与操控偏好", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = controlPrefs.autoSelectCodec,
                        onClick = { onSaveControlPrefs(controlPrefs.copy(autoSelectCodec = true)) },
                        label = { Text("自动优选") },
                    )
                    VideoCodecType.entries.forEach { codec ->
                        FilterChip(
                            selected = !controlPrefs.autoSelectCodec && controlPrefs.preferredCodec == codec,
                            onClick = {
                                onSaveControlPrefs(
                                    controlPrefs.copy(
                                        preferredCodec = codec,
                                        autoSelectCodec = false,
                                    ),
                                )
                            },
                            label = { Text(codec.label) },
                        )
                    }
                }

                Text(
                    text = "动态画质调节（弱网自动降画质保延时与帧率）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DynamicQualityMode.entries.forEach { mode ->
                        FilterChip(
                            selected = controlPrefs.dynamicQualityMode == mode,
                            onClick = { onSaveControlPrefs(controlPrefs.copy(dynamicQualityMode = mode)) },
                            label = { Text(mode.label) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(24, 30, 60, 90, 120).forEach { fps ->
                        FilterChip(
                            selected = controlPrefs.targetFps == fps,
                            onClick = { onSaveControlPrefs(controlPrefs.copy(targetFps = fps)) },
                            label = { Text("$fps FPS") },
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TouchControlMode.entries.forEach { tm ->
                        FilterChip(
                            selected = controlPrefs.touchMode == tm,
                            onClick = { onSaveControlPrefs(controlPrefs.copy(touchMode = tm)) },
                            leadingIcon = { Icon(Icons.Rounded.TouchApp, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text(tm.label) },
                        )
                    }
                }
                Text(
                    text = controlPrefs.touchMode.desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("接收远端音频（Opus / ADPCM）")
                    Switch(
                        checked = controlPrefs.audioEnabled,
                        onCheckedChange = { onSaveControlPrefs(controlPrefs.copy(audioEnabled = it)) },
                    )
                }

                if (controlPrefs.audioEnabled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (OpusAudioDecoder.isSupported()) {
                            FilterChip(
                                selected = controlPrefs.preferredAudioCodec == AudioCodecType.Opus,
                                onClick = { onSaveControlPrefs(controlPrefs.copy(preferredAudioCodec = AudioCodecType.Opus)) },
                                label = { Text("Opus 48 kbps (推荐)") },
                            )
                        }
                        FilterChip(
                            selected = controlPrefs.preferredAudioCodec == AudioCodecType.ImaAdpcm,
                            onClick = { onSaveControlPrefs(controlPrefs.copy(preferredAudioCodec = AudioCodecType.ImaAdpcm)) },
                            label = { Text("IMA-ADPCM (兼容)") },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("双向剪贴板同步")
                    Switch(
                        checked = controlPrefs.clipboardEnabled,
                        onCheckedChange = { onSaveControlPrefs(controlPrefs.copy(clipboardEnabled = it)) },
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("主机身份防劫持 (ECDSA-P256 TOFU)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "已记录 $trustedHostsCount 台受信任 Windows 主机指纹",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = onClearTrustedHosts,
                        enabled = trustedHostsCount > 0,
                    ) {
                        Text("清除信任")
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickPasswordDialog(
    title: String,
    subtitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var pw by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = pw,
                    onValueChange = { pw = it },
                    label = { Text("输入被控端密码") },
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(pw) },
                enabled = pw.isNotEmpty(),
            ) { Text("连接") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun MemberAccountDialog(
    serviceSettings: ServiceSettings,
    onDismiss: () -> Unit,
    onLogin: suspend (String, String) -> Result<com.nyandesk.android.network.AccountLoginResult>,
    onLogout: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var switchToLogin by remember { mutableStateOf(!serviceSettings.hasAccountSession) }
    var username by remember { mutableStateOf(serviceSettings.accountUsername) }
    var password by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        icon = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
        title = {
            Text(
                if (serviceSettings.hasAccountSession && !switchToLogin) {
                    "成员账号信息"
                } else {
                    "登录普通成员账号"
                },
            )
        },
        text = {
            if (serviceSettings.hasAccountSession && !switchToLogin) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = serviceSettings.accountDisplayName.ifBlank { serviceSettings.accountUsername },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "账号：@${serviceSettings.accountUsername}（普通成员）",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "中继服务：${serviceSettings.serverHost}:${serviceSettings.signalPort}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                errorText = null
                                password = ""
                                switchToLogin = true
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("切换账号")
                        }
                        OutlinedButton(
                            onClick = {
                                onLogout()
                                switchToLogin = true
                                password = ""
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("退出")
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "中继服务 ${serviceSettings.serverHost}:${serviceSettings.signalPort} · 仅支持普通成员账号登录（管理员仅限后台管理页面）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("普通成员用户名") },
                        leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("登录密码") },
                        leadingIcon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                        trailingIcon = {
                            IconButton(onClick = { showPass = !showPass }) {
                                Icon(
                                    if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = "切换密码可见",
                                )
                            }
                        },
                        visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    errorText?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (serviceSettings.hasAccountSession && !switchToLogin) {
                Button(onClick = onDismiss) { Text("完成") }
            } else {
                Button(
                    onClick = {
                        if (username.isBlank() || password.isEmpty()) {
                            errorText = "请输入用户名和密码"
                            return@Button
                        }
                        busy = true
                        errorText = null
                        scope.launch {
                            val res = onLogin(username.trim(), password)
                            busy = false
                            res.onFailure { e ->
                                errorText = e.message ?: "登录失败"
                            }
                        }
                    },
                    enabled = !busy && username.isNotBlank() && password.isNotEmpty(),
                ) {
                    Text(if (busy) "验证中…" else "登录")
                }
            }
        },
        dismissButton = {
            if (!serviceSettings.hasAccountSession || switchToLogin) {
                TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
            }
        },
    )
}

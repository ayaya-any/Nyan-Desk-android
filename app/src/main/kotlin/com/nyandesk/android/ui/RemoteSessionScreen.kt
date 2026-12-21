package com.nyandesk.android.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.nyandesk.android.core.AudioCodecType
import com.nyandesk.android.core.DynamicQualityMode
import com.nyandesk.android.core.MouseAction
import com.nyandesk.android.core.QualityPreset
import com.nyandesk.android.core.SpecialKeyAction
import com.nyandesk.android.core.TouchControlMode
import com.nyandesk.android.core.VideoCodecType
import com.nyandesk.android.core.WindowsKeyCodes
import com.nyandesk.android.media.OpusAudioDecoder
import com.nyandesk.android.network.SessionPhase
import java.util.Locale
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteSessionScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val activity = context as? Activity
    val sessionState by viewModel.sessionState.collectAsState()
    val tileBitmap by viewModel.tileBitmap.collectAsState()
    val stillOverlayBitmap by viewModel.stillOverlayBitmap.collectAsState()
    val controlPrefs by viewModel.controlPrefs.collectAsState()
    val fileBrowserState by viewModel.fileBrowserState.collectAsState()

    var toolbarExpanded by remember { mutableStateOf(true) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var showTextSender by remember { mutableStateOf(false) }
    var showQualitySheet by remember { mutableStateOf(false) }
    var showFileBrowser by remember { mutableStateOf(false) }
    var showMonitorMenu by remember { mutableStateOf(false) }
    var showDisconnectConfirm by remember { mutableStateOf(false) }
    var isLandscape by remember { mutableStateOf(false) }

    // Sticky modifiers for virtual Windows shortcut bar
    var stickyCtrl by remember { mutableStateOf(false) }
    var stickyAlt by remember { mutableStateOf(false) }
    var stickyShift by remember { mutableStateOf(false) }

    // Zoom & pan state + normalized cursor [0..1]
    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var cursorNormX by remember { mutableFloatStateOf(0.5f) }
    var cursorNormY by remember { mutableFloatStateOf(0.5f) }

    // Keep screen awake during remote control session and restore orientation + sticky modifiers on exit
    val latestStickyCtrl by rememberUpdatedState(stickyCtrl)
    val latestStickyAlt by rememberUpdatedState(stickyAlt)
    val latestStickyShift by rememberUpdatedState(stickyShift)
    LaunchedEffect(showTextSender, showFileBrowser, showDisconnectConfirm, showQualitySheet) {
        viewModel.localDialogOpen = showTextSender || showFileBrowser || showDisconnectConfirm || showQualitySheet
    }
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            viewModel.localDialogOpen = false
            if (latestStickyCtrl) viewModel.session.sendKey(WindowsKeyCodes.VK_CONTROL, false)
            if (latestStickyAlt) viewModel.session.sendKey(WindowsKeyCodes.VK_MENU, false)
            if (latestStickyShift) viewModel.session.sendKey(WindowsKeyCodes.VK_SHIFT, false)
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            viewModel.attachVideoSurface(null)
        }
    }

    BackHandler {
        if (showKeyboardBar) {
            showKeyboardBar = false
        } else if (sessionState.phase == SessionPhase.Connected) {
            showDisconnectConfirm = true
        } else {
            viewModel.leaveSession()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // 1. Remote Video Viewport + Gesture Controller
        if (sessionState.phase == SessionPhase.Connected) {
            val activeMon = sessionState.monitors.getOrNull(sessionState.activeMonitor)
            val videoW = sessionState.stats.videoWidth.takeIf { it > 0 } ?: (activeMon?.width?.takeIf { it > 0 } ?: 1920)
            val videoH = sessionState.stats.videoHeight.takeIf { it > 0 } ?: (activeMon?.height?.takeIf { it > 0 } ?: 1080)
            val aspectRatio = videoW.toFloat() / videoH.toFloat()
            val latestAspectRatio by rememberUpdatedState(aspectRatio)

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    // Omit videoW/videoH from pointerInput keys so ABR DRS resolution steps never
                    // cancel an active drag gesture mid-flight.
                    .pointerInput(controlPrefs.touchMode, zoom, panOffset) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            val downTime = System.currentTimeMillis()
                            var totalMove = 0f
                            var maxPointers = 1
                            var wheelAccum = 0f
                            var draggingLeft = false

                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val pressed = event.changes.filter { it.pressed }
                                    if (pressed.size > maxPointers) maxPointers = pressed.size

                                    if (pressed.isEmpty()) {
                                        val elapsed = System.currentTimeMillis() - downTime
                                        if (draggingLeft) {
                                            draggingLeft = false
                                            viewModel.session.sendMouse(MouseAction.LeftUp, cursorNormX.toDouble(), cursorNormY.toDouble())
                                        } else if (totalMove < 18f) {
                                            if (maxPointers >= 2) {
                                                // Two-finger tap -> Right click
                                                viewModel.session.sendMouse(MouseAction.RightDown, cursorNormX.toDouble(), cursorNormY.toDouble())
                                                viewModel.session.sendMouse(MouseAction.RightUp, cursorNormX.toDouble(), cursorNormY.toDouble())
                                            } else if (elapsed >= 420L) {
                                                // Long press -> Right click
                                                if (controlPrefs.touchMode == TouchControlMode.DirectTouch) {
                                                    val (nx, ny) = screenToVideoNorm(
                                                        pos = firstDown.position,
                                                        viewW = size.width.toFloat(),
                                                        viewH = size.height.toFloat(),
                                                        aspect = latestAspectRatio,
                                                        zoom = zoom,
                                                        pan = panOffset,
                                                    )
                                                    cursorNormX = nx
                                                    cursorNormY = ny
                                                }
                                                viewModel.session.sendMouse(MouseAction.RightDown, cursorNormX.toDouble(), cursorNormY.toDouble())
                                                viewModel.session.sendMouse(MouseAction.RightUp, cursorNormX.toDouble(), cursorNormY.toDouble())
                                            } else {
                                                // Single tap -> Left click
                                                if (controlPrefs.touchMode == TouchControlMode.DirectTouch) {
                                                    val (nx, ny) = screenToVideoNorm(
                                                        pos = firstDown.position,
                                                        viewW = size.width.toFloat(),
                                                        viewH = size.height.toFloat(),
                                                        aspect = latestAspectRatio,
                                                        zoom = zoom,
                                                        pan = panOffset,
                                                    )
                                                    cursorNormX = nx
                                                    cursorNormY = ny
                                                }
                                                viewModel.session.sendMouse(MouseAction.LeftDown, cursorNormX.toDouble(), cursorNormY.toDouble())
                                                viewModel.session.sendMouse(MouseAction.LeftUp, cursorNormX.toDouble(), cursorNormY.toDouble())
                                            }
                                        }
                                        break
                                    }

                                    if (pressed.size >= 2) {
                                        val zoomChange = event.calculateZoom()
                                        val panChange = event.calculatePan()
                                        val centroid = event.calculateCentroid()
                                        totalMove += panChange.getDistance()

                                        if (abs(zoomChange - 1f) > 0.015f || zoom > 1.02f) {
                                            val nextZoom = (zoom * zoomChange).coerceIn(1f, 4f)
                                            zoom = nextZoom
                                            if (nextZoom <= 1.02f) {
                                                zoom = 1f
                                                panOffset = Offset.Zero
                                            } else {
                                                val maxX = size.width * (nextZoom - 1f) / 2f
                                                val maxY = size.height * (nextZoom - 1f) / 2f
                                                panOffset = Offset(
                                                    x = (panOffset.x + panChange.x).coerceIn(-maxX, maxX),
                                                    y = (panOffset.y + panChange.y).coerceIn(-maxY, maxY),
                                                )
                                            }
                                        } else {
                                            // Two-finger vertical drag at 1x -> Mouse Wheel
                                            wheelAccum += panChange.y
                                            if (abs(wheelAccum) >= 18f) {
                                                val delta = if (wheelAccum > 0) 120 else -120
                                                wheelAccum = 0f
                                                val (nx, ny) = if (controlPrefs.touchMode == TouchControlMode.DirectTouch) {
                                                    screenToVideoNorm(centroid, size.width.toFloat(), size.height.toFloat(), latestAspectRatio, zoom, panOffset)
                                                } else {
                                                    cursorNormX to cursorNormY
                                                }
                                                viewModel.session.sendMouse(MouseAction.WheelVertical, nx.toDouble(), ny.toDouble(), delta)
                                            }
                                        }
                                        event.changes.forEach { it.consume() }
                                    } else {
                                        val ch = pressed.first()
                                        val delta = ch.position - ch.previousPosition
                                        totalMove += delta.getDistance()
                                        if (delta != Offset.Zero) {
                                            if (controlPrefs.touchMode == TouchControlMode.Trackpad) {
                                                val sensitivity = 1.35f / zoom
                                                cursorNormX = (cursorNormX + (delta.x / maxOf(1f, size.width.toFloat())) * sensitivity).coerceIn(0f, 1f)
                                                cursorNormY = (cursorNormY + (delta.y / maxOf(1f, size.height.toFloat())) * sensitivity).coerceIn(0f, 1f)
                                                if (!draggingLeft && (System.currentTimeMillis() - downTime) > 380L && totalMove < 32f) {
                                                    draggingLeft = true
                                                    viewModel.session.sendMouse(MouseAction.LeftDown, cursorNormX.toDouble(), cursorNormY.toDouble())
                                                } else {
                                                    viewModel.session.sendMouse(MouseAction.Move, cursorNormX.toDouble(), cursorNormY.toDouble())
                                                }
                                            } else {
                                                val (nx, ny) = screenToVideoNorm(
                                                    pos = ch.position,
                                                    viewW = size.width.toFloat(),
                                                    viewH = size.height.toFloat(),
                                                    aspect = latestAspectRatio,
                                                    zoom = zoom,
                                                    pan = panOffset,
                                                )
                                                cursorNormX = nx
                                                cursorNormY = ny
                                                if (!draggingLeft && totalMove > 14f) {
                                                    draggingLeft = true
                                                    viewModel.session.sendMouse(MouseAction.LeftDown, nx.toDouble(), ny.toDouble())
                                                } else {
                                                    viewModel.session.sendMouse(MouseAction.Move, nx.toDouble(), ny.toDouble())
                                                }
                                            }
                                            ch.consume()
                                        }
                                    }
                                }
                            } finally {
                                if (draggingLeft) {
                                    viewModel.session.sendMouse(MouseAction.LeftUp, cursorNormX.toDouble(), cursorNormY.toDouble())
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                val maxW = constraints.maxWidth.toFloat()
                val maxH = constraints.maxHeight.toFloat()
                val fittedW: Float
                val fittedH: Float
                if (maxW / maxH > aspectRatio) {
                    fittedH = maxH
                    fittedW = maxH * aspectRatio
                } else {
                    fittedW = maxW
                    fittedH = maxW / aspectRatio
                }
                val density = LocalDensity.current
                val widthDp = with(density) { fittedW.toDp() }
                val heightDp = with(density) { fittedH.toDp() }

                Box(
                    modifier = Modifier
                        .size(widthDp, heightDp)
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = panOffset.x
                            translationY = panOffset.y
                        },
                ) {
                    if (sessionState.activeVideoCodec.isHardwareStream) {
                        AndroidView(
                            factory = { ctx ->
                                SurfaceView(ctx).apply {
                                    holder.addCallback(
                                        object : SurfaceHolder.Callback {
                                            override fun surfaceCreated(holder: SurfaceHolder) {
                                                viewModel.attachVideoSurface(holder.surface)
                                            }

                                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                                viewModel.attachVideoSurface(holder.surface)
                                            }

                                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                                viewModel.attachVideoSurface(null)
                                            }
                                        },
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                        // Stage 2: Crisp 4:4:4 still-frame overlay directly over SurfaceView (zero flicker)
                        stillOverlayBitmap?.let { stillBmp ->
                            Image(
                                bitmap = stillBmp.asImageBitmap(),
                                contentDescription = "高清静止画面",
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    } else {
                        tileBitmap?.let { bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "远程桌面画面",
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    // Virtual cursor overlay in Trackpad mode
                    if (controlPrefs.touchMode == TouchControlMode.Trackpad) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val cx = cursorNormX * size.width
                            val cy = cursorNormY * size.height
                            drawCircle(
                                color = Color.White,
                                radius = 7.dp.toPx() / zoom,
                                center = Offset(cx, cy),
                            )
                            drawCircle(
                                color = Color(0xFF0B57D0),
                                radius = 7.dp.toPx() / zoom,
                                center = Offset(cx, cy),
                                style = Stroke(width = 2.2.dp.toPx() / zoom),
                            )
                        }
                    }
                }
            }

            // 2. Top Floating M3 Telemetry Pill & Expandable Toolbar
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .safeDrawingPadding()
                    .padding(top = 8.dp, start = 12.dp, end = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Surface(
                    onClick = { toolbarExpanded = !toolbarExpanded },
                    shape = RoundedCornerShape(999.dp),
                    color = Color(0xCC161B24),
                    contentColor = Color.White,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(Color(0xFF6DD58C), CircleShape),
                        )
                        Text(
                            text = sessionState.remoteHostName.ifBlank { "已连接" },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val transportBadge = if (sessionState.stats.udpFecActive) {
                            "${sessionState.stats.transportLabel}+FEC"
                        } else {
                            sessionState.stats.transportLabel
                        }
                        val codecBadge = if (sessionState.stats.stillFrameActive) {
                            "${sessionState.stats.codecName}+4:4:4"
                        } else {
                            sessionState.stats.codecName
                        }
                        val scaleBadge = if (sessionState.dynamicQualityMode != DynamicQualityMode.Off &&
                            sessionState.stats.renderScalePct < 98
                        ) {
                            " · 动态${sessionState.stats.renderScalePct}%"
                        } else {
                            ""
                        }
                        Text(
                            text = "$transportBadge · $codecBadge$scaleBadge · ${sessionState.stats.fps}fps · ${sessionState.stats.rttMs}ms · ${
                                String.format(Locale.US, "%.1f", sessionState.stats.mbps)
                            }Mbps",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFD3E3FD),
                        )
                    }
                }

                AnimatedVisibility(visible = toolbarExpanded) {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = Color(0xDE1A1F2B),
                        contentColor = Color.White,
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = {
                                    val next = if (controlPrefs.touchMode == TouchControlMode.Trackpad) {
                                        TouchControlMode.DirectTouch
                                    } else {
                                        TouchControlMode.Trackpad
                                    }
                                    viewModel.setTouchControlMode(next)
                                },
                            ) {
                                Icon(
                                    imageVector = if (controlPrefs.touchMode == TouchControlMode.Trackpad) {
                                        Icons.Rounded.Mouse
                                    } else {
                                        Icons.Rounded.TouchApp
                                    },
                                    contentDescription = "切换触控模式",
                                )
                            }

                            IconButton(onClick = { showKeyboardBar = !showKeyboardBar }) {
                                Icon(
                                    Icons.Rounded.Keyboard,
                                    contentDescription = "虚拟键盘与快捷键",
                                    tint = if (showKeyboardBar) Color(0xFFA8C7FA) else Color.White,
                                )
                            }

                            IconButton(
                                onClick = {
                                    isLandscape = !isLandscape
                                    activity?.requestedOrientation = if (isLandscape) {
                                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                    } else {
                                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                    }
                                },
                            ) {
                                Icon(Icons.Rounded.ScreenRotation, contentDescription = "横竖屏切换")
                            }

                            if (sessionState.monitors.size > 1) {
                                Box {
                                    IconButton(onClick = { showMonitorMenu = true }) {
                                        Icon(Icons.Rounded.Monitor, contentDescription = "切换显示器")
                                    }
                                    DropdownMenu(
                                        expanded = showMonitorMenu,
                                        onDismissRequest = { showMonitorMenu = false },
                                    ) {
                                        sessionState.monitors.forEach { mon ->
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        "显示器 ${mon.index + 1} (${mon.width}×${mon.height})" +
                                                            if (mon.index == sessionState.activeMonitor) " ✓" else "",
                                                    )
                                                },
                                                onClick = {
                                                    showMonitorMenu = false
                                                    viewModel.session.switchMonitor(mon.index)
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            IconButton(onClick = { showFileBrowser = true }) {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = "远程文件")
                            }

                            IconButton(onClick = { viewModel.session.pushLocalClipboard() }) {
                                Icon(Icons.Rounded.ContentPaste, contentDescription = "推送手机剪贴板")
                            }

                            IconButton(onClick = { viewModel.session.setAudioMuted(!sessionState.audioMuted) }) {
                                Icon(
                                    imageVector = if (sessionState.audioMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                    contentDescription = "静音切换",
                                )
                            }

                            IconButton(onClick = { showQualitySheet = true }) {
                                Icon(Icons.Rounded.Tune, contentDescription = "画质与编码设置")
                            }

                            IconButton(onClick = { showDisconnectConfirm = true }) {
                                Icon(Icons.Rounded.Close, contentDescription = "断开连接", tint = Color(0xFFF2B8B5))
                            }
                        }
                    }
                }
            }

            // 3. Bottom Virtual Windows Shortcut Bar
            AnimatedVisibility(
                visible = showKeyboardBar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .safeDrawingPadding()
                    .padding(bottom = 10.dp, start = 10.dp, end = 10.dp),
            ) {
                VirtualKeyboardBar(
                    stickyCtrl = stickyCtrl,
                    stickyAlt = stickyAlt,
                    stickyShift = stickyShift,
                    onToggleCtrl = {
                        stickyCtrl = !stickyCtrl
                        viewModel.session.sendKey(WindowsKeyCodes.VK_CONTROL, stickyCtrl)
                    },
                    onToggleAlt = {
                        stickyAlt = !stickyAlt
                        viewModel.session.sendKey(WindowsKeyCodes.VK_MENU, stickyAlt)
                    },
                    onToggleShift = {
                        stickyShift = !stickyShift
                        viewModel.session.sendKey(WindowsKeyCodes.VK_SHIFT, stickyShift)
                    },
                    onTapVk = { vk, ext -> viewModel.session.sendKeyTap(vk, ext) },
                    onCombo = { vks -> viewModel.session.sendKeyCombo(*vks) },
                    onSpecial = { action -> viewModel.session.sendSpecialAction(action) },
                    onOpenTextInput = { showTextSender = true },
                )
            }
        } else {
            // Connecting / Authenticating / Error / Disconnected Overlay
            SessionStatusOverlay(
                phase = sessionState.phase,
                statusText = sessionState.statusText,
                errorText = sessionState.errorText,
                onRetry = { viewModel.retryLastConnection() },
                onBack = { viewModel.leaveSession() },
            )
        }
    }

    // Text Input Dialog (supports Chinese via Clipboard+Ctrl+V and ASCII via VK)
    if (showTextSender) {
        var textToSend by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTextSender = false },
            title = { Text("向远端输入文本") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "英文与符号直接模拟按键，中文自动经剪贴板粘贴到远端焦点窗口。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = textToSend,
                        onValueChange = { textToSend = it },
                        label = { Text("输入要发送的内容") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.session.sendText(textToSend)
                        textToSend = ""
                        showTextSender = false
                    },
                    enabled = textToSend.isNotEmpty(),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("发送")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTextSender = false }) { Text("关闭") }
            },
        )
    }

    // Quality & Codec Live Sheet
    if (showQualitySheet) {
        ModalBottomSheet(onDismissRequest = { showQualitySheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("实时画面与操控调整", style = MaterialTheme.typography.titleLarge)

                if (sessionState.hostIdentityFingerprint.isNotEmpty()) {
                    Text(
                        text = "ECDSA-P256 TOFU 已验证 · ${sessionState.hostIdentityFingerprint.take(23)}…",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Text("视频编码", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = sessionState.autoSelectCodec,
                        onClick = { viewModel.session.setAutoSelectCodec(true) },
                        label = { Text("自动最优") },
                    )
                    VideoCodecType.entries
                        .filter { (sessionState.localDecodeCaps and it.capBit) != 0 }
                        .forEach { codec ->
                            FilterChip(
                                selected = !sessionState.autoSelectCodec && controlPrefs.preferredCodec == codec,
                                onClick = {
                                    viewModel.session.setAutoSelectCodec(false)
                                    viewModel.saveControlPreferences(controlPrefs.copy(preferredCodec = codec))
                                },
                                label = { Text(codec.label) },
                            )
                        }
                }

                Text("画质档位", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QualityPreset.entries.forEach { q ->
                        FilterChip(
                            selected = controlPrefs.qualityPreset == q,
                            onClick = { viewModel.saveControlPreferences(controlPrefs.copy(qualityPreset = q)) },
                            label = { Text(q.label) },
                        )
                    }
                }

                Text("动态画质调节（弱网保延时与帧率）", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DynamicQualityMode.entries.forEach { mode ->
                        FilterChip(
                            selected = sessionState.dynamicQualityMode == mode,
                            onClick = { viewModel.saveControlPreferences(controlPrefs.copy(dynamicQualityMode = mode)) },
                            label = { Text(mode.label) },
                        )
                    }
                }

                Text("帧率上限", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(24, 30, 60, 90, 120).forEach { fps ->
                        FilterChip(
                            selected = controlPrefs.targetFps == fps,
                            onClick = { viewModel.saveControlPreferences(controlPrefs.copy(targetFps = fps)) },
                            label = { Text("$fps FPS") },
                        )
                    }
                }

                Text("音频编码", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (OpusAudioDecoder.isSupported()) {
                        FilterChip(
                            selected = controlPrefs.preferredAudioCodec == AudioCodecType.Opus,
                            onClick = { viewModel.saveControlPreferences(controlPrefs.copy(preferredAudioCodec = AudioCodecType.Opus)) },
                            label = { Text("Opus 48k") },
                        )
                    }
                    FilterChip(
                        selected = controlPrefs.preferredAudioCodec == AudioCodecType.ImaAdpcm,
                        onClick = { viewModel.saveControlPreferences(controlPrefs.copy(preferredAudioCodec = AudioCodecType.ImaAdpcm)) },
                        label = { Text("IMA-ADPCM") },
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        onClick = {
                            zoom = 1f
                            panOffset = Offset.Zero
                            viewModel.session.requestKeyframe()
                            showQualitySheet = false
                        },
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("重置缩放并刷新画面")
                    }
                }
            }
        }
    }

    if (showFileBrowser) {
        FileBrowserSheet(
            state = fileBrowserState,
            controller = viewModel.session.fileBrowser(),
            onDismiss = { showFileBrowser = false },
        )
    }

    if (showDisconnectConfirm) {
        AlertDialog(
            onDismissRequest = { showDisconnectConfirm = false },
            title = { Text("断开远程连接？") },
            text = { Text("确定要结束当前与 ${sessionState.remoteHostName.ifBlank { "远端主机" }} 的远程控制会话吗？") },
            confirmButton = {
                Button(
                    onClick = {
                        showDisconnectConfirm = false
                        viewModel.leaveSession()
                    },
                ) { Text("断开") }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectConfirm = false }) { Text("继续控制") }
            },
        )
    }
}

@Composable
private fun VirtualKeyboardBar(
    stickyCtrl: Boolean,
    stickyAlt: Boolean,
    stickyShift: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onToggleShift: () -> Unit,
    onTapVk: (Int, Boolean) -> Unit,
    onCombo: (IntArray) -> Unit,
    onSpecial: (SpecialKeyAction) -> Unit,
    onOpenTextInput: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color(0xE8161B24),
        contentColor = Color.White,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                KeyChip("打字", highlighted = true, onClick = onOpenTextInput)
                KeyChip("Ctrl", highlighted = stickyCtrl, onClick = onToggleCtrl)
                KeyChip("Alt", highlighted = stickyAlt, onClick = onToggleAlt)
                KeyChip("Shift", highlighted = stickyShift, onClick = onToggleShift)
                KeyChip("Win") { onTapVk(WindowsKeyCodes.VK_LWIN, true) }
                KeyChip("Esc") { onTapVk(WindowsKeyCodes.VK_ESCAPE, false) }
                KeyChip("Tab") { onTapVk(WindowsKeyCodes.VK_TAB, false) }
                KeyChip("Enter") { onTapVk(WindowsKeyCodes.VK_RETURN, false) }
                KeyChip("退格") { onTapVk(WindowsKeyCodes.VK_BACK, false) }
                KeyChip("Del") { onTapVk(WindowsKeyCodes.VK_DELETE, true) }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                KeyChip("←") { onTapVk(WindowsKeyCodes.VK_LEFT, true) }
                KeyChip("↑") { onTapVk(WindowsKeyCodes.VK_UP, true) }
                KeyChip("↓") { onTapVk(WindowsKeyCodes.VK_DOWN, true) }
                KeyChip("→") { onTapVk(WindowsKeyCodes.VK_RIGHT, true) }
                KeyChip("Ctrl+C") { onCombo(intArrayOf(WindowsKeyCodes.VK_CONTROL, 'C'.code)) }
                KeyChip("Ctrl+V") { onCombo(intArrayOf(WindowsKeyCodes.VK_CONTROL, 'V'.code)) }
                KeyChip("Ctrl+Z") { onCombo(intArrayOf(WindowsKeyCodes.VK_CONTROL, 'Z'.code)) }
                KeyChip("Alt+Tab") { onSpecial(SpecialKeyAction.AltTab) }
                KeyChip("显示桌面") { onSpecial(SpecialKeyAction.ShowDesktop) }
                KeyChip("任务管理器") { onSpecial(SpecialKeyAction.TaskManager) }
                KeyChip("锁屏") { onSpecial(SpecialKeyAction.LockWorkstation) }
                KeyChip("Ctrl+Alt+Del") { onSpecial(SpecialKeyAction.CtrlAltDel) }
            }
        }
    }
}

@Composable
private fun KeyChip(
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (highlighted) Color(0xFF0B57D0) else Color(0xFF2B3242),
        contentColor = Color.White,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun SessionStatusOverlay(
    phase: SessionPhase,
    statusText: String,
    errorText: String?,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (phase == SessionPhase.Connecting || phase == SessionPhase.Authenticating) {
                CircularProgressIndicator(modifier = Modifier.size(44.dp))
                Text("正在建立安全远程会话", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("取消连接")
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = if (phase == SessionPhase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(48.dp),
                )
                Text(
                    text = if (phase == SessionPhase.Failed) "连接失败" else "会话已结束",
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = errorText ?: statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onBack) {
                        Text("返回首页")
                    }
                    Button(onClick = onRetry) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("重试连接")
                    }
                }
            }
        }
    }
}

private fun screenToVideoNorm(
    pos: Offset,
    viewW: Float,
    viewH: Float,
    aspect: Float,
    zoom: Float,
    pan: Offset,
): Pair<Float, Float> {
    if (viewW <= 0f || viewH <= 0f) return 0.5f to 0.5f
    val fittedW: Float
    val fittedH: Float
    if (viewW / viewH > aspect) {
        fittedH = viewH
        fittedW = viewH * aspect
    } else {
        fittedW = viewW
        fittedH = viewW / aspect
    }
    val cx = viewW / 2f + pan.x
    val cy = viewH / 2f + pan.y
    val scaledW = fittedW * zoom
    val scaledH = fittedH * zoom
    val left = cx - scaledW / 2f
    val top = cy - scaledH / 2f
    val nx = ((pos.x - left) / maxOf(1f, scaledW)).coerceIn(0f, 1f)
    val ny = ((pos.y - top) / maxOf(1f, scaledH)).coerceIn(0f, 1f)
    return nx to ny
}

package org.cosmicide.plugins.vnc.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.cosmicide.plugin.api.PluginSettings
import org.cosmicide.plugins.vnc.rfb.RfbClient
import org.cosmicide.plugins.vnc.rfb.X11Keysyms
import org.cosmicide.plugins.vnc.server.VncServerManager
import org.cosmicide.project.Project

@Composable
fun VncPreviewContent(
    project: Project,
    serverManager: VncServerManager,
    settings: PluginSettings? = null,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val port = remember(serverManager) { serverManager.currentPort() }
    val displayNum = remember(serverManager) { serverManager.currentDisplayNumber() }
    val clipboardSync = remember(settings) {
        settings?.getBoolean(VncServerManager.KEY_CLIPBOARD_SYNC, true) ?: true
    }
    var fitToScreen by remember(settings) {
        mutableStateOf((settings?.getString(VncServerManager.KEY_SCALING_MODE, "fit") ?: "fit") == "fit")
    }

    var vncConnected by remember { mutableStateOf(false) }
    var vncStatusMessage by remember { mutableStateOf("Connecting to X11 / VNC (:$displayNum)...") }
    var frameVersion by remember { mutableIntStateOf(0) }
    var currentBitmap by remember { mutableStateOf<Bitmap?>(null) }

    var rightClickMode by remember { mutableStateOf(false) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var showConsoleLogs by remember { mutableStateOf(false) }
    var keyInputText by remember { mutableStateOf("") }
    var ctrlHeld by remember { mutableStateOf(false) }
    var altHeld by remember { mutableStateOf(false) }
    var shiftHeld by remember { mutableStateOf(false) }
    val consoleLogs = remember { mutableStateListOf<String>() }

    fun appendLog(msg: String) {
        consoleLogs.add(msg)
        if (consoleLogs.size > 200) {
            consoleLogs.removeAt(0)
        }
    }

    val rfbClient = remember(port) {
        RfbClient(
            host = "127.0.0.1",
            port = port,
            onConnected = { w, h, _ ->
                vncConnected = true
                vncStatusMessage = "DISPLAY=:$displayNum (${w}×${h})"
            },
            onDisconnected = { reason ->
                vncConnected = false
                vncStatusMessage = reason ?: "Disconnected"
            },
            onFrameUpdated = { bm ->
                currentBitmap = bm
                frameVersion++
            },
            onServerCutText = { cutText ->
                if (clipboardSync && cutText.isNotEmpty()) {
                    clipboard.setText(AnnotatedString(cutText))
                }
            }
        )
    }

    LaunchedEffect(rfbClient) {
        serverManager.configureDisplayEnvironment()
        val isRunning = serverManager.isServerRunning(port = port)
        if (!isRunning) {
            appendLog("[VNC] Starting TigerVNC / Xvnc on DISPLAY=:$displayNum (port $port)...\n")
            val startResult = serverManager.startServer(project.root)
            if (startResult.isFailure) {
                val errMsg = startResult.exceptionOrNull()?.message ?: "Unknown error"
                appendLog("[VNC] Error: $errMsg\n")
                vncStatusMessage = "VNC server start failed — see Logs"
                return@LaunchedEffect
            }
        }
        appendLog("[VNC] DISPLAY=:$displayNum ready. Connecting RFB viewer...\n")
        rfbClient.start(scope)
    }

    DisposableEffect(rfbClient) {
        onDispose {
            if (ctrlHeld) rfbClient.sendKeyEvent(X11Keysyms.CONTROL_L, false)
            if (altHeld) rfbClient.sendKeyEvent(X11Keysyms.ALT_L, false)
            if (shiftHeld) rfbClient.sendKeyEvent(X11Keysyms.SHIFT_L, false)
            rfbClient.stop()
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            VncToolbar(
                vncConnected = vncConnected,
                vncStatusMessage = vncStatusMessage,
                rightClickMode = rightClickMode,
                fitToScreen = fitToScreen,
                showKeyboardBar = showKeyboardBar,
                showConsole = showConsoleLogs,
                onToggleRightClick = { rightClickMode = !rightClickMode },
                onToggleScaling = { fitToScreen = !fitToScreen },
                onToggleKeyboard = { showKeyboardBar = !showKeyboardBar },
                onToggleConsole = { showConsoleLogs = !showConsoleLogs },
                onPasteClipboard = {
                    val clip = clipboard.getText()?.text
                    if (!clip.isNullOrEmpty()) {
                        rfbClient.sendClientCutText(clip)
                    }
                },
                onReconnect = {
                    scope.launch {
                        rfbClient.stop()
                        serverManager.startServer(project.root)
                        rfbClient.start(scope)
                    }
                },
                onRestartServer = {
                    scope.launch {
                        appendLog("[VNC] Restarting Xvnc server on :$displayNum...\n")
                        rfbClient.stop()
                        serverManager.stopServer(project.root)
                        delay(400)
                        val res = serverManager.startServer(project.root)
                        if (res.isFailure) {
                            appendLog("[VNC] Error: ${res.exceptionOrNull()?.message}\n")
                        } else {
                            appendLog("[VNC] Server restarted on DISPLAY=:$displayNum\n")
                            rfbClient.start(scope)
                        }
                    }
                }
            )

            if (showKeyboardBar) {
                VncKeyboardBar(
                    text = keyInputText,
                    ctrlHeld = ctrlHeld,
                    altHeld = altHeld,
                    shiftHeld = shiftHeld,
                    onTextChange = { keyInputText = it },
                    onSendText = {
                        if (keyInputText.isNotEmpty()) {
                            rfbClient.sendText(keyInputText)
                            keyInputText = ""
                        }
                    },
                    onToggleCtrl = {
                        ctrlHeld = !ctrlHeld
                        rfbClient.sendKeyEvent(X11Keysyms.CONTROL_L, ctrlHeld)
                    },
                    onToggleAlt = {
                        altHeld = !altHeld
                        rfbClient.sendKeyEvent(X11Keysyms.ALT_L, altHeld)
                    },
                    onToggleShift = {
                        shiftHeld = !shiftHeld
                        rfbClient.sendKeyEvent(X11Keysyms.SHIFT_L, shiftHeld)
                    },
                    onSendKey = { keysym -> rfbClient.sendKeyStroke(keysym) },
                    onSendCtrlC = {
                        rfbClient.sendKeyEvent(X11Keysyms.CONTROL_L, down = true)
                        rfbClient.sendKeyStroke('c'.code)
                        rfbClient.sendKeyEvent(X11Keysyms.CONTROL_L, down = false)
                    },
                    onScrollUp = {
                        rfbClient.sendPointerEvent(rfbClient.width / 2, rfbClient.height / 2, buttonMask = 8)
                        rfbClient.sendPointerEvent(rfbClient.width / 2, rfbClient.height / 2, buttonMask = 0)
                    },
                    onScrollDown = {
                        rfbClient.sendPointerEvent(rfbClient.width / 2, rfbClient.height / 2, buttonMask = 16)
                        rfbClient.sendPointerEvent(rfbClient.width / 2, rfbClient.height / 2, buttonMask = 0)
                    }
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                val bm = currentBitmap
                if (bm != null && !bm.isRecycled && vncConnected) {
                    VncCanvas(
                        bitmap = bm,
                        frameVersion = frameVersion,
                        rightClickMode = rightClickMode,
                        fitToScreen = fitToScreen,
                        onPointerEvent = { x, y, mask ->
                            rfbClient.sendPointerEvent(x, y, mask)
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(text = vncStatusMessage, color = Color.White, fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Run any GUI app using the IDE Run button or terminal (DISPLAY=:$displayNum)",
                            color = Color.LightGray,
                            fontSize = 12.sp
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    serverManager.startServer(project.root)
                                    rfbClient.start(scope)
                                }
                            }
                        ) {
                            Text("Reconnect VNC", color = Color.White)
                        }
                    }
                }
            }

            if (showConsoleLogs) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    val logScroll = rememberScrollState()
                    LaunchedEffect(consoleLogs.size) {
                        logScroll.animateScrollTo(logScroll.maxValue)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp)
                            .verticalScroll(logScroll)
                    ) {
                        Text(
                            text = if (consoleLogs.isEmpty()) {
                                "[VNC] DISPLAY=:$displayNum is configured for all IDE Run commands and terminals.\n"
                            } else {
                                consoleLogs.joinToString("")
                            },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VncToolbar(
    vncConnected: Boolean,
    vncStatusMessage: String,
    rightClickMode: Boolean,
    fitToScreen: Boolean,
    showKeyboardBar: Boolean,
    showConsole: Boolean,
    onToggleRightClick: () -> Unit,
    onToggleScaling: () -> Unit,
    onToggleKeyboard: () -> Unit,
    onToggleConsole: () -> Unit,
    onPasteClipboard: () -> Unit,
    onReconnect: () -> Unit,
    onRestartServer: () -> Unit
) {
    val scrollState = rememberScrollState()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(
                        color = if (vncConnected) Color(0xFF2E7D32) else Color(0xFFD32F2F),
                        shape = CircleShape
                    )
            )
            Text(
                text = vncStatusMessage,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            FilterChip(
                selected = rightClickMode,
                onClick = onToggleRightClick,
                label = { Text(if (rightClickMode) "Right Click" else "Left Click", fontSize = 11.sp) }
            )
            FilterChip(
                selected = !fitToScreen,
                onClick = onToggleScaling,
                label = { Text(if (fitToScreen) "Fit" else "1:1", fontSize = 11.sp) }
            )
            FilledTonalButton(onClick = onToggleKeyboard) {
                Text(if (showKeyboardBar) "Hide Keys" else "Keys", fontSize = 11.sp)
            }
            OutlinedButton(onClick = onPasteClipboard) {
                Text("Paste", fontSize = 11.sp)
            }
            FilledTonalButton(onClick = onToggleConsole) {
                Text(if (showConsole) "Hide Log" else "Logs", fontSize = 11.sp)
            }
            OutlinedButton(onClick = onReconnect) {
                Text("Reconnect", fontSize = 11.sp)
            }
            OutlinedButton(onClick = onRestartServer) {
                Text("Reset VNC", fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun VncCanvas(
    bitmap: Bitmap,
    frameVersion: Int,
    rightClickMode: Boolean,
    fitToScreen: Boolean,
    onPointerEvent: (x: Int, y: Int, buttonMask: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(bitmap, frameVersion) { bitmap.asImageBitmap() }

    Canvas(
        modifier = modifier
            .pointerInput(bitmap, rightClickMode, fitToScreen) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val bw = bitmap.width.toFloat()
                    val bh = bitmap.height.toFloat()
                    if (bw <= 0 || bh <= 0) return@awaitEachGesture

                    val canvasW = size.width.toFloat()
                    val canvasH = size.height.toFloat()
                    val scale = if (fitToScreen) minOf(canvasW / bw, canvasH / bh) else 1f
                    val rw = bw * scale
                    val rh = bh * scale
                    val ox = (canvasW - rw) / 2f
                    val oy = (canvasH - rh) / 2f
                    val activeMask = if (rightClickMode) 4 else 1

                    fun mapCoords(pos: Offset): Pair<Int, Int> {
                        val vx = ((pos.x - ox) / scale).toInt().coerceIn(0, bitmap.width - 1)
                        val vy = ((pos.y - oy) / scale).toInt().coerceIn(0, bitmap.height - 1)
                        return Pair(vx, vy)
                    }

                    val (vx, vy) = mapCoords(down.position)
                    onPointerEvent(vx, vy, activeMask)
                    var lastSentMs = System.currentTimeMillis()

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull() ?: break
                        if (change.pressed) {
                            val now = System.currentTimeMillis()
                            if (now - lastSentMs >= 16L) {
                                lastSentMs = now
                                val (cx, cy) = mapCoords(change.position)
                                onPointerEvent(cx, cy, activeMask)
                            }
                            change.consume()
                        } else {
                            val (ux, uy) = mapCoords(change.position)
                            onPointerEvent(ux, uy, 0)
                            change.consume()
                            break
                        }
                    }
                }
            }
    ) {
        if (frameVersion < 0) return@Canvas
        val bw = imageBitmap.width.toFloat()
        val bh = imageBitmap.height.toFloat()
        if (bw > 0 && bh > 0) {
            val scale = if (fitToScreen) minOf(size.width / bw, size.height / bh) else 1f
            val rw = (bw * scale).toInt()
            val rh = (bh * scale).toInt()
            val ox = ((size.width - rw) / 2f).toInt()
            val oy = ((size.height - rh) / 2f).toInt()
            drawImage(
                image = imageBitmap,
                dstOffset = IntOffset(ox, oy),
                dstSize = IntSize(rw, rh)
            )
        }
    }
}

@Composable
private fun VncKeyboardBar(
    text: String,
    ctrlHeld: Boolean,
    altHeld: Boolean,
    shiftHeld: Boolean,
    onTextChange: (String) -> Unit,
    onSendText: () -> Unit,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onToggleShift: () -> Unit,
    onSendKey: (Int) -> Unit,
    onSendCtrlC: () -> Unit,
    onScrollUp: () -> Unit,
    onScrollDown: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = onTextChange,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Type text to send to X11 window...", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSendText() })
                )
                Spacer(modifier = Modifier.width(6.dp))
                Button(onClick = onSendText) { Text("Send", fontSize = 12.sp) }
            }

            val keyScroll = rememberScrollState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(keyScroll)
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(selected = ctrlHeld, onClick = onToggleCtrl, label = { Text("Ctrl", fontSize = 11.sp) })
                FilterChip(selected = altHeld, onClick = onToggleAlt, label = { Text("Alt", fontSize = 11.sp) })
                FilterChip(selected = shiftHeld, onClick = onToggleShift, label = { Text("Shift", fontSize = 11.sp) })
                KeyButton("Esc") { onSendKey(X11Keysyms.ESCAPE) }
                KeyButton("Tab") { onSendKey(X11Keysyms.TAB) }
                KeyButton("Enter") { onSendKey(X11Keysyms.RETURN) }
                KeyButton("Bksp") { onSendKey(X11Keysyms.BACKSPACE) }
                KeyButton("Del") { onSendKey(X11Keysyms.DELETE) }
                KeyButton("Space") { onSendKey(X11Keysyms.SPACE) }
                KeyButton("Ctrl+C") { onSendCtrlC() }
                KeyButton("↑") { onSendKey(X11Keysyms.UP) }
                KeyButton("↓") { onSendKey(X11Keysyms.DOWN) }
                KeyButton("←") { onSendKey(X11Keysyms.LEFT) }
                KeyButton("→") { onSendKey(X11Keysyms.RIGHT) }
                KeyButton("Scroll ↑") { onScrollUp() }
                KeyButton("Scroll ↓") { onScrollDown() }
            }
        }
    }
}

@Composable
private fun KeyButton(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

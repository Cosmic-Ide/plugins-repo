package org.cosmicide.plugins.vnc.rfb

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

class RfbClient(
    val host: String = "127.0.0.1",
    val port: Int = 5901,
    private val onConnected: (width: Int, height: Int, desktopName: String) -> Unit,
    private val onDisconnected: (reason: String?) -> Unit,
    private val onFrameUpdated: (Bitmap) -> Unit
) {

    private val isRunning = AtomicBoolean(false)
    private var clientJob: Job? = null
    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null

    @Volatile
    var width: Int = 0
        private set

    @Volatile
    var height: Int = 0
        private set

    @Volatile
    var desktopName: String = ""
        private set

    @Volatile
    var bitmap: Bitmap? = null
        private set

    private var pixelBuffer: IntArray = IntArray(0)
    private val updateRequested = AtomicBoolean(false)

    fun isConnected(): Boolean = isRunning.get() && socket?.isConnected == true

    fun start(scope: CoroutineScope) {
        if (!isRunning.compareAndSet(false, true)) return
        clientJob = scope.launch(Dispatchers.IO) {
            runClientLoop()
        }
    }

    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        clientJob?.cancel()
        clientJob = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        outStream = null
        onDisconnected(null)
    }

    private suspend fun runClientLoop() {
        var retryCount = 0
        while (isRunning.get()) {
            try {
                connectAndHandle()
                retryCount = 0
            } catch (e: Exception) {
                if (!isRunning.get()) break
                val message = e.message ?: e.javaClass.simpleName
                onDisconnected("Connection error: $message")
                retryCount++
                val backoff = (retryCount * 1000L).coerceAtMost(5000L)
                delay(backoff)
            }
        }
    }

    @Throws(IOException::class)
    private fun connectAndHandle() {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 5000)
        socket = s

        val rawIn = BufferedInputStream(s.getInputStream(), 64 * 1024)
        val rawOut = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
        val inStream = DataInputStream(rawIn)
        val out = DataOutputStream(rawOut)
        outStream = out

        // 1. Protocol Version Handshake
        // Server sends: "RFB 003.008\n" (12 bytes)
        val versionBuf = ByteArray(12)
        inStream.readFully(versionBuf)
        val serverVersionStr = String(versionBuf)
        // Reply with RFB 003.008
        val clientVersion = "RFB 003.008\n".toByteArray(Charsets.US_ASCII)
        out.write(clientVersion)
        out.flush()

        // 2. Security Handshake
        val numSecurityTypes = inStream.readUnsignedByte()
        if (numSecurityTypes == 0) {
            val reasonLen = inStream.readInt()
            val reasonBytes = ByteArray(reasonLen)
            inStream.readFully(reasonBytes)
            throw IOException("VNC connection rejected: " + String(reasonBytes))
        }

        val securityTypes = ByteArray(numSecurityTypes)
        inStream.readFully(securityTypes)

        // Find None (type 1)
        var selectedType: Byte = 1
        var foundNone = false
        for (st in securityTypes) {
            if (st.toInt() == 1) {
                foundNone = true
                selectedType = 1
                break
            }
        }
        if (!foundNone) {
            // If None is not offered, try the first supported
            selectedType = securityTypes[0]
        }
        out.writeByte(selectedType.toInt())
        out.flush()

        // In RFB 3.8, even for SecurityType None (1), server sends SecurityResult (4 bytes)
        val securityResult = inStream.readInt()
        if (securityResult != 0) {
            val reasonLen = inStream.readInt()
            val reasonBytes = ByteArray(reasonLen)
            inStream.readFully(reasonBytes)
            throw IOException("Auth failed: " + String(reasonBytes))
        }

        // 3. ClientInit (shared-flag = 1)
        out.writeByte(1)
        out.flush()

        // 4. ServerInit
        val fbWidth = inStream.readUnsignedShort()
        val fbHeight = inStream.readUnsignedShort()

        // Pixel Format (16 bytes)
        val bpp = inStream.readUnsignedByte() // bits-per-pixel
        val depth = inStream.readUnsignedByte()
        val bigEndian = inStream.readUnsignedByte()
        val trueColor = inStream.readUnsignedByte()
        val redMax = inStream.readUnsignedShort()
        val greenMax = inStream.readUnsignedShort()
        val blueMax = inStream.readUnsignedShort()
        val redShift = inStream.readUnsignedByte()
        val greenShift = inStream.readUnsignedByte()
        val blueShift = inStream.readUnsignedByte()
        inStream.skipBytes(3) // padding

        val nameLen = inStream.readInt()
        val nameBytes = ByteArray(nameLen)
        inStream.readFully(nameBytes)
        val serverDesktopName = String(nameBytes)

        initFramebuffer(fbWidth, fbHeight, serverDesktopName)

        // 5. Send SetPixelFormat: standard 32-bit ARGB little-endian
        // Message Type 0 = SetPixelFormat
        // 3 bytes padding
        // 16 bytes pixel format
        out.writeByte(0) // type
        out.writeByte(0) // padding
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(32) // bits-per-pixel
        out.writeByte(24) // depth
        out.writeByte(0)  // big-endian = false (little-endian: B, G, R, X)
        out.writeByte(1)  // true-color = true
        out.writeShort(255) // red-max
        out.writeShort(255) // green-max
        out.writeShort(255) // blue-max
        out.writeByte(16) // red-shift
        out.writeByte(8)  // green-shift
        out.writeByte(0)  // blue-shift
        out.writeByte(0)  // padding 3 bytes
        out.writeByte(0)
        out.writeByte(0)

        // 6. Send SetEncodings: Raw (0) and DesktopSize (-223)
        // Message Type 2 = SetEncodings
        // 1 byte padding
        // 2 bytes count (2)
        // 4 bytes encoding 0 (Raw)
        // 4 bytes encoding -223 (DesktopSize)
        out.writeByte(2)
        out.writeByte(0)
        out.writeShort(2)
        out.writeInt(0)    // Raw
        out.writeInt(-223) // DesktopSize
        out.flush()

        // 7. Initial full framebuffer update request
        requestUpdateInternal(out, incremental = false, 0, 0, fbWidth, fbHeight)

        // 8. Server message loop
        val rawBuffer = ByteArray(4096 * 4)
        while (isRunning.get() && !s.isClosed) {
            val messageType = inStream.readUnsignedByte()
            when (messageType) {
                0 -> {
                    // FramebufferUpdate
                    inStream.readByte() // padding
                    val numRects = inStream.readUnsignedShort()
                    for (i in 0 until numRects) {
                        val rx = inStream.readUnsignedShort()
                        val ry = inStream.readUnsignedShort()
                        val rw = inStream.readUnsignedShort()
                        val rh = inStream.readUnsignedShort()
                        val encoding = inStream.readInt()

                        when (encoding) {
                            0 -> {
                                // Raw Encoding: rw * rh pixels, each 4 bytes (32-bit)
                                decodeRawRect(inStream, rx, ry, rw, rh)
                            }

                            -223 -> {
                                // DesktopSize pseudo-encoding: rx=0, ry=0, rw=newWidth, rh=newHeight
                                initFramebuffer(rw, rh, desktopName)
                            }

                            else -> {
                                throw IOException("Unsupported RFB encoding: $encoding")
                            }
                        }
                    }

                    // Render updated frame
                    val currentBm = bitmap
                    if (currentBm != null) {
                        onFrameUpdated(currentBm)
                    }

                    // Immediately request the next incremental update
                    updateRequested.set(false)
                    requestUpdateInternal(out, incremental = true, 0, 0, width, height)
                }

                1 -> {
                    // SetColourMapEntries
                    inStream.readByte() // padding
                    val firstColour = inStream.readUnsignedShort()
                    val nColours = inStream.readUnsignedShort()
                    inStream.skipBytes(nColours * 6)
                }

                2 -> {
                    // Bell
                    // Audible beep ignored
                }

                3 -> {
                    // ServerCutText
                    inStream.skipBytes(3) // padding
                    val len = inStream.readInt()
                    val textBytes = ByteArray(len)
                    inStream.readFully(textBytes)
                }

                else -> {
                    throw IOException("Unknown RFB message type from server: $messageType")
                }
            }
        }
    }

    @Synchronized
    private fun initFramebuffer(newWidth: Int, newHeight: Int, name: String) {
        if (newWidth <= 0 || newHeight <= 0) return
        width = newWidth
        height = newHeight
        desktopName = name

        pixelBuffer = IntArray(newWidth * newHeight)
        bitmap = Bitmap.createBitmap(newWidth, newHeight, Bitmap.Config.ARGB_8888)
        onConnected(newWidth, newHeight, name)
    }

    private fun decodeRawRect(inStream: DataInputStream, rx: Int, ry: Int, rw: Int, rh: Int) {
        val totalPixels = rw * rh
        val totalBytes = totalPixels * 4
        val tempBytes = ByteArray(totalBytes)
        inStream.readFully(tempBytes)

        val targetBm = bitmap ?: return
        val byteBuffer = ByteBuffer.wrap(tempBytes).order(ByteOrder.LITTLE_ENDIAN)
        val rectPixels = IntArray(totalPixels)

        for (i in 0 until totalPixels) {
            // Since we configured little-endian with B=0, G=8, R=16:
            // byte 0 = B, byte 1 = G, byte 2 = R, byte 3 = X
            val b = tempBytes[i * 4].toInt() and 0xFF
            val g = tempBytes[i * 4 + 1].toInt() and 0xFF
            val r = tempBytes[i * 4 + 2].toInt() and 0xFF
            // Android ARGB_8888 color: 0xFF000000 or (r shl 16) or (g shl 8) or b
            rectPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // Apply pixels to target Bitmap
        try {
            targetBm.setPixels(rectPixels, 0, rw, rx, ry, rw, rh)
        } catch (_: Exception) {
            // Ignore boundary errors during dynamic resize
        }
    }

    private fun requestUpdateInternal(
        out: DataOutputStream,
        incremental: Boolean,
        x: Int,
        y: Int,
        w: Int,
        h: Int
    ) {
        try {
            out.writeByte(3) // FramebufferUpdateRequest
            out.writeByte(if (incremental) 1 else 0)
            out.writeShort(x)
            out.writeShort(y)
            out.writeShort(w)
            out.writeShort(h)
            out.flush()
        } catch (_: Exception) {
        }
    }

    fun requestUpdate(incremental: Boolean = true) {
        val out = outStream ?: return
        requestUpdateInternal(out, incremental, 0, 0, width, height)
    }

    fun sendPointerEvent(x: Int, y: Int, buttonMask: Int) {
        val out = outStream ?: return
        try {
            synchronized(out) {
                out.writeByte(5) // PointerEvent
                out.writeByte(buttonMask and 0xFF)
                out.writeShort(x.coerceIn(0, (width - 1).coerceAtLeast(0)))
                out.writeShort(y.coerceIn(0, (height - 1).coerceAtLeast(0)))
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    fun sendKeyEvent(keysym: Int, down: Boolean) {
        val out = outStream ?: return
        try {
            synchronized(out) {
                out.writeByte(4) // KeyEvent
                out.writeByte(if (down) 1 else 0)
                out.writeShort(0) // padding
                out.writeInt(keysym)
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    fun sendKeyStroke(keysym: Int) {
        sendKeyEvent(keysym, down = true)
        sendKeyEvent(keysym, down = false)
    }

    fun sendText(text: String) {
        for (ch in text) {
            val keysym = when (ch) {
                '\n', '\r' -> 0xFF0D // Return
                '\b' -> 0xFF08       // BackSpace
                '\t' -> 0xFF09       // Tab
                else -> ch.code      // ISO Latin-1 / Unicode maps 1:1 for 0x20..0x7E
            }
            sendKeyStroke(keysym)
        }
    }
}

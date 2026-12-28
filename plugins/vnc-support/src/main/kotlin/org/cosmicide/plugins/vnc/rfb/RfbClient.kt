package org.cosmicide.plugins.vnc.rfb

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class RfbClient(
    val host: String = "127.0.0.1",
    val port: Int = 5901,
    private val onConnected: (width: Int, height: Int, desktopName: String) -> Unit,
    private val onDisconnected: (reason: String?) -> Unit,
    private val onFrameUpdated: (Bitmap) -> Unit,
    private val onServerCutText: (String) -> Unit = {}
) {

    private sealed interface OutboundPacket {
        data class Pointer(val x: Int, val y: Int, val mask: Int) : OutboundPacket
        data class Key(val keysym: Int, val down: Boolean) : OutboundPacket
        data class KeyStroke(val keysym: Int) : OutboundPacket
        data class Text(val text: String) : OutboundPacket
        data class UpdateRequest(val incremental: Boolean, val x: Int, val y: Int, val w: Int, val h: Int) : OutboundPacket
        data class ClientCutText(val text: String) : OutboundPacket
    }

    private val isRunning = AtomicBoolean(false)
    private var readerJob: Job? = null
    private var writerJob: Job? = null
    private var outboundChannel: Channel<OutboundPacket>? = null
    private var scopeRef: CoroutineScope? = null

    @Volatile
    private var socket: Socket? = null

    @Volatile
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

    // Reusable scratch buffers to avoid per-rect allocations on every frame
    private var scratchBytes: ByteArray = ByteArray(0)
    private var scratchPixels: IntArray = IntArray(0)

    fun isConnected(): Boolean = isRunning.get() && socket?.isConnected == true

    fun start(scope: CoroutineScope) {
        if (!isRunning.compareAndSet(false, true)) return
        scopeRef = scope
        val channel = Channel<OutboundPacket>(Channel.UNLIMITED)
        outboundChannel = channel
        writerJob = scope.launch(Dispatchers.IO) {
            for (packet in channel) {
                val out = outStream ?: continue
                runCatching {
                    synchronized(out) {
                        when (packet) {
                            is OutboundPacket.Pointer -> {
                                out.writeByte(5)
                                out.writeByte(packet.mask and 0xFF)
                                out.writeShort(packet.x.coerceIn(0, (width - 1).coerceAtLeast(0)))
                                out.writeShort(packet.y.coerceIn(0, (height - 1).coerceAtLeast(0)))
                                out.flush()
                            }
                            is OutboundPacket.Key -> {
                                writeKeyEvent(out, packet.keysym, packet.down)
                                out.flush()
                            }
                            is OutboundPacket.KeyStroke -> {
                                writeKeyEvent(out, packet.keysym, true)
                                writeKeyEvent(out, packet.keysym, false)
                                out.flush()
                            }
                            is OutboundPacket.Text -> {
                                for (ch in packet.text) {
                                    val keysym = encodeUnicodeKeysym(ch)
                                    writeKeyEvent(out, keysym, true)
                                    writeKeyEvent(out, keysym, false)
                                }
                                out.flush()
                            }
                            is OutboundPacket.UpdateRequest -> {
                                out.writeByte(3)
                                out.writeByte(if (packet.incremental) 1 else 0)
                                out.writeShort(packet.x)
                                out.writeShort(packet.y)
                                out.writeShort(packet.w)
                                out.writeShort(packet.h)
                                out.flush()
                            }
                            is OutboundPacket.ClientCutText -> {
                                val bytes = packet.text.toByteArray(StandardCharsets.ISO_8859_1)
                                out.writeByte(6)
                                out.writeByte(0)
                                out.writeByte(0)
                                out.writeByte(0)
                                out.writeInt(bytes.size)
                                out.write(bytes)
                                out.flush()
                            }
                        }
                    }
                }
            }
        }
        readerJob = scope.launch(Dispatchers.IO) {
            runClientLoop()
        }
    }

    private fun writeKeyEvent(out: DataOutputStream, keysym: Int, down: Boolean) {
        out.writeByte(4)
        out.writeByte(if (down) 1 else 0)
        out.writeShort(0)
        out.writeInt(keysym)
    }

    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        outboundChannel?.close()
        outboundChannel = null
        writerJob?.cancel()
        writerJob = null
        readerJob?.cancel()
        readerJob = null
        runCatching { outStream?.close() }
        runCatching { socket?.close() }
        outStream = null
        socket = null
        val scope = scopeRef
        scopeRef = null
        if (scope != null) {
            scope.launch(Dispatchers.Main) { onDisconnected(null) }
        } else {
            onDisconnected(null)
        }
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
                withContext(Dispatchers.Main) {
                    if (isRunning.get()) onDisconnected("Connection error: $message")
                }
                retryCount++
                val backoff = (retryCount * 1000L).coerceAtMost(5000L)
                delay(backoff)
            }
        }
    }

    @Throws(IOException::class)
    private suspend fun connectAndHandle() {
        val s = Socket()
        var inStream: DataInputStream? = null
        var out: DataOutputStream? = null
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 5000)
            socket = s

            inStream = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
            out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 16 * 1024))
            outStream = out

            val versionBuf = ByteArray(12)
            inStream.readFully(versionBuf)
            out.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
            out.flush()

            val numSecurityTypes = inStream.readUnsignedByte()
            if (numSecurityTypes == 0) {
                val reasonLen = inStream.readInt().coerceIn(0, MAX_TEXT_BYTES)
                val reasonBytes = ByteArray(reasonLen)
                inStream.readFully(reasonBytes)
                throw IOException("VNC connection rejected: " + String(reasonBytes))
            }

            val securityTypes = ByteArray(numSecurityTypes)
            inStream.readFully(securityTypes)
            if (securityTypes.none { it.toInt() == 1 }) {
                throw IOException("VNC server does not offer SecurityType None (1)")
            }
            out.writeByte(1)
            out.flush()

            val securityResult = inStream.readInt()
            if (securityResult != 0) {
                val reasonLen = inStream.readInt().coerceIn(0, MAX_TEXT_BYTES)
                val reasonBytes = ByteArray(reasonLen)
                inStream.readFully(reasonBytes)
                throw IOException("Auth failed: " + String(reasonBytes))
            }

            // ClientInit (shared = 1)
            out.writeByte(1)
            out.flush()

            val fbWidth = inStream.readUnsignedShort()
            val fbHeight = inStream.readUnsignedShort()
            inStream.skipBytes(16) // Server PixelFormat

            val nameLen = inStream.readInt().coerceIn(0, MAX_TEXT_BYTES)
            val nameBytes = ByteArray(nameLen)
            inStream.readFully(nameBytes)
            val serverDesktopName = String(nameBytes)

            initFramebuffer(fbWidth, fbHeight, serverDesktopName)

            // SetPixelFormat: 32-bit little-endian BGRX
            out.writeByte(0)
            out.writeByte(0); out.writeByte(0); out.writeByte(0)
            out.writeByte(32)
            out.writeByte(24)
            out.writeByte(0)
            out.writeByte(1)
            out.writeShort(255)
            out.writeShort(255)
            out.writeShort(255)
            out.writeByte(16)
            out.writeByte(8)
            out.writeByte(0)
            out.writeByte(0); out.writeByte(0); out.writeByte(0)

            // SetEncodings: CopyRect (1), Raw (0), DesktopSize (-223)
            out.writeByte(2)
            out.writeByte(0)
            out.writeShort(3)
            out.writeInt(1)    // CopyRect
            out.writeInt(0)    // Raw
            out.writeInt(-223) // DesktopSize
            out.flush()

            requestUpdateInternal(out, incremental = false, 0, 0, fbWidth, fbHeight)

            while (isRunning.get() && !s.isClosed) {
                when (val messageType = inStream.readUnsignedByte()) {
                    0 -> {
                        inStream.readByte()
                        val numRects = inStream.readUnsignedShort()
                        for (i in 0 until numRects) {
                            val rx = inStream.readUnsignedShort()
                            val ry = inStream.readUnsignedShort()
                            val rw = inStream.readUnsignedShort()
                            val rh = inStream.readUnsignedShort()
                            val encoding = inStream.readInt()
                            when (encoding) {
                                0 -> decodeRawRect(inStream, rx, ry, rw, rh)
                                1 -> {
                                    val srcX = inStream.readUnsignedShort()
                                    val srcY = inStream.readUnsignedShort()
                                    decodeCopyRect(srcX, srcY, rx, ry, rw, rh)
                                }
                                -223 -> initFramebuffer(rw, rh, desktopName)
                                else -> throw IOException("Unsupported RFB encoding: $encoding")
                            }
                        }
                        val currentBm = bitmap
                        if (currentBm != null) {
                            withContext(Dispatchers.Main) {
                                if (isRunning.get()) onFrameUpdated(currentBm)
                            }
                        }
                        requestUpdateInternal(out, incremental = true, 0, 0, width, height)
                    }
                    1 -> {
                        inStream.readByte()
                        inStream.readUnsignedShort()
                        val nColours = inStream.readUnsignedShort()
                        inStream.skipBytes(nColours * 6)
                    }
                    2 -> Unit // Bell
                    3 -> {
                        inStream.skipBytes(3)
                        val len = inStream.readInt()
                        if (len in 0..MAX_TEXT_BYTES) {
                            val textBytes = ByteArray(len)
                            inStream.readFully(textBytes)
                            val cutText = String(textBytes, StandardCharsets.ISO_8859_1)
                            withContext(Dispatchers.Main) {
                                if (isRunning.get()) onServerCutText(cutText)
                            }
                        } else if (len > MAX_TEXT_BYTES) {
                            throw IOException("ServerCutText length exceeds cap: $len")
                        }
                    }
                    else -> throw IOException("Unknown RFB message type: $messageType")
                }
            }
        } finally {
            outStream = null
            socket = null
            runCatching { out?.close() }
            runCatching { inStream?.close() }
            runCatching { s.close() }
        }
    }

    private suspend fun initFramebuffer(newWidth: Int, newHeight: Int, name: String) {
        if (newWidth <= 0 || newHeight <= 0) return
        val newBm = Bitmap.createBitmap(newWidth, newHeight, Bitmap.Config.ARGB_8888)
        synchronized(this) {
            width = newWidth
            height = newHeight
            desktopName = name
            bitmap = newBm
        }
        withContext(Dispatchers.Main) {
            if (isRunning.get()) {
                onConnected(newWidth, newHeight, name)
                onFrameUpdated(newBm)
            }
        }
    }

    private fun decodeRawRect(inStream: DataInputStream, rx: Int, ry: Int, rw: Int, rh: Int) {
        val totalPixelsLong = rw.toLong() * rh.toLong()
        if (!isValidRect(rx, ry, rw, rh, width, height) || totalPixelsLong <= 0L || totalPixelsLong > MAX_RECT_PIXELS) {
            return
        }
        val totalPixels = totalPixelsLong.toInt()
        val totalBytes = totalPixels * 4
        if (scratchBytes.size < totalBytes) {
            scratchBytes = ByteArray(totalBytes)
        }
        if (scratchPixels.size < totalPixels) {
            scratchPixels = IntArray(totalPixels)
        }
        inStream.readFully(scratchBytes, 0, totalBytes)

        val targetBm = synchronized(this) { bitmap } ?: return
        val bytes = scratchBytes
        val pixels = scratchPixels
        var bi = 0
        for (i in 0 until totalPixels) {
            val b = bytes[bi].toInt() and 0xFF
            val g = bytes[bi + 1].toInt() and 0xFF
            val r = bytes[bi + 2].toInt() and 0xFF
            bi += 4
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        synchronized(this) {
            if (bitmap === targetBm && !targetBm.isRecycled) {
                runCatching {
                    targetBm.setPixels(pixels, 0, rw, rx, ry, rw, rh)
                }
            }
        }
    }

    private fun decodeCopyRect(srcX: Int, srcY: Int, dstX: Int, dstY: Int, rw: Int, rh: Int) {
        val targetBm = bitmap ?: return
        val totalPixels = rw * rh
        if (totalPixels <= 0) return
        if (scratchPixels.size < totalPixels) {
            scratchPixels = IntArray(totalPixels)
        }
        runCatching {
            targetBm.getPixels(scratchPixels, 0, rw, srcX, srcY, rw, rh)
            targetBm.setPixels(scratchPixels, 0, rw, dstX, dstY, rw, rh)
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
        runCatching {
            synchronized(out) {
                out.writeByte(3)
                out.writeByte(if (incremental) 1 else 0)
                out.writeShort(x)
                out.writeShort(y)
                out.writeShort(w)
                out.writeShort(h)
                out.flush()
            }
        }
    }

    fun requestUpdate(incremental: Boolean = true) {
        outboundChannel?.trySend(OutboundPacket.UpdateRequest(incremental, 0, 0, width, height))
    }

    fun sendPointerEvent(x: Int, y: Int, buttonMask: Int) {
        outboundChannel?.trySend(OutboundPacket.Pointer(x, y, buttonMask))
    }

    fun sendKeyEvent(keysym: Int, down: Boolean) {
        outboundChannel?.trySend(OutboundPacket.Key(keysym, down))
    }

    fun sendKeyStroke(keysym: Int) {
        outboundChannel?.trySend(OutboundPacket.KeyStroke(keysym))
    }

    fun sendText(text: String) {
        if (text.isNotEmpty()) {
            outboundChannel?.trySend(OutboundPacket.Text(text))
        }
    }

    fun sendClientCutText(text: String) {
        if (text.isNotEmpty()) {
            outboundChannel?.trySend(OutboundPacket.ClientCutText(text))
        }
    }

    companion object {
        private const val MAX_TEXT_BYTES = 64 * 1024
        internal const val MAX_RECT_PIXELS = 4096L * 4096L

        internal fun encodeUnicodeKeysym(ch: Char): Int = when (ch) {
            '\n', '\r' -> 0xFF0D
            '\b' -> 0xFF08
            '\t' -> 0xFF09
            else -> if (ch.code > 0xFF) 0x01000000 or ch.code else ch.code
        }

        internal fun isValidRect(rx: Int, ry: Int, rw: Int, rh: Int, fbWidth: Int, fbHeight: Int): Boolean {
            if (rx < 0 || ry < 0 || rw <= 0 || rh <= 0) return false
            if (fbWidth <= 0 || fbHeight <= 0) return false
            return rx.toLong() + rw.toLong() <= fbWidth.toLong() &&
                ry.toLong() + rh.toLong() <= fbHeight.toLong()
        }
    }
}

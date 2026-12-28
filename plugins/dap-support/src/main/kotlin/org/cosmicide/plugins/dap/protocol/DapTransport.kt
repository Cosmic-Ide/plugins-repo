package org.cosmicide.plugins.dap.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Implements the Debug Adapter Protocol (DAP) wire transport using `Content-Length: <bytes>\r\n\r\n<json>`
 * framing over an arbitrary [InputStream] and [OutputStream] (stdio subprocess or TCP socket).
 */
class DapTransport(
    rawInput: InputStream,
    private val output: OutputStream,
    private val scope: CoroutineScope,
    private val onEvent: suspend (eventName: String, body: JSONObject?) -> Unit,
    private val onReverseRequest: suspend (seq: Int, command: String, arguments: JSONObject?) -> JSONObject?,
    private val onProtocolLog: (direction: String, json: String) -> Unit = { _, _ -> },
    private val onClosed: (Throwable?) -> Unit = {}
) : Closeable {

    private val input = BufferedInputStream(rawInput, 16 * 1024)
    private val seqGenerator = AtomicInteger(1)
    private val writeMutex = Mutex()
    private val pendingRequests = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val eventChannel = Channel<Pair<String, JSONObject?>>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private var readerJob: Job? = null
    private var eventJob: Job? = null

    fun start() {
        if (readerJob != null) return
        eventJob = scope.launch(Dispatchers.IO) {
            for ((eventName, body) in eventChannel) {
                runCatching { onEvent(eventName, body) }
            }
        }
        readerJob = scope.launch(Dispatchers.IO) {
            var error: Throwable? = null
            try {
                while (isActive && !closed.get()) {
                    val rawPayload = readNextFrame(input) ?: break
                    onProtocolLog("<-", rawPayload)
                    val message = runCatching { JSONObject(rawPayload) }.getOrNull() ?: continue
                    dispatchIncoming(message)
                }
            } catch (t: Throwable) {
                if (!closed.get() && t !is EOFException) {
                    error = t
                }
            } finally {
                closeInternal(error)
            }
        }
    }

    suspend fun sendRequest(
        command: String,
        arguments: JSONObject? = null,
        timeoutMs: Long = 15_000L
    ): JSONObject {
        val seq = seqGenerator.getAndIncrement()
        val requestObj = JSONObject().apply {
            put("seq", seq)
            put("type", "request")
            put("command", command)
            if (arguments != null) {
                put("arguments", arguments)
            }
        }
        val deferred = CompletableDeferred<JSONObject>()
        pendingRequests[seq] = deferred
        try {
            writeFrame(requestObj)
            return withTimeout(timeoutMs) {
                deferred.await()
            }
        } finally {
            pendingRequests.remove(seq)
        }
    }

    suspend fun sendResponse(
        requestSeq: Int,
        command: String,
        success: Boolean = true,
        body: JSONObject? = null,
        message: String? = null
    ) {
        val seq = seqGenerator.getAndIncrement()
        val responseObj = JSONObject().apply {
            put("seq", seq)
            put("type", "response")
            put("request_seq", requestSeq)
            put("command", command)
            put("success", success)
            if (body != null) put("body", body)
            if (message != null) put("message", message)
        }
        writeFrame(responseObj)
    }

    private suspend fun writeFrame(jsonObject: JSONObject) {
        if (closed.get()) {
            throw IllegalStateException("DAP transport is closed")
        }
        val jsonText = jsonObject.toString()
        val payloadBytes = jsonText.toByteArray(StandardCharsets.UTF_8)
        val headerBytes =
            "Content-Length: ${payloadBytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)

        onProtocolLog("->", jsonText)
        writeMutex.withLock {
            output.write(headerBytes)
            output.write(payloadBytes)
            output.flush()
        }
    }

    private fun dispatchIncoming(message: JSONObject) {
        when (message.optString("type")) {
            "response" -> {
                val requestSeq = message.optInt("request_seq", -1)
                val deferred = pendingRequests.remove(requestSeq) ?: return
                deferred.complete(message)
            }

            "event" -> {
                val eventName = message.optString("event", "")
                val body = message.optJSONObject("body")
                if (eventName.isNotEmpty()) {
                    eventChannel.trySend(eventName to body)
                }
            }

            "request" -> {
                val reqSeq = message.optInt("seq", -1)
                val command = message.optString("command", "")
                val args = message.optJSONObject("arguments")
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        val respBody = onReverseRequest(reqSeq, command, args)
                        sendResponse(reqSeq, command, success = true, body = respBody)
                    }.onFailure { err ->
                        runCatching {
                            sendResponse(
                                requestSeq = reqSeq,
                                command = command,
                                success = false,
                                message = err.message ?: "Reverse request failed"
                            )
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        closeInternal(null)
    }

    private fun closeInternal(cause: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        val cancelException = IllegalStateException("DAP session closed", cause)
        for ((_, deferred) in pendingRequests) {
            deferred.completeExceptionally(cancelException)
        }
        pendingRequests.clear()
        eventChannel.close()
        eventJob?.cancel()
        runCatching { input.close() }
        runCatching { output.close() }
        readerJob?.cancel()
        onClosed(cause)
    }

    companion object {
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024

        fun formatFrame(jsonPayload: String): ByteArray {
            val payloadBytes = jsonPayload.toByteArray(StandardCharsets.UTF_8)
            val headerBytes =
                "Content-Length: ${payloadBytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
            return headerBytes + payloadBytes
        }

        fun readNextFrame(stream: InputStream): String? {
            var contentLength = -1
            while (true) {
                val line = readAsciiHeaderLine(stream) ?: return null
                if (line.isEmpty()) {
                    if (contentLength >= 0) break
                    continue
                }
                val colonIndex = line.indexOf(':')
                if (colonIndex > 0) {
                    val headerName = line.substring(0, colonIndex).trim()
                    val headerValue = line.substring(colonIndex + 1).trim()
                    if (headerName.equals("Content-Length", ignoreCase = true)) {
                        contentLength = headerValue.toIntOrNull() ?: -1
                    }
                }
            }
            if (contentLength < 0) return null
            if (contentLength > MAX_FRAME_BYTES) {
                throw IOException("DAP frame Content-Length exceeds 16 MB limit: $contentLength")
            }

            val buffer = ByteArray(contentLength)
            var totalRead = 0
            while (totalRead < contentLength) {
                val read = stream.read(buffer, totalRead, contentLength - totalRead)
                if (read < 0) {
                    throw EOFException("Unexpected EOF while reading DAP frame body ($totalRead/$contentLength bytes)")
                }
                totalRead += read
            }
            return String(buffer, StandardCharsets.UTF_8)
        }

        private fun readAsciiHeaderLine(stream: InputStream): String? {
            val out = ByteArrayOutputStream(64)
            var sawAnyByte = false
            while (true) {
                val b = stream.read()
                if (b < 0) {
                    return if (sawAnyByte) out.toString(StandardCharsets.US_ASCII.name())
                        .trimEnd('\r') else null
                }
                sawAnyByte = true
                if (b == '\n'.code) {
                    break
                }
                out.write(b)
            }
            return out.toString(StandardCharsets.US_ASCII.name()).trimEnd('\r')
        }
    }
}

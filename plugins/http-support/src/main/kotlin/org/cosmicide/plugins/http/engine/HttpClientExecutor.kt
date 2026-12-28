package org.cosmicide.plugins.http.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.cosmicide.plugins.http.model.HttpCookieItem
import org.cosmicide.plugins.http.model.HttpMethod
import org.cosmicide.plugins.http.model.HttpRequestSpec
import org.cosmicide.plugins.http.model.HttpResponseResult
import org.cosmicide.plugins.http.parser.HttpFileParser
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

data class HttpClientOptions(
    val timeoutSeconds: Int = 30,
    val followRedirects: Boolean = true,
    val verifySsl: Boolean = true,
    val maxResponseSizeKb: Int = 2048
)

/**
 * Executes HTTP/REST requests using Ktor's `HttpClient(CIO)` with streaming size cap,
 * configurable timeouts/redirects/TLS, variable interpolation, and JSON formatting.
 */
object HttpClientExecutor {

    private val clientCache = LinkedHashMap<Pair<Boolean, Boolean>, HttpClient>()

    @Synchronized
    private fun getOrCreateClient(followRedirects: Boolean, verifySsl: Boolean): HttpClient {
        val key = followRedirects to verifySsl
        clientCache[key]?.let { return it }
        val client = HttpClient(CIO) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000L
                requestTimeoutMillis = 30_000L
                socketTimeoutMillis = 30_000L
            }
            if (followRedirects) {
                install(HttpRedirect) {
                    checkHttpMethod = false
                }
            }
            if (!verifySsl) {
                engine {
                    https {
                        trustManager = object : X509TrustManager {
                            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                        }
                    }
                }
            }
        }
        clientCache[key] = client
        return client
    }

    @Synchronized
    fun closeClient() {
        clientCache.values.forEach { runCatching { it.close() } }
        clientCache.clear()
    }

    suspend fun execute(
        spec: HttpRequestSpec,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap(),
        options: HttpClientOptions = HttpClientOptions(),
        clientOverride: HttpClient? = null
    ): HttpResponseResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val rawResolvedUrl = HttpFileParser.buildResolvedUrl(spec, envVariables, fileVariables)
        val resolvedUrl = normalizeScheme(rawResolvedUrl)
        val resolvedHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", "CosmicIDE-HttpClient/1.0 (Ktor/3.6.1)")
            put("Accept", "*/*")
            putAll(HttpFileParser.buildResolvedHeaders(spec, envVariables, fileVariables))
        }
        val resolvedBody = HttpFileParser.buildResolvedBody(spec, envVariables, fileVariables)
        val curlCommand = HttpFileParser.toCurlCommand(spec, envVariables, fileVariables)
        val timeoutMs = options.timeoutSeconds.coerceIn(5, 180) * 1000L
        val maxBodyBytes = options.maxResponseSizeKb.coerceIn(64, 8192) * 1024

        try {
            val client = clientOverride ?: getOrCreateClient(options.followRedirects, options.verifySsl)
            val response = client.request(resolvedUrl) {
                method = spec.method.toKtorMethod()
                timeout {
                    connectTimeoutMillis = minOf(timeoutMs, 20_000L)
                    requestTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }

                for ((k, v) in resolvedHeaders) {
                    if (k.equals(HttpHeaders.ContentType, ignoreCase = true)) {
                        runCatching { contentType(ContentType.parse(v)) }
                            .onFailure { headers.append(k, v) }
                    } else {
                        headers.append(k, v)
                    }
                }

                if (resolvedBody.isNotBlank() && spec.method.allowsBody) {
                    setBody(resolvedBody)
                }
            }

            // Stream response body with bounded buffer to prevent OOM on large payloads
            val channel = response.bodyAsChannel()
            val baos = ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var totalBytesRead = 0
            var truncated = false
            while (true) {
                val read = channel.readAvailable(chunk, 0, chunk.size)
                if (read <= 0) break
                val remaining = maxBodyBytes - baos.size()
                if (remaining > 0) {
                    val toWrite = minOf(read, remaining)
                    baos.write(chunk, 0, toWrite)
                    if (toWrite < read) truncated = true
                } else {
                    truncated = true
                }
                totalBytesRead += read
                if (truncated && totalBytesRead >= maxBodyBytes + 64 * 1024) {
                    break
                }
            }
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

            val responseHeaders = LinkedHashMap<String, List<String>>()
            response.headers.entries().forEach { (key, values) ->
                responseHeaders[key] = values
            }

            val cookies = responseHeaders.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
                .map { parseSetCookieHeader(it) }

            val contentTypeHeader = response.headers[HttpHeaders.ContentType] ?: "text/plain"
            val capturedBytes = baos.toByteArray()
            val rawBodyText = String(capturedBytes, StandardCharsets.UTF_8) +
                if (truncated) "\n\n... [Truncated at ${options.maxResponseSizeKb} KB]" else ""

            val isJson = isLikelyJson(contentTypeHeader, rawBodyText)
            val isXmlOrHtml = contentTypeHeader.contains("xml", ignoreCase = true) ||
                contentTypeHeader.contains("html", ignoreCase = true)
            val prettyText =
                if (isJson && !truncated) HttpFileParser.formatJsonIfPossible(rawBodyText) else rawBodyText

            HttpResponseResult(
                requestId = spec.id,
                requestName = spec.shortTitle,
                method = spec.method,
                resolvedUrl = resolvedUrl,
                statusCode = response.status.value,
                statusMessage = response.status.description.ifBlank { defaultStatusText(response.status.value) },
                elapsedMs = elapsedMs,
                sizeBytes = totalBytesRead,
                headers = responseHeaders,
                cookies = cookies,
                rawBody = rawBodyText,
                prettyBody = prettyText,
                contentType = contentTypeHeader,
                isJson = isJson,
                isXmlOrHtml = isXmlOrHtml,
                error = null,
                requestHeadersSent = resolvedHeaders,
                requestBodySent = resolvedBody,
                curlCommand = curlCommand
            )
        } catch (e: Exception) {
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val errMsg =
                "${e.javaClass.simpleName}: ${e.localizedMessage ?: e.message ?: "Request failed"}"
            HttpResponseResult(
                requestId = spec.id,
                requestName = spec.shortTitle,
                method = spec.method,
                resolvedUrl = resolvedUrl,
                statusCode = 0,
                statusMessage = "Network Error",
                elapsedMs = elapsedMs,
                sizeBytes = 0,
                headers = emptyMap(),
                cookies = emptyList(),
                rawBody = errMsg,
                prettyBody = errMsg,
                contentType = "text/plain",
                isJson = false,
                isXmlOrHtml = false,
                error = errMsg,
                requestHeadersSent = resolvedHeaders,
                requestBodySent = resolvedBody,
                curlCommand = curlCommand
            )
        }
    }

    private fun normalizeScheme(url: String): String {
        val trimmed = url.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        return if (trimmed.startsWith("localhost") ||
            trimmed.startsWith("127.0.0.1") ||
            trimmed.startsWith("10.0.2.2")
        ) {
            "http://$trimmed"
        } else {
            "https://$trimmed"
        }
    }

    private fun HttpMethod.toKtorMethod(): io.ktor.http.HttpMethod = when (this) {
        HttpMethod.GET -> io.ktor.http.HttpMethod.Get
        HttpMethod.POST, HttpMethod.GRAPHQL -> io.ktor.http.HttpMethod.Post
        HttpMethod.PUT -> io.ktor.http.HttpMethod.Put
        HttpMethod.PATCH -> io.ktor.http.HttpMethod.Patch
        HttpMethod.DELETE -> io.ktor.http.HttpMethod.Delete
        HttpMethod.HEAD -> io.ktor.http.HttpMethod.Head
        HttpMethod.OPTIONS -> io.ktor.http.HttpMethod.Options
    }

    private fun parseSetCookieHeader(rawCookie: String): HttpCookieItem {
        val parts = rawCookie.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        val first = parts.firstOrNull().orEmpty()
        val name = first.substringBefore("=").trim()
        val value = first.substringAfter("=", "").trim()
        val attrs = LinkedHashMap<String, String>()
        for (attr in parts.drop(1)) {
            val k = attr.substringBefore("=").trim()
            val v = attr.substringAfter("=", "true").trim()
            attrs[k] = v
        }
        return HttpCookieItem(name = name, value = value, attributes = attrs)
    }

    fun isLikelyJson(contentType: String, body: String): Boolean {
        if (contentType.contains("json", ignoreCase = true)) return true
        val trimmed = body.trim()
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
            (trimmed.startsWith("[") && trimmed.endsWith("]"))
    }

    private fun defaultStatusText(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        204 -> "No Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        422 -> "Unprocessable Entity"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> ""
    }
}

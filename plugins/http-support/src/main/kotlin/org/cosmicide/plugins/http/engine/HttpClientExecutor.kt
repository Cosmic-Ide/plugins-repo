package org.cosmicide.plugins.http.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.cosmicide.plugins.http.model.HttpCookieItem
import org.cosmicide.plugins.http.model.HttpMethod
import org.cosmicide.plugins.http.model.HttpRequestSpec
import org.cosmicide.plugins.http.model.HttpResponseResult
import org.cosmicide.plugins.http.parser.HttpFileParser
import java.nio.charset.StandardCharsets

/**
 * Executes HTTP/REST requests using Ktor's `HttpClient(CIO)` (already bundled in Cosmic IDE)
 * with variable interpolation (`{{var}}`), Bearer/Basic/API-Key auth, cookie parsing,
 * and automatic JSON pretty-printing.
 */
object HttpClientExecutor {

    private const val MAX_BODY_BYTES = 2 * 1024 * 1024 // 2 MB cap for smooth UI rendering

    private val ktorClient: HttpClient by lazy {
        HttpClient(CIO) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000L
                requestTimeoutMillis = 30_000L
                socketTimeoutMillis = 30_000L
            }
            install(HttpRedirect) {
                checkHttpMethod = false
            }
        }
    }

    suspend fun execute(
        spec: HttpRequestSpec,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap(),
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

        try {
            val client = clientOverride ?: ktorClient
            val response = client.request(resolvedUrl) {
                method = spec.method.toKtorMethod()
                timeout {
                    connectTimeoutMillis = 15_000L
                    requestTimeoutMillis = 30_000L
                    socketTimeoutMillis = 30_000L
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

            val rawBytes = response.bodyAsBytes()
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
            val truncatedBytes = if (rawBytes.size > MAX_BODY_BYTES) {
                rawBytes.copyOf(MAX_BODY_BYTES)
            } else {
                rawBytes
            }
            val rawBodyText = String(truncatedBytes, StandardCharsets.UTF_8) +
                    if (rawBytes.size > MAX_BODY_BYTES) "\n\n... [Truncated at 2 MB]" else ""

            val isJson = isLikelyJson(contentTypeHeader, rawBodyText)
            val isXmlOrHtml = contentTypeHeader.contains("xml", ignoreCase = true) ||
                    contentTypeHeader.contains("html", ignoreCase = true)
            val prettyText =
                if (isJson) HttpFileParser.formatJsonIfPossible(rawBodyText) else rawBodyText

            HttpResponseResult(
                requestId = spec.id,
                requestName = spec.shortTitle,
                method = spec.method,
                resolvedUrl = resolvedUrl,
                statusCode = response.status.value,
                statusMessage = response.status.description.ifBlank { defaultStatusText(response.status.value) },
                elapsedMs = elapsedMs,
                sizeBytes = rawBytes.size,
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

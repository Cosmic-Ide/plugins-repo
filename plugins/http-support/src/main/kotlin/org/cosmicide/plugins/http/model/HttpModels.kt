package org.cosmicide.plugins.http.model

import androidx.compose.ui.graphics.Color
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

enum class HttpMethod(
    val label: String,
    val badgeColor: Color,
    val containerColor: Color,
    val allowsBody: Boolean
) {
    GET("GET", Color(0xFF4ADE80), Color(0x264ADE80), false),
    POST("POST", Color(0xFFFBBF24), Color(0x26FBBF24), true),
    PUT("PUT", Color(0xFF60A5FA), Color(0x2660A5FA), true),
    PATCH("PATCH", Color(0xFFC084FC), Color(0x26C084FC), true),
    DELETE("DELETE", Color(0xFFF87171), Color(0x26F87171), true),
    HEAD("HEAD", Color(0xFF2DD4BF), Color(0x262DD4BF), false),
    OPTIONS("OPTIONS", Color(0xFF38BDF8), Color(0x2638BDF8), false),
    GRAPHQL("GQL", Color(0xFFF472B6), Color(0x26F472B6), true);

    companion object {
        fun fromToken(token: String): HttpMethod? {
            return when (token.trim().uppercase()) {
                "GET" -> GET
                "POST" -> POST
                "PUT" -> PUT
                "PATCH" -> PATCH
                "DELETE" -> DELETE
                "HEAD" -> HEAD
                "OPTIONS" -> OPTIONS
                "GRAPHQL", "GQL" -> GRAPHQL
                else -> null
            }
        }
    }
}

data class HttpKeyValue(
    val id: String = UUID.randomUUID().toString(),
    val key: String = "",
    val value: String = "",
    val enabled: Boolean = true
)

enum class HttpAuthType(val label: String) {
    NONE("No Auth"),
    BEARER("Bearer Token"),
    BASIC("Basic Auth"),
    API_KEY("API Key")
}

data class HttpAuthConfig(
    val type: HttpAuthType = HttpAuthType.NONE,
    val bearerToken: String = "",
    val basicUsername: String = "",
    val basicPassword: String = "",
    val apiKeyName: String = "X-API-Key",
    val apiKeyValue: String = "",
    val apiKeyInQuery: Boolean = false
)

enum class HttpBodyType(val label: String, val contentTypeHeader: String?) {
    NONE("None", null),
    JSON("JSON", "application/json"),
    FORM_URLENCODED("Form URL-Encoded", "application/x-www-form-urlencoded"),
    GRAPHQL("GraphQL", "application/json"),
    RAW_TEXT("Raw / XML", "text/plain")
}

/**
 * Represents a single HTTP/REST request either parsed from a `.http` / `.rest` file
 * or composed in the Mobile Insomnia visual builder.
 */
data class HttpRequestSpec(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "New Request",
    val method: HttpMethod = HttpMethod.GET,
    val url: String = "https://jsonplaceholder.typicode.com/todos/1",
    val httpVersion: String = "HTTP/1.1",
    val queryParams: List<HttpKeyValue> = emptyList(),
    val headers: List<HttpKeyValue> = listOf(
        HttpKeyValue(key = "Accept", value = "application/json")
    ),
    val auth: HttpAuthConfig = HttpAuthConfig(),
    val bodyType: HttpBodyType = HttpBodyType.NONE,
    val body: String = "",
    val formFields: List<HttpKeyValue> = emptyList(),
    val graphqlVariables: String = "{}",
    val sourceFile: File? = null,
    val requestLine: Int = 0,     // 0-based line of "GET https://..." in the .http file
    val headerStartLine: Int = 0, // 0-based start line of the ### section
    val endLine: Int = 0          // 0-based end line of the request block
) {
    val shortTitle: String
        get() = if (name.isNotBlank() && !name.equals(url, ignoreCase = true)) {
            name
        } else {
            val pathPart = url.substringAfter("://").substringAfter("/", "/").ifBlank { url }
            "${method.label} $pathPart".take(42)
        }
}

/**
 * Parsed result of a `.http` or `.rest` file, including `@var = value` file-scoped variables
 * and all discovered [HttpRequestSpec] blocks with exact 0-based editor line coordinates.
 */
data class ParsedHttpDocument(
    val file: File?,
    val fileVariables: Map<String, String>,
    val variableLines: Map<Int, Pair<String, String>>,
    val requests: List<HttpRequestSpec>
)

data class HttpCookieItem(
    val name: String,
    val value: String,
    val attributes: Map<String, String> = emptyMap()
)

/**
 * Result of executing an [HttpRequestSpec].
 */
data class HttpResponseResult(
    val id: String = UUID.randomUUID().toString(),
    val requestId: String,
    val requestName: String,
    val method: HttpMethod,
    val resolvedUrl: String,
    val statusCode: Int,
    val statusMessage: String,
    val elapsedMs: Long,
    val sizeBytes: Int,
    val headers: Map<String, List<String>>,
    val cookies: List<HttpCookieItem>,
    val rawBody: String,
    val prettyBody: String,
    val contentType: String,
    val isJson: Boolean,
    val isXmlOrHtml: Boolean,
    val error: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
    val requestHeadersSent: Map<String, String> = emptyMap(),
    val requestBodySent: String = "",
    val curlCommand: String = ""
) {
    val isSuccess: Boolean
        get() = error == null && statusCode in 200..299

    val statusBadgeColor: Color
        get() = when {
            error != null || statusCode >= 500 || statusCode == 0 -> Color(0xFFF87171)
            statusCode in 400..499 -> Color(0xFFFBBF24)
            statusCode in 300..399 -> Color(0xFF60A5FA)
            statusCode in 200..299 -> Color(0xFF4ADE80)
            else -> Color(0xFF94A3B8)
        }

    val formattedSize: String
        get() = when {
            sizeBytes < 1024 -> "$sizeBytes B"
            sizeBytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", sizeBytes / 1024f)
            else -> String.format(Locale.ROOT, "%.2f MB", sizeBytes / (1024f * 1024f))
        }
}

/**
 * Named environment profile (e.g. `local`, `dev`, `staging`, `prod`) stored in `.cosmic/http-env.json`.
 */
data class HttpEnvironment(
    val name: String,
    val variables: Map<String, String>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        variables.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        fun defaultEnvironments(): List<HttpEnvironment> = listOf(
            HttpEnvironment(
                name = "dev",
                variables = mapOf(
                    "baseUrl" to "https://jsonplaceholder.typicode.com",
                    "localUrl" to "http://localhost:8080",
                    "token" to "dev-demo-token-123"
                )
            ),
            HttpEnvironment(
                name = "local",
                variables = mapOf(
                    "baseUrl" to "http://localhost:8080",
                    "localUrl" to "http://localhost:8080",
                    "token" to "local-secret-token"
                )
            ),
            HttpEnvironment(
                name = "prod",
                variables = mapOf(
                    "baseUrl" to "https://api.example.com",
                    "token" to "replace-with-prod-token"
                )
            )
        )

        fun parseEnvFile(jsonText: String): List<HttpEnvironment> {
            return runCatching {
                val root = JSONObject(jsonText)
                val list = mutableListOf<HttpEnvironment>()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val envName = keys.next()
                    val envObj = root.optJSONObject(envName) ?: continue
                    val vars = LinkedHashMap<String, String>()
                    val varKeys = envObj.keys()
                    while (varKeys.hasNext()) {
                        val k = varKeys.next()
                        vars[k] = envObj.optString(k, "")
                    }
                    list.add(HttpEnvironment(name = envName, variables = vars))
                }
                list.ifEmpty { defaultEnvironments() }
            }.getOrElse { defaultEnvironments() }
        }

        fun serializeEnvFile(environments: List<HttpEnvironment>): String {
            val root = JSONObject()
            for (env in environments) {
                root.put(env.name, env.toJson())
            }
            return root.toString(2)
        }
    }
}

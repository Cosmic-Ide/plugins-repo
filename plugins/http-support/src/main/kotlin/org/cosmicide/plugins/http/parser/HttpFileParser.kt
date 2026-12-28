package org.cosmicide.plugins.http.parser

import org.cosmicide.plugins.http.model.HttpAuthType
import org.cosmicide.plugins.http.model.HttpBodyType
import org.cosmicide.plugins.http.model.HttpKeyValue
import org.cosmicide.plugins.http.model.HttpMethod
import org.cosmicide.plugins.http.model.HttpRequestSpec
import org.cosmicide.plugins.http.model.ParsedHttpDocument
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.random.Random

/**
 * Parses and formats `.http` / `.rest` files (supporting `###` request blocks, `@var = value`
 * variables, `{{variable}}` interpolation, multi-line query parameters, headers, JSON/GraphQL/form bodies,
 * and bidirectional `curl` conversion).
 */
object HttpFileParser {

    private val REQUEST_LINE_REGEX = Regex(
        "^\\s*(GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS|GRAPHQL|GQL)\\s+(\\S+)(?:\\s+(HTTP/[0-9.]+))?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val VARIABLE_DEF_REGEX = Regex("^\\s*@([A-Za-z0-9_.-]+)\\s*=\\s*(.*?)\\s*$")
    private val SEPARATOR_REGEX = Regex("^\\s*###+(?:\\s+(.*))?$")
    private val NAME_DIRECTIVE_REGEX =
        Regex("^\\s*(?:#|//)\\s*@name\\s+(.+?)\\s*$", RegexOption.IGNORE_CASE)
    private val HEADER_LINE_REGEX = Regex("^\\s*([A-Za-z0-9!#$%&'*+.^_`|~-]+)\\s*:\\s*(.*?)\\s*$")
    private val TEMPLATE_VAR_REGEX = Regex("\\{\\{\\s*([^}]+?)\\s*\\}\\}")

    fun isHttpFile(file: File?): Boolean {
        if (file == null) return false
        val ext = file.extension.lowercase()
        return ext == "http" || ext == "rest"
    }

    /**
     * Parses a `.http` or `.rest` document into file-scoped variables and [HttpRequestSpec] blocks
     * with exact 0-based line numbers for inline Send Request CodeLens positioning.
     */
    fun parse(content: String, sourceFile: File? = null): ParsedHttpDocument {
        val lines = content.split("\n").map { it.trimEnd('\r') }
        val fileVariables = LinkedHashMap<String, String>()
        val variableLines = LinkedHashMap<Int, Pair<String, String>>()

        // First pass: collect all @variable = value definitions
        for ((idx, line) in lines.withIndex()) {
            val varMatch = VARIABLE_DEF_REGEX.matchEntire(line)
            if (varMatch != null) {
                val varName = varMatch.groupValues[1].trim()
                val varVal = varMatch.groupValues[2].trim()
                fileVariables[varName] = varVal
                variableLines[idx] = varName to varVal
            }
        }

        val requests = mutableListOf<HttpRequestSpec>()
        var pendingTitle: String? = null
        var pendingSectionStartLine = 0

        var activeMethod: HttpMethod? = null
        var activeUrl = ""
        var activeHttpVersion = "HTTP/1.1"
        var activeRequestLine = -1
        var activeHeaderStartLine = 0
        var activeTitle: String? = null
        var activeHeaders = mutableListOf<HttpKeyValue>()
        var activeBodyLines = mutableListOf<String>()
        var inBody = false

        fun flushActiveRequest(endLineIdx: Int) {
            val method = activeMethod ?: return
            val rawBody = activeBodyLines.joinToString("\n").trim()
            val contentType = activeHeaders
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value.orEmpty()

            val inferredBodyType = when {
                method == HttpMethod.GRAPHQL -> HttpBodyType.GRAPHQL
                rawBody.isEmpty() -> HttpBodyType.NONE
                contentType.contains("application/x-www-form-urlencoded", ignoreCase = true) ->
                    HttpBodyType.FORM_URLENCODED

                contentType.contains("json", ignoreCase = true) ||
                        rawBody.startsWith("{") || rawBody.startsWith("[") -> HttpBodyType.JSON

                else -> HttpBodyType.RAW_TEXT
            }

            val parsedQuery = extractQueryParams(activeUrl)
            val parsedFormFields = if (inferredBodyType == HttpBodyType.FORM_URLENCODED) {
                parseFormUrlEncoded(rawBody)
            } else {
                emptyList()
            }

            val resolvedTitle = activeTitle?.takeIf { it.isNotBlank() }
                ?: "${method.label} ${
                    activeUrl.substringAfter("://").substringAfter("/", activeUrl)
                }"

            requests.add(
                HttpRequestSpec(
                    id = "${sourceFile?.absolutePath ?: "mem"}:$activeRequestLine",
                    name = resolvedTitle,
                    method = method,
                    url = activeUrl,
                    httpVersion = activeHttpVersion,
                    queryParams = parsedQuery,
                    headers = activeHeaders.toList(),
                    bodyType = inferredBodyType,
                    body = rawBody,
                    formFields = parsedFormFields,
                    sourceFile = sourceFile,
                    requestLine = activeRequestLine,
                    headerStartLine = activeHeaderStartLine,
                    endLine = endLineIdx.coerceAtLeast(activeRequestLine)
                )
            )

            activeMethod = null
            activeUrl = ""
            activeHttpVersion = "HTTP/1.1"
            activeRequestLine = -1
            activeTitle = null
            activeHeaders = mutableListOf()
            activeBodyLines = mutableListOf()
            inBody = false
        }

        for ((index, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()

            // 1. Check ### separator
            val sepMatch = SEPARATOR_REGEX.matchEntire(rawLine)
            if (sepMatch != null) {
                flushActiveRequest((index - 1).coerceAtLeast(0))
                pendingTitle = sepMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
                pendingSectionStartLine = index
                continue
            }

            // 2. Check # @name directive
            val nameMatch = NAME_DIRECTIVE_REGEX.matchEntire(rawLine)
            if (nameMatch != null) {
                val directiveName = nameMatch.groupValues[1].trim()
                if (activeMethod == null) {
                    pendingTitle = directiveName
                } else {
                    activeTitle = directiveName
                }
                continue
            }

            // 3. Skip variable definitions
            if (VARIABLE_DEF_REGEX.matches(rawLine)) {
                continue
            }

            // 4. Comments outside body
            if (!inBody && (trimmed.startsWith("#") || trimmed.startsWith("//"))) {
                if (activeMethod == null && pendingTitle == null) {
                    val commentText = trimmed.removePrefix("#").removePrefix("//").trim()
                    if (commentText.isNotEmpty() && !commentText.startsWith("@")) {
                        pendingTitle = commentText
                        pendingSectionStartLine = index
                    }
                }
                continue
            }

            // 5. Check if this line starts a new HTTP request (GET/POST/PUT/etc.)
            val reqMatch = REQUEST_LINE_REGEX.matchEntire(rawLine)
            if (reqMatch != null && (!inBody || activeBodyLines.all { it.isBlank() })) {
                if (activeMethod != null) {
                    flushActiveRequest((index - 1).coerceAtLeast(0))
                }
                activeMethod = HttpMethod.fromToken(reqMatch.groupValues[1])
                activeUrl = reqMatch.groupValues[2].trim()
                activeHttpVersion = reqMatch.groupValues[3].ifBlank { "HTTP/1.1" }
                activeRequestLine = index
                activeHeaderStartLine = if (pendingTitle != null) pendingSectionStartLine else index
                activeTitle = pendingTitle
                pendingTitle = null
                inBody = false
                continue
            }

            if (activeMethod == null) {
                continue
            }

            // 6. Inside an active request: before blank line -> query continuation or headers
            if (!inBody) {
                if (trimmed.isEmpty()) {
                    inBody = true
                } else if (trimmed.startsWith("?") || trimmed.startsWith("&")) {
                    activeUrl += trimmed
                } else {
                    val headerMatch = HEADER_LINE_REGEX.matchEntire(rawLine)
                    if (headerMatch != null) {
                        activeHeaders.add(
                            HttpKeyValue(
                                key = headerMatch.groupValues[1].trim(),
                                value = headerMatch.groupValues[2].trim(),
                                enabled = true
                            )
                        )
                    } else {
                        // Treat as start of body if not a valid header
                        inBody = true
                        activeBodyLines.add(rawLine)
                    }
                }
            } else {
                activeBodyLines.add(rawLine)
            }
        }

        flushActiveRequest((lines.size - 1).coerceAtLeast(0))

        return ParsedHttpDocument(
            file = sourceFile,
            fileVariables = fileVariables,
            variableLines = variableLines,
            requests = requests
        )
    }

    /**
     * Resolves `{{variable}}` and dynamic variables (`{{$uuid}}`, `{{$timestamp}}`, `{{$isoTimestamp}}`, `{{$randomInt}}`)
     * using environment variables and `.http` file variables.
     */
    fun interpolate(
        input: String,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap()
    ): String {
        if (!input.contains("{{")) return input
        val combined = LinkedHashMap<String, String>().apply {
            putAll(envVariables)
            putAll(fileVariables)
        }

        // Resolve up to 3 passes in case a file variable references an environment variable
        var current = input
        repeat(3) {
            if (!current.contains("{{")) return current
            current = TEMPLATE_VAR_REGEX.replace(current) { matchResult ->
                val expr = matchResult.groupValues[1].trim()
                when {
                    expr.equals($$"$uuid", ignoreCase = true) ||
                            expr.equals($$"$guid", ignoreCase = true) -> UUID.randomUUID()
                        .toString()

                    expr.equals($$"$timestamp", ignoreCase = true) ->
                        (System.currentTimeMillis() / 1000L).toString()

                    expr.equals($$"$isoTimestamp", ignoreCase = true) ->
                        Instant.now().toString()

                    expr.startsWith($$"$randomInt", ignoreCase = true) -> {
                        val parts =
                            expr.split(Regex("\\s+")).drop(1).mapNotNull { it.toIntOrNull() }
                        if (parts.size >= 2 && parts[1] > parts[0]) {
                            Random.nextInt(parts[0], parts[1]).toString()
                        } else {
                            Random.nextInt(0, 1000).toString()
                        }
                    }

                    combined.containsKey(expr) -> combined.getValue(expr)
                    else -> matchResult.value
                }
            }
        }
        return current
    }

    /**
     * Builds the effective URL by merging enabled [HttpRequestSpec.queryParams] and API-key query auth.
     */
    fun buildResolvedUrl(
        spec: HttpRequestSpec,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap()
    ): String {
        val rawUrl = interpolate(spec.url.trim(), envVariables, fileVariables)
        val basePart = rawUrl.substringBefore("?")
        val existingQuery = rawUrl.substringAfter("?", "")

        val params = mutableListOf<Pair<String, String>>()
        val enabledQueryParams = spec.queryParams.filter { it.enabled && it.key.isNotBlank() }

        if (enabledQueryParams.isNotEmpty()) {
            for ((_, key, value) in enabledQueryParams) {
                params.add(
                    interpolate(key, envVariables, fileVariables) to
                            interpolate(value, envVariables, fileVariables)
                )
            }
        } else if (existingQuery.isNotBlank()) {
            for (pair in existingQuery.split("&")) {
                if (pair.isBlank()) continue
                val k = pair.substringBefore("=")
                val v = pair.substringAfter("=", "")
                params.add(k to v)
            }
        }

        if (spec.auth.type == HttpAuthType.API_KEY &&
            spec.auth.apiKeyInQuery &&
            spec.auth.apiKeyName.isNotBlank() &&
            spec.auth.apiKeyValue.isNotBlank()
        ) {
            val k = interpolate(spec.auth.apiKeyName, envVariables, fileVariables)
            val v = interpolate(spec.auth.apiKeyValue, envVariables, fileVariables)
            params.removeAll { it.first == k }
            params.add(k to v)
        }

        if (params.isEmpty()) return basePart
        val queryString = params.joinToString("&") { (k, v) ->
            if (v.isEmpty()) k else "$k=$v"
        }
        return "$basePart?$queryString"
    }

    /**
     * Builds the effective headers map including [HttpRequestSpec.auth] and `Content-Type`.
     */
    fun buildResolvedHeaders(
        spec: HttpRequestSpec,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap()
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for ((_, key, value, enabled) in spec.headers) {
            if (!enabled || key.isBlank()) continue
            map[interpolate(key.trim(), envVariables, fileVariables)] =
                interpolate(value.trim(), envVariables, fileVariables)
        }

        when (spec.auth.type) {
            HttpAuthType.NONE -> Unit
            HttpAuthType.BEARER -> {
                val token = interpolate(spec.auth.bearerToken.trim(), envVariables, fileVariables)
                if (token.isNotBlank()) {
                    map["Authorization"] = if (token.startsWith("Bearer ", ignoreCase = true)) {
                        token
                    } else {
                        "Bearer $token"
                    }
                }
            }

            HttpAuthType.BASIC -> {
                val user = interpolate(spec.auth.basicUsername, envVariables, fileVariables)
                val pass = interpolate(spec.auth.basicPassword, envVariables, fileVariables)
                if (user.isNotBlank() || pass.isNotBlank()) {
                    val encoded = Base64.getEncoder()
                        .encodeToString("$user:$pass".toByteArray(StandardCharsets.UTF_8))
                    map["Authorization"] = "Basic $encoded"
                }
            }

            HttpAuthType.API_KEY -> {
                if (!spec.auth.apiKeyInQuery &&
                    spec.auth.apiKeyName.isNotBlank() &&
                    spec.auth.apiKeyValue.isNotBlank()
                ) {
                    map[interpolate(spec.auth.apiKeyName.trim(), envVariables, fileVariables)] =
                        interpolate(spec.auth.apiKeyValue.trim(), envVariables, fileVariables)
                }
            }
        }

        if (spec.method.allowsBody && spec.bodyType != HttpBodyType.NONE) {
            val hasContentType = map.keys.any { it.equals("Content-Type", ignoreCase = true) }
            val defaultCt = spec.bodyType.contentTypeHeader
            if (!hasContentType && defaultCt != null) {
                map["Content-Type"] = defaultCt
            }
        }

        return map
    }

    /**
     * Builds the resolved request body payload.
     */
    fun buildResolvedBody(
        spec: HttpRequestSpec,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap()
    ): String {
        if (!spec.method.allowsBody || spec.bodyType == HttpBodyType.NONE) return ""
        return when (spec.bodyType) {
            HttpBodyType.FORM_URLENCODED -> {
                val activeFields = spec.formFields.filter { it.enabled && it.key.isNotBlank() }
                if (activeFields.isNotEmpty()) {
                    activeFields.joinToString("&") { field ->
                        val k = URLEncoder.encode(
                            interpolate(field.key, envVariables, fileVariables),
                            StandardCharsets.UTF_8.name()
                        )
                        val v = URLEncoder.encode(
                            interpolate(field.value, envVariables, fileVariables),
                            StandardCharsets.UTF_8.name()
                        )
                        "$k=$v"
                    }
                } else {
                    interpolate(spec.body, envVariables, fileVariables)
                }
            }

            HttpBodyType.GRAPHQL -> {
                val query = interpolate(spec.body, envVariables, fileVariables)
                val varsRaw = interpolate(spec.graphqlVariables, envVariables, fileVariables)
                if (query.trimStart().startsWith("{") && query.contains("\"query\"")) {
                    query
                } else {
                    val payload = JSONObject()
                    payload.put("query", query)
                    runCatching {
                        if (varsRaw.isNotBlank()) {
                            payload.put("variables", JSONObject(varsRaw))
                        }
                    }
                    payload.toString(2)
                }
            }

            HttpBodyType.JSON, HttpBodyType.RAW_TEXT -> {
                interpolate(spec.body, envVariables, fileVariables)
            }
        }
    }

    /**
     * Formats an [HttpRequestSpec] into standard `.http` file syntax so requests created in the
     * visual builder can be saved or appended directly to a project `.http` file.
     */
    fun formatToHttpBlock(spec: HttpRequestSpec): String {
        val sb = StringBuilder()
        sb.append("### ").append(spec.name.ifBlank { "Request" }).append("\n")
        val methodStr = if (spec.method == HttpMethod.GRAPHQL) "POST" else spec.method.label
        val resolvedUrl = buildResolvedUrl(spec)
        sb.append(methodStr).append(" ").append(resolvedUrl).append("\n")

        val headers = buildResolvedHeaders(spec)
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\n")
        }

        val body = buildResolvedBody(spec)
        if (body.isNotBlank()) {
            sb.append("\n").append(body.trimEnd()).append("\n")
        }
        return sb.toString()
    }

    /**
     * Generates a copyable `curl` command from an [HttpRequestSpec].
     */
    fun toCurlCommand(
        spec: HttpRequestSpec,
        envVariables: Map<String, String> = emptyMap(),
        fileVariables: Map<String, String> = emptyMap()
    ): String {
        val method = if (spec.method == HttpMethod.GRAPHQL) "POST" else spec.method.label
        val url = buildResolvedUrl(spec, envVariables, fileVariables)
        val headers = buildResolvedHeaders(spec, envVariables, fileVariables)
        val body = buildResolvedBody(spec, envVariables, fileVariables)

        val parts = mutableListOf("curl -X $method '${url.replace("'", "'\\''")}'")
        for ((k, v) in headers) {
            parts.add("  -H '${k}: ${v.replace("'", "'\\''")}'")
        }
        if (body.isNotBlank()) {
            parts.add("  -d '${body.replace("'", "'\\''")}'")
        }
        return parts.joinToString(" \\\n")
    }

    /**
     * Parses a `curl` command into an [HttpRequestSpec] so users can paste a cURL snippet
     * and immediately inspect/edit it visually.
     */
    fun fromCurlCommand(curlText: String): HttpRequestSpec? {
        val cleaned = curlText.replace("\\\r\n", " ").replace("\\\n", " ").trim()
        if (!cleaned.startsWith("curl", ignoreCase = true)) return null

        val tokens = tokenizeShellCommand(cleaned)
        if (tokens.isEmpty()) return null

        var method: HttpMethod? = null
        var url = ""
        val headers = mutableListOf<HttpKeyValue>()
        val dataParts = mutableListOf<String>()

        var i = 1
        while (i < tokens.size) {
            when (val tok = tokens[i]) {
                "-X", "--request" -> {
                    val next = tokens.getOrNull(++i) ?: break
                    method = HttpMethod.fromToken(next)
                }

                "-H", "--header" -> {
                    val next = tokens.getOrNull(++i) ?: break
                    val k = next.substringBefore(":").trim()
                    val v = next.substringAfter(":", "").trim()
                    if (k.isNotEmpty()) {
                        headers.add(HttpKeyValue(key = k, value = v))
                    }
                }

                "-d", "--data", "--data-raw", "--data-binary" -> {
                    val next = tokens.getOrNull(++i) ?: break
                    dataParts.add(next)
                }

                "-u", "--user" -> {
                    val next = tokens.getOrNull(++i) ?: break
                    val user = next.substringBefore(":")
                    val pass = next.substringAfter(":", "")
                    val encoded = Base64.getEncoder()
                        .encodeToString("$user:$pass".toByteArray(StandardCharsets.UTF_8))
                    headers.add(HttpKeyValue(key = "Authorization", value = "Basic $encoded"))
                }

                else -> {
                    if (!tok.startsWith("-") && url.isEmpty() &&
                        (tok.startsWith("http://") || tok.startsWith("https://") || tok.contains("/"))
                    ) {
                        url = tok
                    }
                }
            }
            i++
        }

        if (url.isEmpty()) return null
        val body = dataParts.joinToString("\n")
        val finalMethod = method ?: if (body.isNotEmpty()) HttpMethod.POST else HttpMethod.GET
        val bodyType = when {
            body.isEmpty() -> HttpBodyType.NONE
            body.trimStart().startsWith("{") || body.trimStart()
                .startsWith("[") -> HttpBodyType.JSON

            else -> HttpBodyType.RAW_TEXT
        }

        return HttpRequestSpec(
            name = "Imported cURL (${finalMethod.label})",
            method = finalMethod,
            url = url,
            queryParams = extractQueryParams(url),
            headers = headers,
            bodyType = bodyType,
            body = formatJsonIfPossible(body)
        )
    }

    fun extractQueryParams(url: String): List<HttpKeyValue> {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return emptyList()
        return query.split("&").mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val k = pair.substringBefore("=")
            val v = pair.substringAfter("=", "")
            HttpKeyValue(key = k, value = v, enabled = true)
        }
    }

    fun parseFormUrlEncoded(raw: String): List<HttpKeyValue> {
        if (raw.isBlank()) return emptyList()
        return raw.split("&").mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val k = runCatching {
                URLDecoder.decode(pair.substringBefore("="), StandardCharsets.UTF_8.name())
            }.getOrElse { pair.substringBefore("=") }
            val v = runCatching {
                URLDecoder.decode(pair.substringAfter("=", ""), StandardCharsets.UTF_8.name())
            }.getOrElse { pair.substringAfter("=", "") }
            HttpKeyValue(key = k, value = v, enabled = true)
        }
    }

    /**
     * Pretty-prints JSON strings with 2-space indentation; returns original string if not valid JSON.
     */
    fun formatJsonIfPossible(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return raw
        return runCatching {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> raw
            }
        }.getOrDefault(raw)
    }

    private fun tokenizeShellCommand(cmd: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inSingleQuote = false
        var inDoubleQuote = false
        var i = 0
        while (i < cmd.length) {
            val c = cmd[i]
            when {
                c == '\\' && !inSingleQuote && i + 1 < cmd.length -> {
                    current.append(cmd[++i])
                }

                c == '\'' && !inDoubleQuote -> {
                    inSingleQuote = !inSingleQuote
                }

                c == '"' && !inSingleQuote -> {
                    inDoubleQuote = !inDoubleQuote
                }

                c.isWhitespace() && !inSingleQuote && !inDoubleQuote -> {
                    if (current.isNotEmpty()) {
                        result.add(current.toString())
                        current.setLength(0)
                    }
                }

                else -> current.append(c)
            }
            i++
        }
        if (current.isNotEmpty()) {
            result.add(current.toString())
        }
        return result
    }

    fun defaultSampleHttpFileContent(): String = $$"""
        # Cosmic IDE HTTP / REST Client (.http)
        # Tap the "▶ Send Request" lens button above any request to execute it
        # and inspect the formatted JSON response in a bottom sheet!

        @baseUrl = https://jsonplaceholder.typicode.com
        @contentType = application/json

        ### Get Sample Todo Item
        GET {{baseUrl}}/todos/1
        Accept: {{contentType}}

        ### List Posts (with Query Params)
        GET {{baseUrl}}/posts
        ?userId=1
        &_limit=5
        Accept: {{contentType}}

        ### Create New Post (POST JSON)
        POST {{baseUrl}}/posts
        Content-Type: {{contentType}}
        X-Request-ID: {{$uuid}}

        {
          "title": "Cosmic IDE Mobile REST Client",
          "body": "Sent directly from a .http file with 1 tap!",
          "userId": 1,
          "timestamp": "{{$isoTimestamp}}"
        }

        ### Update Post (PUT)
        PUT {{baseUrl}}/posts/1
        Content-Type: {{contentType}}

        {
          "id": 1,
          "title": "Updated from Cosmic IDE",
          "body": "Modified payload",
          "userId": 1
        }

        ### Delete Post (DELETE)
        DELETE {{baseUrl}}/posts/1
        Accept: {{contentType}}
    """.trimIndent() + "\n"
}

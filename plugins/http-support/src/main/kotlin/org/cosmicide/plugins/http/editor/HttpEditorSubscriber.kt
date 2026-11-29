package org.cosmicide.plugins.http.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.cosmicide.core.editor.folding.FoldRegion
import org.cosmicide.core.editor.gutter.GutterItem
import org.cosmicide.core.editor.model.TextBufferListener
import org.cosmicide.core.editor.span.Span
import org.cosmicide.core.editor.span.SpanStyle
import org.cosmicide.core.editor.state.EditorState
import org.cosmicide.editor.EditorSessionSubscriber
import org.cosmicide.plugin.api.DisposableScope
import org.cosmicide.plugins.http.engine.HttpSessionManager
import org.cosmicide.plugins.http.model.ParsedHttpDocument
import org.cosmicide.plugins.http.parser.HttpFileParser
import org.cosmicide.project.Project
import java.io.File

/**
 * Attaches to `.http` and `.rest` files in the editor to provide:
 * 1. Real-time parsing of HTTP requests (`###` blocks) and file-level `@var = value` variables
 * 2. Syntax highlighting for HTTP methods, URLs, `{{variables}}`, headers, comments, and JSON bodies
 * 3. Code folding per `###` request block
 * 4. Clickable gutter Play (`▶`) buttons on every request line that immediately execute the request
 *    and open the Response Bottom Sheet
 */
object HttpEditorSubscriber : EditorSessionSubscriber {

    override val id: String = "org.cosmicide.plugins.http.editorSubscriber"
    override val displayName: String = "HTTP / REST File Editor Subscriber"
    override val description: String =
        "Syntax highlighting, folding, and gutter Send buttons for .http/.rest files"

    private const val HTTP_SPAN_PRIORITY = 55
    private const val HTTP_GUTTER_PREFIX = "http-send-"

    private val METHOD_REGEX = Regex(
        "^\\s*(GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS|GRAPHQL|GQL)\\s+(\\S+)(?:\\s+(HTTP/[0-9.]+))?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val VARIABLE_DEF_REGEX = Regex("^\\s*(@[A-Za-z0-9_.-]+)\\s*(=)\\s*(.*)$")
    private val HEADER_REGEX = Regex("^([A-Za-z0-9-]+)\\s*(:)\\s*(.*)$")
    private val TEMPLATE_VAR_REGEX = Regex("\\{\\{[^}]+}}")
    private val JSON_KEY_REGEX = Regex("\"([^\"]+)\"\\s*:")
    private val JSON_STRING_VAL_REGEX = Regex(":\\s*(\"[^\"]*\")")
    private val JSON_NUM_BOOL_REGEX = Regex(":\\s*(-?\\d+(?:\\.\\d+)?|true|false|null)\\b")

    private val STYLE_COMMENT = SpanStyle(color = Color(0xFF7F848E), fontStyle = FontStyle.Italic)
    private val STYLE_SEPARATOR = SpanStyle(color = Color(0xFFC678DD), fontWeight = FontWeight.Bold)
    private val STYLE_VARIABLE =
        SpanStyle(color = Color(0xFFE5C07B), fontWeight = FontWeight.SemiBold)
    private val STYLE_OPERATOR = SpanStyle(color = Color(0xFF56B6C2))
    private val STYLE_URL = SpanStyle(color = Color(0xFF61AFEF), fontWeight = FontWeight.Medium)
    private val STYLE_HTTP_VER = SpanStyle(color = Color(0xFFABB2BF))
    private val STYLE_HEADER_KEY =
        SpanStyle(color = Color(0xFFE06C75), fontWeight = FontWeight.Medium)
    private val STYLE_STRING = SpanStyle(color = Color(0xFF98C379))
    private val STYLE_NUMBER = SpanStyle(color = Color(0xFFD19A66))
    private val STYLE_TEMPLATE_VAR = SpanStyle(
        color = Color(0xFFFFB86C),
        backgroundColor = Color(0x26FFB86C),
        fontWeight = FontWeight.SemiBold
    )

    override fun onEditorSessionStarted(
        editor: EditorState,
        project: Project,
        file: File,
        disposables: DisposableScope
    ) {
        HttpSessionManager.loadProjectEnvironments(project)

        if (!HttpFileParser.isHttpFile(file)) return

        HttpSessionManager.registerEditorState(file, editor)

        fun refreshHttpDecorations() {
            val content = editor.buffer.getText()
            val doc = HttpSessionManager.updateParsedDocument(file, content)
            applySyntaxHighlighting(editor, content)
            applyFoldRegions(editor, doc)
            applyRequestGutterButtons(editor, file, doc)
        }

        refreshHttpDecorations()

        val listener = TextBufferListener {
            refreshHttpDecorations()
        }
        editor.buffer.addListener(listener)

        disposables.onDispose {
            editor.buffer.removeListener(listener)
            HttpSessionManager.unregisterEditorState(file, editor)
        }
    }

    private fun applyFoldRegions(editor: EditorState, doc: ParsedHttpDocument) {
        val regions = doc.requests.mapNotNull { req ->
            if (req.endLine > req.requestLine) {
                FoldRegion(
                    startLine = req.requestLine,
                    endLine = req.endLine,
                    placeholder = " ${req.method.label} ${req.url.take(36)}..."
                )
            } else null
        }
        editor.foldingModel.setRegions(regions)
    }

    private fun applyRequestGutterButtons(
        editor: EditorState,
        file: File,
        doc: ParsedHttpDocument
    ) {
        val existingHttpItems =
            editor.gutterManager.items.filter { it.id.startsWith(HTTP_GUTTER_PREFIX) }
        existingHttpItems.forEach { editor.gutterManager.removeItem(it.id) }

        for (request in doc.requests) {
            val methodColor = request.method.badgeColor
            val gutterItem = GutterItem(
                id = "$HTTP_GUTTER_PREFIX${request.id}-${request.requestLine}",
                line = request.requestLine,
                tooltip = "Send ${request.method.label} ${request.name}",
                onClick = {
                    val latestContent = editor.buffer.getText()
                    val latestDoc = HttpSessionManager.updateParsedDocument(file, latestContent)
                    val targetReq = latestDoc.requests.find {
                        it.requestLine == request.requestLine
                    } ?: request
                    HttpSessionManager.sendRequest(
                        spec = targetReq,
                        fileVariables = latestDoc.fileVariables,
                        openBottomSheet = true
                    )
                },
                customDraw = { bounds ->
                    val cx = bounds.left + bounds.width * 0.5f
                    val cy = bounds.top + bounds.height * 0.5f
                    val r = minOf(bounds.width, bounds.height) * 0.36f

                    drawCircle(
                        color = methodColor.copy(alpha = 0.22f),
                        radius = r * 1.18f,
                        center = Offset(cx, cy)
                    )

                    val triangle = Path().apply {
                        moveTo(cx - r * 0.42f, cy - r * 0.55f)
                        lineTo(cx + r * 0.65f, cy)
                        lineTo(cx - r * 0.42f, cy + r * 0.55f)
                        close()
                    }
                    drawPath(path = triangle, color = methodColor)
                }
            )
            editor.gutterManager.addItem(gutterItem)
        }
    }

    private fun applySyntaxHighlighting(editor: EditorState, text: String) {
        val lines = text.split("\n")
        val spansByLine = mutableMapOf<Int, List<Span>>()
        var inBody = false

        for ((lineIdx, rawLine) in lines.withIndex()) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            val lineSpans = mutableListOf<Span>()

            // 1. Separator ### or comments # / //
            if (trimmed.startsWith("###")) {
                inBody = false
                lineSpans.add(Span(0, line.length, STYLE_SEPARATOR, HTTP_SPAN_PRIORITY))
                spansByLine[lineIdx] = lineSpans
                continue
            }
            if (trimmed.startsWith("#") || trimmed.startsWith("//")) {
                lineSpans.add(Span(0, line.length, STYLE_COMMENT, HTTP_SPAN_PRIORITY))
                spansByLine[lineIdx] = lineSpans
                continue
            }

            // 2. File variable definition: @baseUrl = https://...
            val varMatch = VARIABLE_DEF_REGEX.matchEntire(line)
            if (varMatch != null) {
                val nameRange = varMatch.groups[1]!!.range
                val eqRange = varMatch.groups[2]!!.range
                val valRange = varMatch.groups[3]!!.range
                lineSpans.add(
                    Span(
                        nameRange.first,
                        nameRange.last + 1,
                        STYLE_VARIABLE,
                        HTTP_SPAN_PRIORITY
                    )
                )
                lineSpans.add(
                    Span(
                        eqRange.first,
                        eqRange.last + 1,
                        STYLE_OPERATOR,
                        HTTP_SPAN_PRIORITY
                    )
                )
                if (!valRange.isEmpty()) {
                    lineSpans.add(
                        Span(
                            valRange.first,
                            valRange.last + 1,
                            STYLE_STRING,
                            HTTP_SPAN_PRIORITY
                        )
                    )
                }
                highlightTemplateVariables(line, lineSpans)
                spansByLine[lineIdx] = lineSpans
                continue
            }

            // 3. Request line: GET https://... HTTP/1.1
            val methodMatch = METHOD_REGEX.matchEntire(line)
            if (methodMatch != null) {
                inBody = false
                val methodRange = methodMatch.groups[1]!!.range
                val urlRange = methodMatch.groups[2]!!.range
                val methodToken = methodMatch.groupValues[1]
                val methodColor =
                    org.cosmicide.plugins.http.model.HttpMethod.fromToken(methodToken)?.badgeColor
                        ?: Color(0xFF4ADE80)
                lineSpans.add(
                    Span(
                        methodRange.first,
                        methodRange.last + 1,
                        SpanStyle(color = methodColor, fontWeight = FontWeight.Bold),
                        HTTP_SPAN_PRIORITY
                    )
                )
                lineSpans.add(
                    Span(
                        urlRange.first,
                        urlRange.last + 1,
                        STYLE_URL,
                        HTTP_SPAN_PRIORITY
                    )
                )
                methodMatch.groups[3]?.range?.let { verRange ->
                    lineSpans.add(
                        Span(
                            verRange.first,
                            verRange.last + 1,
                            STYLE_HTTP_VER,
                            HTTP_SPAN_PRIORITY
                        )
                    )
                }
                highlightTemplateVariables(line, lineSpans)
                spansByLine[lineIdx] = lineSpans
                continue
            }

            // 4. Header line (when not inside JSON body)
            if (!inBody && !trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                val headerMatch = HEADER_REGEX.matchEntire(line)
                if (headerMatch != null) {
                    val keyRange = headerMatch.groups[1]!!.range
                    val colonRange = headerMatch.groups[2]!!.range
                    val valRange = headerMatch.groups[3]!!.range
                    lineSpans.add(
                        Span(
                            keyRange.first,
                            keyRange.last + 1,
                            STYLE_HEADER_KEY,
                            HTTP_SPAN_PRIORITY
                        )
                    )
                    lineSpans.add(
                        Span(
                            colonRange.first,
                            colonRange.last + 1,
                            STYLE_OPERATOR,
                            HTTP_SPAN_PRIORITY
                        )
                    )
                    if (!valRange.isEmpty()) {
                        lineSpans.add(
                            Span(
                                valRange.first,
                                valRange.last + 1,
                                STYLE_STRING,
                                HTTP_SPAN_PRIORITY
                            )
                        )
                    }
                    highlightTemplateVariables(line, lineSpans)
                    spansByLine[lineIdx] = lineSpans
                    continue
                }
            }

            // 5. JSON / Body highlighting
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                inBody = true
            }
            JSON_KEY_REGEX.findAll(line).forEach { m ->
                val r = m.groups[1]!!.range
                lineSpans.add(
                    Span(
                        (r.first - 1).coerceAtLeast(0),
                        (r.last + 2).coerceAtMost(line.length),
                        STYLE_URL,
                        HTTP_SPAN_PRIORITY
                    )
                )
            }
            JSON_STRING_VAL_REGEX.findAll(line).forEach { m ->
                val r = m.groups[1]!!.range
                lineSpans.add(Span(r.first, r.last + 1, STYLE_STRING, HTTP_SPAN_PRIORITY))
            }
            JSON_NUM_BOOL_REGEX.findAll(line).forEach { m ->
                val r = m.groups[1]!!.range
                lineSpans.add(Span(r.first, r.last + 1, STYLE_NUMBER, HTTP_SPAN_PRIORITY))
            }

            highlightTemplateVariables(line, lineSpans)
            if (lineSpans.isNotEmpty()) {
                spansByLine[lineIdx] = lineSpans
            }
        }

        editor.spanManager.setPrioritySpans(HTTP_SPAN_PRIORITY, spansByLine)
    }

    private fun highlightTemplateVariables(line: String, spans: MutableList<Span>) {
        TEMPLATE_VAR_REGEX.findAll(line).forEach { match ->
            spans.add(
                Span(
                    startColumn = match.range.first,
                    endColumn = match.range.last + 1,
                    style = STYLE_TEMPLATE_VAR,
                    priority = HTTP_SPAN_PRIORITY + 1
                )
            )
        }
    }
}

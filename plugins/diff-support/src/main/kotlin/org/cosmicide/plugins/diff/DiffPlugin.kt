package org.cosmicide.plugins.diff

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.flowOf
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.folding.FoldRegion
import org.cosmicide.editor.CustomEditorTabProvider
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorPreviewPresentation
import org.cosmicide.editor.FoldingRangeProvider
import org.cosmicide.editor.TextMateGrammarProvider
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File

class DiffPlugin : CosmicPlugin by plugin(id = "org.cosmicide.plugins.diff") {
    override fun activate(context: PluginContext) {
        val commands = context.services.require(IdeServices.COMMAND_EXECUTION)

        context.register(
            point = EditorExtensionPoints.TEXTMATE_GRAMMAR_PROVIDER,
            extension = DiffGrammarProvider,
            priority = 360
        )
        context.register(
            point = EditorExtensionPoints.CUSTOM_EDITOR_TAB_PROVIDER,
            extension = DiffPreviewProvider(context),
            priority = 360
        )
        context.register(
            point = EditorExtensionPoints.FOLDING_RANGE_PROVIDER,
            extension = DiffFoldingRangeProvider,
            priority = 360
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = DiffEditorActionProvider(context, commands),
            priority = 360
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.diff.settings",
            label = "Diff & Patch",
            description = "Configure unified diff preview rendering options"
        ) {
            section("Preview Appearance") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "showLineNumbers",
                        title = "Show old and new line numbers",
                        summary = "Display line number columns in the diff preview",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "compactMode",
                        title = "Compact diff view",
                        summary = "Use tighter vertical spacing between diff lines",
                        defaultValue = false
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.diff.statusBar",
            displayName = "Diff Summary"
        ) { statusContext ->
            val file = statusContext.activeFile
            if (file == null || file.extension.lowercase() !in DIFF_EXTENSIONS) {
                return@registerStatusBarItem flowOf(null)
            }
            val text = runCatching { file.readText() }.getOrDefault("")
            val summary = summarizeDiff(text)
            flowOf(
                StatusBarItem(
                    id = "diff.summary",
                    text = "+${summary.additions} -${summary.deletions} (${summary.files} files)",
                    icon = "info",
                    tooltip = "${summary.additions} additions, ${summary.deletions} deletions across ${summary.files} file(s)",
                    alignment = StatusBarAlignment.END,
                    priority = 135,
                    tone = StatusBarTone.ACCENT
                )
            )
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.diff.ideCommands",
            displayName = "Diff & Patch Commands",
            description = "Check or apply unified .diff / .patch files with git apply"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.diff.cmd.checkPatch",
                    title = "Diff: Check Patch (git apply --check)",
                    category = "Diff",
                    description = "Verify whether the active patch applies cleanly",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in DIFF_EXTENSIONS && ctx.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    val file = ctx.activeFile ?: return@IdeCommand
                    checkPatch(context, commands, project, file)
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.diff.cmd.applyPatch",
                    title = "Diff: Apply Patch (git apply)",
                    category = "Diff",
                    description = "Apply the active .diff/.patch file to the project workspace",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in DIFF_EXTENSIONS && ctx.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    val file = ctx.activeFile ?: return@IdeCommand
                    applyPatchWithConfirm(context, commands, project, file)
                }
            )
        }
        context.logger.info("Diff syntax highlighting, folding, preview, and patch actions registered")
    }
}

private suspend fun checkPatch(
    context: PluginContext,
    commands: CommandExecutionService,
    project: Project,
    patchFile: File
) {
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val res = commands.execute(
        CommandRequest("git", listOf("apply", "--check", patchFile.absolutePath), project.root)
    )
    ui?.notify(
        message = if (res.successful) "${patchFile.name} applies cleanly" else "Patch check failed: ${
            res.output.lineSequence().firstOrNull().orEmpty()
        }",
        severity = if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
    )
}

private suspend fun applyPatchWithConfirm(
    context: PluginContext,
    commands: CommandExecutionService,
    project: Project,
    patchFile: File
) {
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val confirmed = ui?.confirm(
        title = "Apply Patch",
        message = "Apply ${patchFile.name} to ${project.name} using git apply?",
        confirmLabel = "Apply",
        destructive = true
    ) ?: true
    if (!confirmed) return
    val res = commands.execute(
        CommandRequest("git", listOf("apply", patchFile.absolutePath), project.root)
    )
    ui?.notify(
        message = if (res.successful) "Applied ${patchFile.name}" else "git apply failed: ${
            res.output.lineSequence().firstOrNull().orEmpty()
        }",
        severity = if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
    )
}

private class DiffEditorActionProvider(
    private val context: PluginContext,
    private val commands: CommandExecutionService
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.diff.actions"
    override val displayName = "Diff & Patch Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || file.extension.lowercase() !in DIFF_EXTENSIONS) return emptyList()
        return listOf(
            EditorAction(
                id = "$id.check",
                label = "Check Patch",
                description = "Run git apply --check on ${file.name}",
                placement = EditorActionPlacement.OVERFLOW
            ) { ctx ->
                context.launch { checkPatch(context, commands, ctx.project, file) }
            },
            EditorAction(
                id = "$id.apply",
                label = "Apply Patch",
                description = "Apply ${file.name} with git apply",
                placement = EditorActionPlacement.OVERFLOW
            ) { ctx ->
                context.launch { applyPatchWithConfirm(context, commands, ctx.project, file) }
            }
        )
    }
}

private object DiffFoldingRangeProvider : FoldingRangeProvider {
    override val id = "org.cosmicide.plugins.diff.folding"
    override val displayName = "Diff Hunk Folding"
    override val priority = 360

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension in DIFF_EXTENSIONS

    override suspend fun provideFoldingRanges(context: EditorDocumentContext): List<FoldRegion> {
        val lines = context.text.lines()
        val regions = mutableListOf<FoldRegion>()
        var fileStart: Int? = null
        var hunkStart: Int? = null
        lines.forEachIndexed { idx, line ->
            when {
                line.startsWith("diff --git ") -> {
                    hunkStart?.let {
                        if (idx - 1 > it) regions += FoldRegion(
                            it,
                            idx - 1,
                            "@@ ... @@"
                        )
                    }
                    hunkStart = null
                    fileStart?.let {
                        if (idx - 1 > it) regions += FoldRegion(
                            it,
                            idx - 1,
                            "diff ..."
                        )
                    }
                    fileStart = idx
                }

                line.startsWith("@@") -> {
                    hunkStart?.let {
                        if (idx - 1 > it) regions += FoldRegion(
                            it,
                            idx - 1,
                            "@@ ... @@"
                        )
                    }
                    hunkStart = idx
                }
            }
        }
        val last = lines.lastIndex
        hunkStart?.let { if (last > it) regions += FoldRegion(it, last, "@@ ... @@") }
        fileStart?.let { if (last > it) regions += FoldRegion(it, last, "diff ...") }
        return regions.sorted()
    }
}

private object DiffGrammarProvider : TextMateGrammarProvider {
    override val id = "org.cosmicide.plugins.diff.textmate"
    override val displayName = "Diff syntax highlighting"
    override val description = "TextMate syntax highlighting for unified diff files"
    override val fileExtensions = listOf("diff", "patch")

    private val bundledGrammar: String by lazy {
        val stream = DiffPlugin::class.java.classLoader?.getResourceAsStream(GRAMMAR_RESOURCE)
            ?: DiffPlugin::class.java.getResourceAsStream("/$GRAMMAR_RESOURCE")
            ?: error("Bundled diff grammar not found: $GRAMMAR_RESOURCE")
        stream.bufferedReader().use { it.readText() }.removePrefix("\uFEFF")
    }

    override fun getGrammarJson(): String = bundledGrammar
}

private class DiffPreviewProvider(
    private val context: PluginContext
) : CustomEditorTabProvider {
    override val id = "org.cosmicide.plugins.diff.preview"
    override val displayName = "Diff preview"
    override val description = "Renders unified diffs in a GitHub-style layout"
    override val priority = 360
    override val presentation = EditorPreviewPresentation.CODE_AND_PREVIEW

    override fun supports(project: Project, file: File): Boolean {
        return file.extension.lowercase() in DIFF_EXTENSIONS
    }

    @Composable
    override fun Content(project: Project, file: File, textContent: String?) {
        val showLineNumbers by remember {
            context.settings.observeBoolean("showLineNumbers", true)
        }.collectAsState(initial = context.settings.getBoolean("showLineNumbers", true))
        val compactMode by remember {
            context.settings.observeBoolean("compactMode", false)
        }.collectAsState(initial = context.settings.getBoolean("compactMode", false))
        val rows = remember(file.absolutePath, textContent) {
            parseDiff(textContent.orEmpty())
        }
        DiffPreviewContent(rows, showLineNumbers, compactMode)
    }
}

@Composable
private fun DiffPreviewContent(
    rows: List<DiffRow>,
    showLineNumbers: Boolean,
    compactMode: Boolean
) {
    val scrollState = rememberScrollState()
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(if (compactMode) 6.dp else 12.dp)
            ) {
                rows.forEach { row -> DiffRowContent(row, showLineNumbers, compactMode) }
            }
        }
    }
}

@Composable
private fun DiffRowContent(
    row: DiffRow,
    showLineNumbers: Boolean,
    compactMode: Boolean
) {
    val textColor = when (row.kind) {
        DiffRowKind.ADDITION -> Color(0xFF1A7F37)
        DiffRowKind.DELETION -> Color(0xFFCF222E)
        DiffRowKind.HUNK -> Color(0xFF0969DA)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val backgroundColor = when (row.kind) {
        DiffRowKind.ADDITION -> Color(0x221A7F37)
        DiffRowKind.DELETION -> Color(0x22CF222E)
        else -> Color.Transparent
    }
    val verticalPad = if (compactMode) 1.dp else 3.dp
    Surface(modifier = Modifier.fillMaxWidth(), color = backgroundColor) {
        Row(modifier = Modifier.fillMaxWidth()) {
            if (showLineNumbers) {
                Text(
                    text = row.oldLine?.toString().orEmpty(),
                    modifier = Modifier
                        .padding(horizontal = 4.dp, vertical = verticalPad)
                        .weight(0.08f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Text(
                    text = row.newLine?.toString().orEmpty(),
                    modifier = Modifier
                        .padding(horizontal = 4.dp, vertical = verticalPad)
                        .weight(0.08f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
            Text(
                text = row.prefix + row.text,
                modifier = Modifier
                    .padding(horizontal = 8.dp, vertical = verticalPad)
                    .weight(if (showLineNumbers) 0.84f else 1f),
                color = textColor,
                fontFamily = FontFamily.Monospace,
                fontSize = if (compactMode) 12.sp else 13.sp
            )
        }
    }
}

internal data class DiffSummary(
    val files: Int,
    val additions: Int,
    val deletions: Int
)

internal fun summarizeDiff(content: String): DiffSummary {
    var files = 0
    var adds = 0
    var dels = 0
    content.lineSequence().forEach { line ->
        when {
            line.startsWith("+++ ") -> files++
            line.startsWith("+") && !line.startsWith("+++") -> adds++
            line.startsWith("-") && !line.startsWith("---") -> dels++
        }
    }
    return DiffSummary(files.coerceAtLeast(if (adds > 0 || dels > 0) 1 else 0), adds, dels)
}

private enum class DiffRowKind {
    HEADER,
    HUNK,
    CONTEXT,
    ADDITION,
    DELETION
}

private data class DiffRow(
    val oldLine: Int?,
    val newLine: Int?,
    val prefix: String,
    val text: String,
    val kind: DiffRowKind
)

private fun parseDiff(content: String): List<DiffRow> {
    var oldLine = 0
    var newLine = 0
    return content.lineSequence().map { line ->
        when {
            line.startsWith("@@") -> {
                val match = Regex("""@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""").find(line)
                if (match != null) {
                    oldLine = match.groupValues[1].toInt()
                    newLine = match.groupValues[2].toInt()
                }
                DiffRow(null, null, "", line, DiffRowKind.HUNK)
            }

            line.startsWith("+") && !line.startsWith("+++") ->
                DiffRow(null, newLine++, "+", line.drop(1), DiffRowKind.ADDITION)

            line.startsWith("-") && !line.startsWith("---") ->
                DiffRow(oldLine++, null, "-", line.drop(1), DiffRowKind.DELETION)

            line.startsWith(" ") ->
                DiffRow(oldLine++, newLine++, " ", line.drop(1), DiffRowKind.CONTEXT)

            else -> DiffRow(null, null, "", line, DiffRowKind.HEADER)
        }
    }.toList()
}

private val DIFF_EXTENSIONS = setOf("diff", "patch")
private const val GRAMMAR_RESOURCE = "textmate/diff.tmLanguage.json"

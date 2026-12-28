package org.cosmicide.plugins.diff

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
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
            description = "Configure unified/side-by-side diff preview rendering options"
        ) {
            section("Preview Layout") {
                add(
                    PluginSettingSpec.Choice(
                        key = KEY_VIEW_MODE,
                        title = "Default diff view mode",
                        summary = "Render changes inline (unified) or in split columns (side-by-side)",
                        defaultValue = VIEW_UNIFIED,
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(VIEW_UNIFIED, "Unified"),
                            PluginSettingSpec.ChoiceOption(VIEW_SIDE_BY_SIDE, "Side-by-Side")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_SHOW_LINE_NUMBERS,
                        title = "Show old and new line numbers",
                        summary = "Display line number columns in the diff preview",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_COMPACT_MODE,
                        title = "Compact diff view",
                        summary = "Use tighter vertical spacing between diff lines",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_SOFT_WRAP,
                        title = "Wrap long lines",
                        summary = "Wrap long diff lines instead of scrolling horizontally",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = KEY_FONT_SIZE,
                        title = "Preview font size",
                        summary = "Font size (sp) in the diff preview",
                        defaultValue = 12,
                        minValue = 9,
                        maxValue = 20,
                        step = 1,
                        unitSuffix = " sp"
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
            flow {
                val summary = withContext(Dispatchers.IO) {
                    val text = runCatching {
                        if (file.length() <= 2 * 1024 * 1024) file.readText() else ""
                    }.getOrDefault("")
                    summarizeDiff(text)
                }
                emit(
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
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.diff.ideCommands",
            displayName = "Diff & Patch Commands",
            description = "Check, apply, or reverse unified .diff / .patch files with git apply"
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
                    applyPatchWithConfirm(context, commands, project, file, reverse = false)
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.diff.cmd.reversePatch",
                    title = "Diff: Reverse Patch (git apply -R)",
                    category = "Diff",
                    description = "Revert the active .diff/.patch file from the project workspace",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in DIFF_EXTENSIONS && ctx.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    val file = ctx.activeFile ?: return@IdeCommand
                    applyPatchWithConfirm(context, commands, project, file, reverse = true)
                }
            )
        }
        context.logger.info("Diff syntax highlighting, folding, preview, and patch actions registered")
    }

    companion object {
        const val KEY_VIEW_MODE = "viewMode"
        const val KEY_SHOW_LINE_NUMBERS = "showLineNumbers"
        const val KEY_COMPACT_MODE = "compactMode"
        const val KEY_SOFT_WRAP = "softWrap"
        const val KEY_FONT_SIZE = "fontSizeSp"
        const val VIEW_UNIFIED = "unified"
        const val VIEW_SIDE_BY_SIDE = "side-by-side"
    }
}

private suspend fun checkPatch(
    context: PluginContext,
    commands: CommandExecutionService,
    project: Project,
    patchFile: File
) {
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val rootCanonical = project.root.canonicalFile
    val patchCanonical = patchFile.canonicalFile
    if (!patchCanonical.toPath().startsWith(rootCanonical.toPath())) {
        ui?.notify("Patch file is outside the active project", NotificationSeverity.ERROR)
        return
    }
    val res = withContext(Dispatchers.IO) {
        commands.execute(
            CommandRequest("git", listOf("apply", "--check", "--", patchCanonical.absolutePath), rootCanonical)
        )
    }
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
    patchFile: File,
    reverse: Boolean
) {
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val rootCanonical = project.root.canonicalFile
    val patchCanonical = patchFile.canonicalFile
    if (!patchCanonical.toPath().startsWith(rootCanonical.toPath())) {
        ui?.notify("Patch file is outside the active project", NotificationSeverity.ERROR)
        return
    }
    val verb = if (reverse) "Reverse" else "Apply"
    val confirmed = ui?.confirm(
        title = "$verb Patch",
        message = "$verb ${patchFile.name} ${if (reverse) "from" else "to"} ${project.name} using git apply${if (reverse) " -R" else ""}?",
        confirmLabel = verb,
        destructive = true
    ) ?: false
    if (!confirmed) return
    val args = if (reverse) {
        listOf("apply", "-R", "--", patchCanonical.absolutePath)
    } else {
        listOf("apply", "--", patchCanonical.absolutePath)
    }
    val res = withContext(Dispatchers.IO) {
        commands.execute(CommandRequest("git", args, rootCanonical))
    }
    ui.notify(
        message = if (res.successful) "${if (reverse) "Reversed" else "Applied"} ${patchFile.name}"
        else "git apply failed: ${res.output.lineSequence().firstOrNull().orEmpty()}",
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
                context.launch { applyPatchWithConfirm(context, commands, ctx.project, file, reverse = false) }
            },
            EditorAction(
                id = "$id.reverse",
                label = "Reverse Patch",
                description = "Revert ${file.name} with git apply -R",
                placement = EditorActionPlacement.OVERFLOW
            ) { ctx ->
                context.launch { applyPatchWithConfirm(context, commands, ctx.project, file, reverse = true) }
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
        val regions = mutableListOf<FoldRegion>()
        var fileStart: Int? = null
        var hunkStart: Int? = null
        var idx = 0
        for (line in context.text.lineSequence()) {
            when {
                line.startsWith("diff --git ") -> {
                    hunkStart?.let { if (idx - 1 > it) regions += FoldRegion(it, idx - 1, "@@ ... @@") }
                    hunkStart = null
                    fileStart?.let { if (idx - 1 > it) regions += FoldRegion(it, idx - 1, "diff ...") }
                    fileStart = idx
                }
                line.startsWith("@@") -> {
                    hunkStart?.let { if (idx - 1 > it) regions += FoldRegion(it, idx - 1, "@@ ... @@") }
                    hunkStart = idx
                }
            }
            idx++
        }
        val last = idx - 1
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
    override val description = "Renders unified and side-by-side diffs"
    override val priority = 360
    override val presentation = EditorPreviewPresentation.CODE_AND_PREVIEW

    override fun supports(project: Project, file: File): Boolean =
        file.extension.lowercase() in DIFF_EXTENSIONS

    @Composable
    override fun Content(project: Project, file: File, textContent: String?) {
        val defaultViewMode = remember {
            context.settings.getString(DiffPlugin.KEY_VIEW_MODE, DiffPlugin.VIEW_UNIFIED)
        }
        val viewModePref by remember {
            context.settings.observeString(DiffPlugin.KEY_VIEW_MODE, DiffPlugin.VIEW_UNIFIED)
        }.collectAsState(initial = defaultViewMode)
        val showLineNumbers by remember {
            context.settings.observeBoolean(DiffPlugin.KEY_SHOW_LINE_NUMBERS, true)
        }.collectAsState(initial = true)
        val compactMode by remember {
            context.settings.observeBoolean(DiffPlugin.KEY_COMPACT_MODE, false)
        }.collectAsState(initial = false)
        val softWrap by remember {
            context.settings.observeBoolean(DiffPlugin.KEY_SOFT_WRAP, true)
        }.collectAsState(initial = true)
        val fontSizeSp by remember {
            context.settings.observeInt(DiffPlugin.KEY_FONT_SIZE, 12)
        }.collectAsState(initial = 12)

        var activeMode by remember(viewModePref) { mutableStateOf(viewModePref) }
        var rows by remember(file.absolutePath) { mutableStateOf<List<DiffRow>>(emptyList()) }
        var sideBySideRows by remember(file.absolutePath) { mutableStateOf<List<SideBySideRow>>(emptyList()) }

        LaunchedEffect(file.absolutePath, textContent) {
            val sourceText = textContent ?: withContext(Dispatchers.IO) {
                runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            }
            val parsed = withContext(Dispatchers.Default) {
                parseDiff(sourceText)
            }
            rows = parsed
            sideBySideRows = withContext(Dispatchers.Default) {
                buildSideBySideRows(parsed)
            }
        }

        val summary = remember(rows) {
            var files = 0
            var adds = 0
            var dels = 0
            for (r in rows) {
                when (r.kind) {
                    DiffRowKind.FILE_HEADER -> if (r.text.startsWith("+++ ")) files++
                    DiffRowKind.ADDITION -> adds++
                    DiffRowKind.DELETION -> dels++
                    else -> Unit
                }
            }
            DiffSummary(files.coerceAtLeast(if (adds > 0 || dels > 0) 1 else 0), adds, dels)
        }

        DiffPreviewContent(
            rows = rows,
            sideBySideRows = sideBySideRows,
            summary = summary,
            sideBySide = activeMode == DiffPlugin.VIEW_SIDE_BY_SIDE,
            showLineNumbers = showLineNumbers,
            compactMode = compactMode,
            softWrap = softWrap,
            fontSizeSp = fontSizeSp,
            onToggleMode = {
                activeMode = if (activeMode == DiffPlugin.VIEW_SIDE_BY_SIDE) {
                    DiffPlugin.VIEW_UNIFIED
                } else {
                    DiffPlugin.VIEW_SIDE_BY_SIDE
                }
            }
        )
    }
}

@Composable
private fun DiffPreviewContent(
    rows: List<DiffRow>,
    sideBySideRows: List<SideBySideRow>,
    summary: DiffSummary,
    sideBySide: Boolean,
    showLineNumbers: Boolean,
    compactMode: Boolean,
    softWrap: Boolean,
    fontSizeSp: Int,
    onToggleMode: () -> Unit
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val palette = remember(dark) { DiffPalette.forTheme(dark) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${summary.files} file(s)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "+${summary.additions}",
                            color = palette.addText,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "-${summary.deletions}",
                            color = palette.delText,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = !sideBySide,
                            onClick = { if (sideBySide) onToggleMode() },
                            label = { Text("Unified", style = MaterialTheme.typography.labelSmall) }
                        )
                        FilterChip(
                            selected = sideBySide,
                            onClick = { if (!sideBySide) onToggleMode() },
                            label = { Text("Side-by-Side", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
            HorizontalDivider()

            val horizontalModifier = if (softWrap) Modifier else Modifier.horizontalScroll(rememberScrollState())
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .then(horizontalModifier),
                contentPadding = PaddingValues(if (compactMode) 4.dp else 8.dp)
            ) {
                if (sideBySide) {
                    items(sideBySideRows) { pair ->
                        SideBySideRowContent(pair, showLineNumbers, compactMode, softWrap, fontSizeSp, palette)
                    }
                } else {
                    items(rows) { row ->
                        DiffRowContent(row, showLineNumbers, compactMode, softWrap, fontSizeSp, palette)
                    }
                }
            }
        }
    }
}

private data class DiffPalette(
    val addText: Color,
    val addBg: Color,
    val delText: Color,
    val delBg: Color,
    val hunkText: Color,
    val hunkBg: Color,
    val headerBg: Color
) {
    companion object {
        fun forTheme(dark: Boolean): DiffPalette = if (dark) {
            DiffPalette(
                addText = Color(0xFF7EE787),
                addBg = Color(0xFF143821),
                delText = Color(0xFFFFA198),
                delBg = Color(0xFF421A1D),
                hunkText = Color(0xFF79C0FF),
                hunkBg = Color(0xFF1A2D45),
                headerBg = Color(0xFF21262D)
            )
        } else {
            DiffPalette(
                addText = Color(0xFF116329),
                addBg = Color(0xFFE6FFEC),
                delText = Color(0xFF82071E),
                delBg = Color(0xFFFFEBE9),
                hunkText = Color(0xFF0550AE),
                hunkBg = Color(0xFFDDF4FF),
                headerBg = Color(0xFFF6F8FA)
            )
        }
    }
}

@Composable
private fun DiffRowContent(
    row: DiffRow,
    showLineNumbers: Boolean,
    compactMode: Boolean,
    softWrap: Boolean,
    fontSizeSp: Int,
    palette: DiffPalette
) {
    val textColor = when (row.kind) {
        DiffRowKind.ADDITION -> palette.addText
        DiffRowKind.DELETION -> palette.delText
        DiffRowKind.HUNK -> palette.hunkText
        DiffRowKind.FILE_HEADER -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    val backgroundColor = when (row.kind) {
        DiffRowKind.ADDITION -> palette.addBg
        DiffRowKind.DELETION -> palette.delBg
        DiffRowKind.HUNK -> palette.hunkBg
        DiffRowKind.FILE_HEADER -> palette.headerBg
        else -> Color.Transparent
    }
    val verticalPad = if (compactMode) 1.dp else 3.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .padding(vertical = verticalPad)
    ) {
        if (showLineNumbers) {
            Text(
                text = row.oldLine?.toString().orEmpty().padStart(4),
                modifier = Modifier.width(38.dp).padding(end = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
                fontSize = (fontSizeSp - 1).coerceAtLeast(8).sp
            )
            Text(
                text = row.newLine?.toString().orEmpty().padStart(4),
                modifier = Modifier.width(38.dp).padding(end = 6.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
                fontSize = (fontSizeSp - 1).coerceAtLeast(8).sp
            )
        }
        Text(
            text = row.prefix + row.text,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (row.kind == DiffRowKind.FILE_HEADER) FontWeight.SemiBold else FontWeight.Normal,
            fontSize = fontSizeSp.sp,
            softWrap = softWrap,
            overflow = if (softWrap) TextOverflow.Clip else TextOverflow.Visible,
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
        )
    }
}

@Composable
private fun SideBySideRowContent(
    pair: SideBySideRow,
    showLineNumbers: Boolean,
    compactMode: Boolean,
    softWrap: Boolean,
    fontSizeSp: Int,
    palette: DiffPalette
) {
    val verticalPad = if (compactMode) 1.dp else 3.dp
    if (pair.fullWidthBanner != null) {
        val isHunk = pair.fullWidthBanner.kind == DiffRowKind.HUNK
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isHunk) palette.hunkBg else palette.headerBg)
                .padding(horizontal = 8.dp, vertical = verticalPad + 1.dp)
        ) {
            Text(
                text = pair.fullWidthBanner.text,
                color = if (isHunk) palette.hunkText else MaterialTheme.colorScheme.primary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = fontSizeSp.sp
            )
        }
        return
    }
    Row(modifier = Modifier.fillMaxWidth()) {
        SideCell(
            row = pair.left,
            lineNum = pair.left?.oldLine,
            showLineNumbers = showLineNumbers,
            verticalPad = verticalPad,
            softWrap = softWrap,
            fontSizeSp = fontSizeSp,
            palette = palette,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(4.dp))
        SideCell(
            row = pair.right,
            lineNum = pair.right?.newLine,
            showLineNumbers = showLineNumbers,
            verticalPad = verticalPad,
            softWrap = softWrap,
            fontSizeSp = fontSizeSp,
            palette = palette,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun SideCell(
    row: DiffRow?,
    lineNum: Int?,
    showLineNumbers: Boolean,
    verticalPad: androidx.compose.ui.unit.Dp,
    softWrap: Boolean,
    fontSizeSp: Int,
    palette: DiffPalette,
    modifier: Modifier
) {
    val bg = when (row?.kind) {
        DiffRowKind.DELETION -> palette.delBg
        DiffRowKind.ADDITION -> palette.addBg
        else -> Color.Transparent
    }
    val fg = when (row?.kind) {
        DiffRowKind.DELETION -> palette.delText
        DiffRowKind.ADDITION -> palette.addText
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = modifier
            .background(bg)
            .padding(vertical = verticalPad, horizontal = 4.dp)
    ) {
        if (showLineNumbers) {
            Text(
                text = lineNum?.toString().orEmpty().padStart(4),
                modifier = Modifier.width(34.dp).padding(end = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
                fontSize = (fontSizeSp - 1).coerceAtLeast(8).sp
            )
        }
        Text(
            text = row?.let { it.prefix + it.text }.orEmpty(),
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontSize = fontSizeSp.sp,
            softWrap = softWrap,
            modifier = Modifier.weight(1f)
        )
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
    FILE_HEADER,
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

private data class SideBySideRow(
    val left: DiffRow? = null,
    val right: DiffRow? = null,
    val fullWidthBanner: DiffRow? = null
)

private fun buildSideBySideRows(rows: List<DiffRow>): List<SideBySideRow> {
    val out = mutableListOf<SideBySideRow>()
    val pendingDels = ArrayDeque<DiffRow>()
    val pendingAdds = ArrayDeque<DiffRow>()

    fun flushPending() {
        while (pendingDels.isNotEmpty() || pendingAdds.isNotEmpty()) {
            out += SideBySideRow(
                left = pendingDels.removeFirstOrNull(),
                right = pendingAdds.removeFirstOrNull()
            )
        }
    }

    for (row in rows) {
        when (row.kind) {
            DiffRowKind.DELETION -> pendingDels.addLast(row)
            DiffRowKind.ADDITION -> pendingAdds.addLast(row)
            DiffRowKind.CONTEXT -> {
                flushPending()
                out += SideBySideRow(left = row, right = row)
            }
            DiffRowKind.HUNK, DiffRowKind.FILE_HEADER, DiffRowKind.HEADER -> {
                flushPending()
                out += SideBySideRow(fullWidthBanner = row)
            }
        }
    }
    flushPending()
    return out
}

private fun parseDiff(content: String): List<DiffRow> {
    var oldLine = 0
    var newLine = 0
    return content.lineSequence().map { line ->
        when {
            line.startsWith("@@") -> {
                val match = HUNK_HEADER_REGEX.find(line)
                if (match != null) {
                    oldLine = match.groupValues[1].toIntOrNull() ?: oldLine
                    newLine = match.groupValues[2].toIntOrNull() ?: newLine
                }
                DiffRow(null, null, "", line, DiffRowKind.HUNK)
            }

            line.startsWith("diff --git ") || line.startsWith("--- ") || line.startsWith("+++ ") ->
                DiffRow(null, null, "", line, DiffRowKind.FILE_HEADER)

            line.startsWith("+") ->
                DiffRow(null, newLine++, "+", line.drop(1), DiffRowKind.ADDITION)

            line.startsWith("-") ->
                DiffRow(oldLine++, null, "-", line.drop(1), DiffRowKind.DELETION)

            line.startsWith(" ") ->
                DiffRow(oldLine++, newLine++, " ", line.drop(1), DiffRowKind.CONTEXT)

            else -> DiffRow(null, null, "", line, DiffRowKind.HEADER)
        }
    }.toList()
}

private val HUNK_HEADER_REGEX = Regex("""@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")
private val DIFF_EXTENSIONS = setOf("diff", "patch")
private const val GRAMMAR_RESOURCE = "textmate/diff.tmLanguage.json"

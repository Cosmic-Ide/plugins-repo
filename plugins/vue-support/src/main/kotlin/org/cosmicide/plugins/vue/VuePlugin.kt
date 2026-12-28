package org.cosmicide.plugins.vue

import kotlinx.coroutines.flow.flowOf
import org.cosmicide.command.registerCommand
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.LspServerConnection
import org.cosmicide.editor.LspServerDefinition
import org.cosmicide.editor.LspServerProvider
import org.cosmicide.editor.LspServerRequest
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.isPluginActive
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.ToolProcessService
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

class VuePlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.vue",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.vue.installToolchain",
            label = "Install Vue Language Server",
            command = """
                set -e
                pacman -Sy --needed --noconfirm vue-language-server
            """.trimIndent(),
            description = "Install vue-language-server using pacman."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val processService = context.services.require(IdeServices.TOOL_PROCESS)
        val query =
            VuePlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
                ?: VuePlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                    ?.bufferedReader()?.use { it.readText() }
                ?: error("Vue highlights.scm not found")

        val treeSitterPointer = runCatching { VueTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Vue Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.vue.lsp.treesitter.vue",
            displayName = "Vue language support TreeSitter (vue)",
            languageId = "vue",
            highlightQuery = query,
            languagePointer = treeSitterPointer,
            priority = 350,
            "vue"
        )

        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = VueLspServerProvider(processService, context, context.logger, query),
            priority = 350
        )

        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = VueSfcCompletionProvider(context),
            priority = 350
        )

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.vue.settings",
            label = "Vue (Volar)",
            description = "Configure Vue 3 language server, TypeScript SDK, and SFC snippet preferences"
        ) {
            section("Vue Language Support") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable Vue language server",
                        summary = "Provide diagnostics, completion, and hover via vue-language-server",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable Vue inlay hints",
                        summary = "Display inline prop and slot type hints",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "scriptSetupTypeScript",
                        title = "Default SFC snippets to TypeScript",
                        summary = "Use <script setup lang=\"ts\"> in Vue SFC completions",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "tsdkPath",
                        title = "Custom TypeScript SDK (tsdk) path",
                        summary = "Leave blank to auto-detect node_modules/typescript/lib",
                        defaultValue = "",
                        placeholder = "/usr/lib/node_modules/typescript/lib"
                    )
                )
            }
        }

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.vue.statusBar",
            displayName = "Vue Status"
        ) { statusContext ->
            if (!statusContext.activeFile?.extension.equals("vue", ignoreCase = true)) {
                return@registerStatusBarItem flowOf(null)
            }
            flowOf(
                StatusBarItem(
                    id = "vue.status",
                    text = "Vue 3 (Volar)",
                    icon = "code",
                    tooltip = "Vue Single File Component intelligence active",
                    alignment = StatusBarAlignment.END,
                    priority = 140
                )
            )
        }

        context.registerCommand(
            id = "org.cosmicide.plugins.vue.cmd.installToolchain",
            title = "Vue: Install Language Server",
            category = "Vue",
            description = "Install vue-language-server via pacman"
        ) { cmdContext ->
            val workDir = cmdContext.project?.root ?: File("/")
            val terminal = context.services.get(IdeServices.TERMINAL)
            val opened = terminal?.openTerminal(
                title = "Install Vue LSP",
                workingDirectory = workDir,
                command = "bash",
                arguments = listOf(
                    "-lc",
                    "set -e && pacman -Sy --needed --noconfirm vue-language-server"
                )
            ) == true
            if (!opened) {
                context.services.get(IdeServices.USER_INTERACTION)?.notify(
                    message = "Unable to open terminal to install vue-language-server.",
                    severity = NotificationSeverity.WARNING
                )
            }
        }

        val webActive = context.isPluginActive("org.cosmicide.plugins.web")
        context.logger.info("Vue language support registered (Web Support: ${if (webActive) "active" else "configured"})")
    }
}

private object VueTreeSitterNative {
    private const val LIBRARY = "vue_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private class VueLspServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger,
    private val query: String
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.vue.lsp"
    override val displayName = "Vue language support"
    override val description = "Vue 3 Single File Component intelligence via vue-language-server"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean =
        context.settings.getBoolean("enableLsp", true) &&
                request.extension.equals("vue", ignoreCase = true)

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        val tsdk = resolveTypeScriptLib(request.project.root, context.settings.getString("tsdkPath", ""))
        val initOptions = tsdk?.let { mapOf("typescript" to mapOf("tsdk" to it)) }
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("vue"),
            displayName = "vue-language-server",
            connectionFactory = { req -> VueLspConnection(processes, req, logger) },
            initializationOptions = initOptions,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 60_000,
            treeSitterHighlightQueries = mapOf("vue" to query)
        )
    }
}

private fun resolveTypeScriptLib(projectRoot: File, configuredPath: String): String? {
    val explicit = configuredPath.trim()
    if (explicit.isNotEmpty()) return explicit
    val candidates = buildList {
        add(projectRoot.resolve("node_modules/typescript/lib"))
        System.getenv("PREFIX")?.takeIf { it.isNotBlank() }?.let { prefix ->
            add(File(prefix, "lib/node_modules/typescript/lib"))
        }
        System.getenv("COSMIC_ARCH_ROOT")?.takeIf { it.isNotBlank() }?.let { archRoot ->
            add(File(archRoot, "usr/lib/node_modules/typescript/lib"))
            add(File(archRoot, "usr/local/lib/node_modules/typescript/lib"))
        }
    }
    return candidates.firstOrNull { it.isDirectory }?.absolutePath
}

private class VueLspConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "vue-language-server connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "vue-language-server",
                arguments = listOf("--stdio"),
                workingDirectory = request.project.root
            ),
            redirectErrorStream = false
        ).also { started ->
            Thread {
                runCatching { started.errorStream.bufferedReader().useLines { lines -> lines.forEach(logger::debug) } }
            }.apply {
                name = "Vue-LSP-Stderr"
                isDaemon = true
                start()
            }
            logger.info("vue-language-server started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "vue-language-server has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "vue-language-server has not started" }.inputStream

    override val isClosed: Boolean
        get() = process?.isAlive != true

    @Synchronized
    override fun close() {
        val running = process ?: return
        process = null
        runCatching { running.outputStream.close() }
        runCatching { running.inputStream.close() }
        runCatching { running.errorStream.close() }
        if (running.isAlive) {
            val exited = runCatching { running.waitFor(3, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited && running.isAlive) {
                running.destroy()
                if (runCatching { !running.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true) && running.isAlive) {
                    running.destroyForcibly()
                }
            }
        }
    }
}

private class VueSfcCompletionProvider(
    private val context: PluginContext
) : CompletionProvider {
    override val id = "org.cosmicide.plugins.vue.completions"
    override val displayName = "Vue 3 SFC Snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension.equals("vue", ignoreCase = true)

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val useTs = this.context.settings.getBoolean("scriptSetupTypeScript", true)
        val scriptTag = if (useTs) "<script setup lang=\"ts\">" else "<script setup>"
        val items = listOf(
            CompletionItem(
                label = "vbase",
                kind = CompletionItemKind.Snippet,
                detail = "Vue 3 SFC template",
                insertText = "<template>\n  <div>\n    \$0\n  </div>\n</template>\n\n$scriptTag\n\n</script>\n\n<style scoped>\n\n</style>\n",
                isSnippet = true
            ),
            CompletionItem(
                label = "vref",
                kind = CompletionItemKind.Snippet,
                detail = "Vue ref()",
                insertText = "const \${1:state} = ref(\$0)",
                isSnippet = true
            ),
            CompletionItem(
                label = "vcomputed",
                kind = CompletionItemKind.Snippet,
                detail = "Vue computed()",
                insertText = "const \${1:derived} = computed(() => \$0)",
                isSnippet = true
            ),
            CompletionItem(
                label = "vonmounted",
                kind = CompletionItemKind.Snippet,
                detail = "Vue onMounted()",
                insertText = "onMounted(() => {\n  \$0\n})",
                isSnippet = true
            ),
            CompletionItem(
                label = "vwatch",
                kind = CompletionItemKind.Snippet,
                detail = "Vue watch()",
                insertText = "watch(\${1:source}, (\${2:newVal}) => {\n  \$0\n})",
                isSnippet = true
            )
        )
        return if (prefix.isBlank()) items else items.filter {
            it.label.startsWith(
                prefix,
                ignoreCase = true
            )
        }
    }
}

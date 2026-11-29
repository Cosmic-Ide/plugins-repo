package org.cosmicide.plugins.vue

import kotlinx.coroutines.flow.flowOf
import org.cosmicide.command.registerCommand
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.registerLspServer
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.isPluginActive
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.IdeServices
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File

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
        val query =
            VuePlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
                ?: VuePlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                    ?.bufferedReader()?.use { it.readText() }
                ?: error("Vue highlights.scm not found")

        context.registerLspServer(
            id = "org.cosmicide.plugins.vue.lsp",
            displayName = "Vue language support"
        ) {
            command = "vue-language-server"
            args = listOf("--stdio")
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true)

            registerTreeSitter(query, "vue", languageId = "vue")
        }

        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = VueSfcCompletionProvider(context),
            priority = 350
        )

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.vue.settings",
            label = "Vue (Volar)",
            description = "Configure Vue 3 language server and SFC snippet preferences"
        ) {
            section("Vue Language Support") {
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

private class VueSfcCompletionProvider(
    private val context: PluginContext
) : CompletionProvider {
    override val id = "org.cosmicide.plugins.vue.completions"
    override val displayName = "Vue 3 SFC Snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension == "vue"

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
                insertText = "$scriptTag\n\n</script>\n\n<template>\n  <div></div>\n</template>\n\n<style scoped>\n\n</style>\n",
                isSnippet = true
            ),
            CompletionItem(
                label = "vref",
                kind = CompletionItemKind.Snippet,
                detail = "Vue ref()",
                insertText = "const state = ref(null)",
                isSnippet = true
            ),
            CompletionItem(
                label = "vcomputed",
                kind = CompletionItemKind.Snippet,
                detail = "Vue computed()",
                insertText = "const derived = computed(() => )",
                isSnippet = true
            ),
            CompletionItem(
                label = "vonmounted",
                kind = CompletionItemKind.Snippet,
                detail = "Vue onMounted()",
                insertText = "onMounted(() => {\n  \n})",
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

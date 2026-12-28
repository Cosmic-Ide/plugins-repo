package org.cosmicide.plugins.dap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorContextMenuContext
import org.cosmicide.editor.EditorContextMenuItem
import org.cosmicide.editor.EditorContextMenuProvider
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorTextActionContext
import org.cosmicide.editor.EditorTextActionItem
import org.cosmicide.editor.EditorTextActionProvider
import org.cosmicide.editor.subscribeEditorSession
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugins.dap.protocol.DapSessionState
import org.cosmicide.plugins.dap.session.DapLaunchConfigStore
import org.cosmicide.plugins.dap.session.DapSessionManager
import org.cosmicide.plugins.dap.ui.DapFloatingOverlayProvider
import org.cosmicide.plugins.dap.ui.DapPluginScreenProvider
import org.cosmicide.plugins.dap.ui.DapToolWindowProvider
import org.cosmicide.project.Project
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.UiExtensionPoints
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File

/**
 * Core Cosmic IDE plugin providing the Debug Adapter Protocol (DAP) client engine,
 * editor gutter breakpoint & inline variable bridge, floating stepping toolbar,
 * and bottom Debugger tool window.
 *
 * Language-specific DAP debuggers are contributed modularly by individual language plugins
 * via the inter-plugin `ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java)`
 * and `PluginEvents` topic `"dap.adapter.register"`.
 */
class DapPlugin : CosmicPlugin by plugin(
    id = PLUGIN_ID,
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.dap.installAdapters",
            label = "Install Debug Adapters (GDB, LLDB, debugpy, Delve)",
            command = "pacman -Sy --needed --noconfirm gdb lldb python-debugpy delve",
            description = "Install common DAP debuggers for C/C++, Rust, Zig, Swift, Python, and Go."
        )
    )
) {

    override fun activate(context: PluginContext) {
        DapSessionManager.init(context)
        context.registerDisposable { DapSessionManager.shutdown() }

        // 0. Track active editor sessions for cursor line & in-memory buffer inspection
        context.subscribeEditorSession(
            id = "org.cosmicide.plugins.dap.editorSession",
            displayName = "DAP Editor Session Tracker",
            priority = 500
        ) { editor, _, file, disposables ->
            DapSessionManager.registerEditorState(file, editor)
            disposables.onDispose {
                DapSessionManager.unregisterEditorState(file, editor)
            }
        }

        // 1. Register the bottom Editor Tool Window "Debugger" tab
        context.register(
            point = UiExtensionPoints.TOOL_WINDOW_PROVIDER,
            extension = DapToolWindowProvider,
            priority = 500
        )

        // 2. Register the floating Editor Stepping Overlay bar
        context.register(
            point = UiExtensionPoints.OVERLAY_PROVIDER,
            extension = DapFloatingOverlayProvider,
            priority = 500
        )

        // 3. Register full-screen DAP Visual Debugger plugin screen
        context.register(
            point = UiExtensionPoints.PLUGIN_SCREEN,
            extension = DapPluginScreenProvider,
            priority = 500
        )

        // 4. Register Editor Toolbar menu actions
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = DapEditorActionProvider,
            priority = 500
        )

        // 5. Register Editor Context Menu (long-press / right-click) actions
        context.register(
            point = EditorExtensionPoints.CONTEXT_MENU_PROVIDER,
            extension = DapContextMenuProvider,
            priority = 500
        )

        // 6. Register Editor Selection Floating Text actions
        context.register(
            point = EditorExtensionPoints.TEXT_ACTION_PROVIDER,
            extension = DapTextActionProvider,
            priority = 500
        )

        // 7. Register Command Palette commands
        context.registerCommands(
            id = "org.cosmicide.plugins.dap.ideCommands",
            displayName = "DAP Visual Debugger Commands",
            description = "Start, stop, step, toggle breakpoints, and configure DAP debugging",
            priority = 500
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.startDebug",
                    title = "Debugger: Start / Restart DAP Session",
                    category = "Debugger",
                    description = "Start or restart a Debug Adapter Protocol visual debugging session",
                    isEnabled = { it.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    DapSessionManager.startAutoDebugSession(project, ctx.activeFile)
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.stopDebug",
                    title = "Debugger: Stop Session",
                    category = "Debugger",
                    description = "Terminate the active DAP debugging session",
                    isEnabled = { DapSessionManager.sessionState.value.isActive }
                ) {
                    DapSessionManager.stopSession()
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.continue",
                    title = "Debugger: Continue Execution",
                    category = "Debugger",
                    description = "Resume execution in the active debug session",
                    isEnabled = { DapSessionManager.sessionState.value.isActive }
                ) {
                    DapSessionManager.continueExecution()
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.stepOver",
                    title = "Debugger: Step Over",
                    category = "Debugger",
                    description = "Step over the current line",
                    isEnabled = { DapSessionManager.sessionState.value.isActive }
                ) {
                    DapSessionManager.stepOver()
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.stepInto",
                    title = "Debugger: Step Into",
                    category = "Debugger",
                    description = "Step into the called function",
                    isEnabled = { DapSessionManager.sessionState.value.isActive }
                ) {
                    DapSessionManager.stepInto()
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.stepOut",
                    title = "Debugger: Step Out",
                    category = "Debugger",
                    description = "Step out of the current stack frame",
                    isEnabled = { DapSessionManager.sessionState.value.isActive }
                ) {
                    DapSessionManager.stepOut()
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.toggleBreakpoint",
                    title = "Debugger: Toggle Breakpoint at Cursor",
                    category = "Debugger",
                    description = "Toggle a DAP line breakpoint at the current editor cursor line",
                    isEnabled = { it.activeFile != null }
                ) { ctx ->
                    val target = ctx.activeFile ?: return@IdeCommand
                    val line = ctx.activeEditor?.cursorPosition?.line
                        ?: DapSessionManager.getCursorLine(target)
                        ?: 0
                    DapSessionManager.toggleBreakpoint(target, line)
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.openPanel",
                    title = "Debugger: Open Debugger Panel",
                    category = "Debugger",
                    description = "Open the bottom DAP Visual Debugger tool window"
                ) {
                    DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.dap.cmd.configureLaunchJson",
                    title = "Debugger: Configure launch.json",
                    category = "Debugger",
                    description = "Create or open .cosmic/launch.json for custom DAP adapter settings",
                    isEnabled = { it.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    val launchFile = withContext(Dispatchers.IO) {
                        DapLaunchConfigStore.ensureDefaultLaunchJson(
                            project,
                            ctx.activeFile,
                            DapSessionManager.discoverProviders()
                        )
                    }
                    DapSessionManager.reloadProjectConfigs(project, ctx.activeFile)
                    ctx.openFile(launchFile, 0, 0)
                }
            )
        }

        // 8. Register declarative settings
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.dap.settings",
            label = "Visual Debugger (DAP)",
            description = "Configure Debug Adapter Protocol behavior, console limits, and diagnostics"
        ) {
            section("Session & Editor") {
                add(
                    PluginSettingSpec.Toggle(
                        key = DapSessionManager.SETTING_AUTO_OPEN_DEBUGGER,
                        title = "Auto-open Debugger panel on launch",
                        summary = "Open the bottom Debugger tool window when a debug session starts",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = DapSessionManager.SETTING_STOP_ON_ENTRY_DEFAULT,
                        title = "Stop on entry by default",
                        summary = "Pause execution at the entry point for all launch configurations",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = DapSessionManager.SETTING_SHOW_INLINE_VALUES,
                        title = "Show inline variable values",
                        summary = "Annotate active lines with variable values while paused",
                        defaultValue = true
                    )
                )
            }
            section("Protocol & Console") {
                add(
                    PluginSettingSpec.IntSlider(
                        key = DapSessionManager.SETTING_MAX_CONSOLE_LINES,
                        title = "Max debug console entries",
                        summary = "Maximum lines retained in the Debug Console buffer",
                        defaultValue = 500,
                        minValue = 100,
                        maxValue = 2000,
                        step = 100,
                        unitSuffix = " lines"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = DapSessionManager.SETTING_VERBOSE_PROTOCOL_LOGS,
                        title = "Verbose DAP protocol logs",
                        summary = "Log raw DAP JSON-RPC wire frames to the Debug Console",
                        defaultValue = false
                    )
                )
            }
        }

        // 9. Register reactive DAP status bar item
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.dap.statusBar",
            displayName = "DAP Debugger Status"
        ) { statusContext ->
            val projectRoot = runCatching {
                statusContext.project.root.canonicalFile.absolutePath
            }.getOrElse { statusContext.project.root.absolutePath }
            combine(
                DapSessionManager.sessionState,
                DapSessionManager.sessionProjectPath,
                DapSessionManager.breakpointsFlow()
            ) { state, sessionProjectRoot, bpMap ->
                val isCurrentProjectSession = sessionProjectRoot == projectRoot
                val bpCount = bpMap.entries.sumOf { (path, list) ->
                    if (path.startsWith(projectRoot)) list.size else 0
                }
                when {
                    isCurrentProjectSession && state == DapSessionState.PAUSED -> StatusBarItem(
                        id = "dap.status",
                        text = "DAP · Paused",
                        icon = "bug",
                        tooltip = "Debugger paused — tap to open Debugger panel",
                        alignment = StatusBarAlignment.END,
                        priority = 190,
                        tone = StatusBarTone.WARNING,
                        onClick = { DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID) }
                    )

                    isCurrentProjectSession && (state == DapSessionState.RUNNING || state == DapSessionState.INITIALIZING) -> StatusBarItem(
                        id = "dap.status",
                        text = "DAP · ${state.label}",
                        icon = "bug",
                        tooltip = "Active debug session — tap to open Debugger panel",
                        alignment = StatusBarAlignment.END,
                        priority = 190,
                        tone = StatusBarTone.ACCENT,
                        onClick = { DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID) }
                    )

                    bpCount > 0 -> StatusBarItem(
                        id = "dap.status",
                        text = "DAP · $bpCount BP${if (bpCount == 1) "" else "s"}",
                        icon = "bug",
                        tooltip = "$bpCount breakpoint(s) set — tap to open Debugger panel",
                        alignment = StatusBarAlignment.END,
                        priority = 190,
                        tone = StatusBarTone.NEUTRAL,
                        onClick = { DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID) }
                    )

                    else -> null
                }
            }
        }

        context.logger.info("DAP Visual Debugger core plugin activated (consuming language DapServerProviders)")
    }

    companion object {
        const val PLUGIN_ID = "org.cosmicide.plugins.dap"
    }
}

private object DapEditorActionProvider : EditorActionProvider {
    override val id: String = "org.cosmicide.plugins.dap.editorActions"
    override val displayName: String = "DAP Visual Debugger Actions"
    override val description: String =
        "Start debugging, manage breakpoints, and open the visual debugger"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        val list = mutableListOf<EditorAction>()
        val isDebugging = DapSessionManager.sessionState.value.isActive

        list.add(
            EditorAction(
                id = "org.cosmicide.plugins.dap.action.startDebug",
                label = if (isDebugging) "Restart DAP Debugging" else "Debug File (DAP)",
                description = "Start or restart a Debug Adapter Protocol visual debugging session",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                DapSessionManager.startAutoDebugSession(ctx.project, ctx.file)
            }
        )

        if (file != null) {
            list.add(
                EditorAction(
                    id = "org.cosmicide.plugins.dap.action.toggleBp",
                    label = "Toggle Breakpoint at Cursor",
                    description = "Toggle a DAP line breakpoint at the current editor cursor line",
                    placement = EditorActionPlacement.OVERFLOW,
                    group = "Debug"
                ) { ctx ->
                    val target = ctx.file ?: return@EditorAction
                    val line = DapSessionManager.getCursorLine(target) ?: 0
                    DapSessionManager.toggleBreakpoint(target, line)
                }
            )
        }

        list.add(
            EditorAction(
                id = "org.cosmicide.plugins.dap.action.openPanel",
                label = "Open Debugger Panel",
                description = "Open the bottom DAP Visual Debugger tool window",
                placement = EditorActionPlacement.OVERFLOW,
                group = "Debug"
            ) { _ ->
                DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
            }
        )

        list.add(
            EditorAction(
                id = "org.cosmicide.plugins.dap.action.openFullScreen",
                label = "Open Full-Screen Visual Debugger",
                description = "Navigate to the dedicated DAP Visual Debugger workspace screen",
                placement = EditorActionPlacement.OVERFLOW,
                group = "Debug"
            ) { ctx ->
                ctx.navigateToPluginScreen(DapPluginScreenProvider.screenId)
            }
        )

        list.add(
            EditorAction(
                id = "org.cosmicide.plugins.dap.action.generateLaunchJson",
                label = "Configure DAP launch.json",
                description = "Create or open .cosmic/launch.json for custom DAP adapter settings",
                placement = EditorActionPlacement.OVERFLOW,
                group = "Debug"
            ) { ctx ->
                DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
                val targetProject = ctx.project
                val targetFile = ctx.file
                Thread {
                    val launchFile = DapLaunchConfigStore.ensureDefaultLaunchJson(
                        targetProject,
                        targetFile,
                        DapSessionManager.discoverProviders()
                    )
                    DapSessionManager.reloadProjectConfigsAsync(targetProject, targetFile)
                    DapSessionManager.navigateTo(launchFile, 0, 0)
                }.apply { isDaemon = true; start() }
            }
        )

        return list
    }
}

private object DapContextMenuProvider : EditorContextMenuProvider {
    override val id: String = "org.cosmicide.plugins.dap.contextMenu"
    override val displayName: String = "DAP Editor Context Menu"

    override fun menuItems(context: EditorContextMenuContext): List<EditorContextMenuItem> {
        val items = mutableListOf(
            EditorContextMenuItem(
                id = "org.cosmicide.plugins.dap.ctx.toggleBreakpoint",
                label = "Toggle Breakpoint (Line ${context.line + 1})"
            ) { ctx ->
                DapSessionManager.toggleBreakpoint(ctx.file, ctx.line)
            }
        )
        if (context.selectedText.isNotBlank()) {
            items.add(
                EditorContextMenuItem(
                    id = "org.cosmicide.plugins.dap.ctx.addWatch",
                    label = "Add '${context.selectedText.take(24)}' to Watches"
                ) { ctx ->
                    DapSessionManager.addWatchExpression(ctx.selectedText)
                    DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
                }
            )
            items.add(
                EditorContextMenuItem(
                    id = "org.cosmicide.plugins.dap.ctx.evalRepl",
                    label = "Evaluate in DAP Debug Console"
                ) { ctx ->
                    DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
                    DapSessionManager.evaluateReplExpression(ctx.selectedText)
                }
            )
        }
        return items
    }
}

private object DapTextActionProvider : EditorTextActionProvider {
    override val id: String = "org.cosmicide.plugins.dap.textActions"
    override val displayName: String = "DAP Selection Actions"

    override fun textActions(context: EditorTextActionContext): List<EditorTextActionItem> {
        if (context.selectedText.isBlank()) return emptyList()
        return listOf(
            EditorTextActionItem(
                id = "org.cosmicide.plugins.dap.text.watch",
                label = "Watch in Debugger"
            ) { ctx ->
                DapSessionManager.addWatchExpression(ctx.selectedText)
                DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
            },
            EditorTextActionItem(
                id = "org.cosmicide.plugins.dap.text.evaluate",
                label = "Evaluate (DAP)"
            ) { ctx ->
                DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
                DapSessionManager.evaluateReplExpression(ctx.selectedText)
            }
        )
    }
}

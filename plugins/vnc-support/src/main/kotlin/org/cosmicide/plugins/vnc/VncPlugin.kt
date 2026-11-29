package org.cosmicide.plugins.vnc

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.HostPlatformServices
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugins.vnc.command.VncProjectCommandProvider
import org.cosmicide.plugins.vnc.server.VncServerManager
import org.cosmicide.plugins.vnc.ui.VncEditorActionProvider
import org.cosmicide.plugins.vnc.ui.VncPreviewProvider
import org.cosmicide.plugins.vnc.ui.VncTabManager
import org.cosmicide.project.IdeServices
import org.cosmicide.project.ProjectExtensionPoints
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem

class VncPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.vnc",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.vnc.installTigerVnc",
            label = "Install TigerVNC and GUI dependencies",
            command = """
                set -e
                pacman -Sy --needed --noconfirm tigervnc xorg-server-xvfb openbox
                mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
            """.trimIndent(),
            description = "Install TigerVNC (Xvnc), Xvfb, and Openbox window manager."
        )
    )
) {

    override fun activate(context: PluginContext) {
        val processes = context.services.require(IdeServices.TOOL_PROCESS)
        val appContext = context.services.get(HostPlatformServices.APPLICATION_CONTEXT)
        val workspaceService = context.services.get(IdeServices.WORKSPACE)
        val serverManager = VncServerManager(processes, appContext, context.settings)

        VncTabManager.attachWorkspaceService(workspaceService)
        context.registerDisposable {
            VncTabManager.detachWorkspaceService()
            serverManager.shutdown()
        }

        // Immediately configure DISPLAY=:1 in shell startup files and start Xvnc :1 if enabled
        serverManager.configureDisplayEnvironment()
        if (context.settings.getBoolean("autoStartServer", true)) {
            serverManager.ensureServerRunningAsync()
        }

        context.register(
            point = EditorExtensionPoints.CUSTOM_EDITOR_TAB_PROVIDER,
            extension = VncPreviewProvider(serverManager),
            priority = 340
        )

        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = VncEditorActionProvider(serverManager, context.settings),
            priority = 340
        )

        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = VncProjectCommandProvider(serverManager),
            priority = 340
        )

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.vnc.settings",
            label = "X11 & VNC Display",
            description = "Configure TigerVNC resolution, window manager, and auto-start behavior"
        ) {
            section("Display Server (:1)") {
                add(
                    PluginSettingSpec.Choice(
                        key = "resolution",
                        title = "Virtual display resolution",
                        summary = "Screen resolution for Xvnc :1",
                        defaultValue = "1024x768",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("800x600", "800 × 600"),
                            PluginSettingSpec.ChoiceOption("1024x768", "1024 × 768"),
                            PluginSettingSpec.ChoiceOption("1280x720", "1280 × 720 (HD)"),
                            PluginSettingSpec.ChoiceOption("1920x1080", "1920 × 1080 (Full HD)")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "windowManager",
                        title = "Window manager",
                        summary = "Desktop window manager started inside Xvnc :1",
                        defaultValue = "openbox",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("openbox", "Openbox"),
                            PluginSettingSpec.ChoiceOption("none", "None (bare X11)")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "autoStartServer",
                        title = "Auto-start Xvnc :1",
                        summary = "Automatically start the X11 server when a project opens",
                        defaultValue = true
                    )
                )
            }
        }

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.vnc.statusBar",
            displayName = "VNC Display Status"
        ) { statusContext ->
            flow {
                var lastState: Boolean? = null
                while (currentCoroutineContext().isActive) {
                    val running = serverManager.isServerRunning()
                    if (running != lastState) {
                        lastState = running
                        emit(
                            StatusBarItem(
                                id = "vnc.display",
                                text = if (running) "VNC :1 ●" else "VNC :1 ○",
                                icon = "terminal",
                                tooltip = if (running) "Xvnc :1 running — tap to open VNC Display" else "Xvnc :1 stopped — tap to open VNC Display",
                                alignment = StatusBarAlignment.END,
                                priority = 120,
                                tone = if (running) StatusBarTone.SUCCESS else StatusBarTone.NEUTRAL,
                                onClick = { VncTabManager.openAndFocusVncTab(statusContext.project) }
                            )
                        )
                    }
                    delay(4_000L)
                }
            }
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.vnc.ideCommands",
            displayName = "VNC & X11 Display Commands",
            description = "Open the VNC display tab or control the Xvnc :1 server",
            priority = 340
        ) { _ ->
            val ui = context.services.get(IdeServices.USER_INTERACTION)
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.vnc.cmd.openDisplay",
                    title = "VNC: Open Display Tab (:1)",
                    category = "VNC",
                    description = "Open the interactive X11 / VNC desktop display tab",
                    isEnabled = { it.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    ctx.openFile(VncTabManager.vncTabFile(project))
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.vnc.cmd.startServer",
                    title = "VNC: Start Display Server (:1)",
                    category = "VNC",
                    description = "Start TigerVNC X11 server on DISPLAY=:1 (port 5901)"
                ) { ctx ->
                    val result = serverManager.startServer(ctx.project?.root ?: java.io.File("/"))
                    if (result.isSuccess) {
                        ui?.notify("VNC server running on DISPLAY=:1", NotificationSeverity.SUCCESS)
                    } else {
                        ui?.notify(
                            result.exceptionOrNull()?.message ?: "Failed to start VNC server",
                            NotificationSeverity.ERROR
                        )
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.vnc.cmd.stopServer",
                    title = "VNC: Stop Display Server (:1)",
                    category = "VNC",
                    description = "Stop TigerVNC X11 server on DISPLAY=:1"
                ) { ctx ->
                    serverManager.stopServer(ctx.project?.root ?: java.io.File("/"))
                    ui?.notify("VNC server stopped", NotificationSeverity.INFO)
                }
            )
        }

        context.logger.info("X11 & VNC Desktop Display plugin activated on DISPLAY=:1")
    }
}

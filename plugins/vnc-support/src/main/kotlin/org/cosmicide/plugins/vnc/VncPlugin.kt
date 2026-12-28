package org.cosmicide.plugins.vnc

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.HostPlatformServices
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.launch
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
import java.io.File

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

        context.launch {
            serverManager.configureDisplayEnvironment()
            if (context.settings.getBoolean("autoStartServer", true)) {
                serverManager.startServer()
            } else {
                serverManager.refreshStatus()
            }
        }

        context.register(
            point = EditorExtensionPoints.CUSTOM_EDITOR_TAB_PROVIDER,
            extension = VncPreviewProvider(serverManager, context.settings),
            priority = 340
        )

        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = VncEditorActionProvider(),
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
            description = "Configure TigerVNC resolution, window manager, scaling, clipboard, and auto-start"
        ) {
            section("Display Server") {
                add(
                    PluginSettingSpec.Choice(
                        key = "resolution",
                        title = "Virtual display resolution",
                        summary = "Screen resolution for Xvnc",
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
                        summary = "Desktop window manager started inside Xvnc",
                        defaultValue = "openbox",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("openbox", "Openbox"),
                            PluginSettingSpec.ChoiceOption("none", "None (bare X11)")
                        )
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = VncServerManager.KEY_VNC_PORT,
                        title = "VNC RFB port",
                        summary = "Local TCP port (5900 + display number, default 5901 = :1)",
                        defaultValue = VncServerManager.RFB_PORT,
                        minValue = 5901,
                        maxValue = 5910,
                        step = 1
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "autoStartServer",
                        title = "Auto-start Xvnc",
                        summary = "Automatically start the X11 server when Cosmic IDE starts",
                        defaultValue = true
                    )
                )
            }
            section("Viewer") {
                add(
                    PluginSettingSpec.Choice(
                        key = VncServerManager.KEY_SCALING_MODE,
                        title = "Default canvas scaling",
                        summary = "Fit desktop to viewport or render at 1:1 native pixels",
                        defaultValue = "fit",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("fit", "Fit to screen"),
                            PluginSettingSpec.ChoiceOption("actual", "1:1 Native pixels")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = VncServerManager.KEY_CLIPBOARD_SYNC,
                        title = "Sync X11 clipboard",
                        summary = "Mirror X11 cut-text updates to Android clipboard",
                        defaultValue = true
                    )
                )
            }
        }

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.vnc.statusBar",
            displayName = "VNC Display Status"
        ) { statusContext ->
            serverManager.serverRunningFlow
                .onStart { serverManager.refreshStatus() }
                .map { running ->
                    val displayNum = serverManager.currentDisplayNumber()
                    StatusBarItem(
                        id = "vnc.display",
                        text = if (running) "VNC :$displayNum ●" else "VNC :$displayNum ○",
                        icon = "terminal",
                        tooltip = if (running) {
                            "Xvnc :$displayNum running — tap to open VNC Display"
                        } else {
                            "Xvnc :$displayNum stopped — tap to open VNC Display"
                        },
                        alignment = StatusBarAlignment.END,
                        priority = 120,
                        tone = if (running) StatusBarTone.SUCCESS else StatusBarTone.NEUTRAL,
                        onClick = { VncTabManager.openAndFocusVncTab(statusContext.project) }
                    )
                }
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.vnc.ideCommands",
            displayName = "VNC & X11 Display Commands",
            description = "Open the VNC display tab or control the Xvnc server",
            priority = 340
        ) { _ ->
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.vnc.cmd.openDisplay",
                    title = "VNC: Open Display Tab",
                    category = "VNC",
                    description = "Open the interactive X11 / VNC desktop display tab",
                    isEnabled = { it.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    ctx.openFile(VncTabManager.vncTabFile(project))
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.vnc.cmd.startServer",
                    title = "VNC: Start Display Server",
                    category = "VNC",
                    description = "Start TigerVNC X11 server"
                ) { ctx ->
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val result = serverManager.startServer(ctx.project?.root ?: File("/"))
                    val displayNum = serverManager.currentDisplayNumber()
                    if (result.isSuccess) {
                        ui?.notify("VNC server running on DISPLAY=:$displayNum", NotificationSeverity.SUCCESS)
                    } else {
                        ui?.notify(
                            result.exceptionOrNull()?.message ?: "Failed to start VNC server",
                            NotificationSeverity.ERROR
                        )
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.vnc.cmd.stopServer",
                    title = "VNC: Stop Display Server",
                    category = "VNC",
                    description = "Stop TigerVNC X11 server"
                ) { ctx ->
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    serverManager.stopServer(ctx.project?.root ?: File("/"))
                    ui?.notify("VNC server stopped", NotificationSeverity.INFO)
                }
            )
        }

        context.logger.info("X11 & VNC Desktop Display plugin activated")
    }
}

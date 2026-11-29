package org.cosmicide.plugins.vnc.command

import org.cosmicide.plugins.vnc.server.VncServerManager
import org.cosmicide.project.Project
import org.cosmicide.project.ProjectCommand
import org.cosmicide.project.ProjectCommandKind
import org.cosmicide.project.ProjectCommandProvider

class VncProjectCommandProvider(
    private val serverManager: VncServerManager
) : ProjectCommandProvider {

    override val id: String = "org.cosmicide.plugins.vnc.commands"
    override val displayName: String = "VNC & X11 Display Commands"
    override val description: String =
        "Commands for controlling the TigerVNC / X11 display server (:1)"

    override fun commands(project: Project): List<ProjectCommand> {
        serverManager.ensureServerRunningAsync(project.root)

        val startScript = """
            mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
            if ! pgrep -f 'Xvnc :1' >/dev/null 2>&1; then
                rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true
                Xvnc :1 -geometry 1024x768 -depth 24 -SecurityTypes None -rfbport 5901 -localhost -AlwaysShared >/dev/null 2>&1 &
                sleep 0.5
            fi
            if command -v openbox >/dev/null 2>&1 && ! pgrep -x openbox >/dev/null 2>&1; then
                DISPLAY=:1 openbox >/dev/null 2>&1 &
            fi
            echo "VNC Server running on DISPLAY=:1 (port 5901)"
        """.trimIndent()

        val stopScript = """
            vncserver -kill :1 2>/dev/null || pkill -f 'Xvnc :1' 2>/dev/null || true
            rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true
            echo "VNC Server on DISPLAY=:1 stopped"
        """.trimIndent()

        return listOf(
            ProjectCommand(
                id = "$id.startVnc",
                label = "Start VNC Server (:1)",
                command = startScript,
                description = "Start TigerVNC X11 server on DISPLAY=:1 (port 5901)",
                kind = ProjectCommandKind.OTHER
            ),
            ProjectCommand(
                id = "$id.restartVnc",
                label = "Restart VNC Server (:1)",
                command = "$stopScript\n$startScript",
                description = "Restart TigerVNC X11 server on DISPLAY=:1 (port 5901)",
                kind = ProjectCommandKind.OTHER
            ),
            ProjectCommand(
                id = "$id.stopVnc",
                label = "Stop VNC Server (:1)",
                command = stopScript,
                description = "Terminate TigerVNC / Xvnc on DISPLAY=:1",
                kind = ProjectCommandKind.OTHER
            )
        )
    }
}

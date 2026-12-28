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
        "Commands for controlling the TigerVNC / X11 display server"

    override fun commands(project: Project): List<ProjectCommand> {
        val displayNum = serverManager.currentDisplayNumber()
        val port = serverManager.currentPort()
        val resolution = serverManager.currentResolution()
        val wm = serverManager.currentWindowManager()

        val wmBlock = if (wm == "none") "" else """
            if command -v openbox >/dev/null 2>&1 && ! pgrep -x openbox >/dev/null 2>&1; then
                DISPLAY=:$displayNum openbox >/dev/null 2>&1 &
            fi
        """.trimIndent()

        val startScript = """
            mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
            if ! pgrep -f 'Xvnc :$displayNum' >/dev/null 2>&1; then
                rm -f /tmp/.X$displayNum-lock /tmp/.X11-unix/X$displayNum 2>/dev/null || true
                Xvnc :$displayNum -geometry $resolution -depth 24 -SecurityTypes None -rfbport $port -localhost -AlwaysShared >/dev/null 2>&1 &
                sleep 0.5
            fi
            $wmBlock
            echo "VNC Server running on DISPLAY=:$displayNum (port $port)"
        """.trimIndent()

        val stopScript = """
            vncserver -kill :$displayNum 2>/dev/null || pkill -f 'Xvnc :$displayNum' 2>/dev/null || true
            rm -f /tmp/.X$displayNum-lock /tmp/.X11-unix/X$displayNum 2>/dev/null || true
            echo "VNC Server on DISPLAY=:$displayNum stopped"
        """.trimIndent()

        return listOf(
            ProjectCommand(
                id = "$id.startVnc",
                label = "Start VNC Server (:$displayNum)",
                command = startScript,
                description = "Start TigerVNC X11 server on DISPLAY=:$displayNum (port $port)",
                kind = ProjectCommandKind.OTHER
            ),
            ProjectCommand(
                id = "$id.restartVnc",
                label = "Restart VNC Server (:$displayNum)",
                command = "$stopScript\n$startScript",
                description = "Restart TigerVNC X11 server on DISPLAY=:$displayNum (port $port)",
                kind = ProjectCommandKind.OTHER
            ),
            ProjectCommand(
                id = "$id.stopVnc",
                label = "Stop VNC Server (:$displayNum)",
                command = stopScript,
                description = "Terminate TigerVNC / Xvnc on DISPLAY=:$displayNum",
                kind = ProjectCommandKind.OTHER
            )
        )
    }
}

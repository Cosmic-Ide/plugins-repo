package org.cosmicide.plugins.vnc.server

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.cosmicide.plugin.api.PluginSettings
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.ToolProcessService
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

class VncServerManager(
    private val processes: ToolProcessService,
    private val appContext: Context? = null,
    private val settings: PluginSettings? = null
) {
    private val startMutex = Mutex()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverProcess: Process? = null

    /**
     * Synchronously configures shell startup files in the Arch container so that every
     * terminal session and IDE Run command natively exports DISPLAY=:1 and auto-starts
     * Xvnc :1 if it is not already listening.
     */
    fun configureDisplayEnvironment() {
        val archRoot = appContext?.filesDir?.resolve("arch")
        if (archRoot != null && archRoot.exists()) {
            runCatching {
                val x11UnixDir = archRoot.resolve("tmp/.X11-unix")
                x11UnixDir.mkdirs()
                x11UnixDir.setReadable(true, false)
                x11UnixDir.setWritable(true, false)
                x11UnixDir.setExecutable(true, false)
            }

            val rcFiles = listOf(
                archRoot.resolve("home/.bashrc"),
                archRoot.resolve("home/.profile"),
                archRoot.resolve("home/.bash_profile"),
                archRoot.resolve("etc/bash.bashrc"),
                archRoot.resolve("etc/profile")
            )

            var newlyConfigured = false
            for (rcFile in rcFiles) {
                runCatching {
                    rcFile.parentFile?.mkdirs()
                    val existing = if (rcFile.exists()) rcFile.readText() else ""
                    val updated = upsertDisplayBlock(existing)
                    if (updated != existing) {
                        rcFile.writeText(updated)
                        newlyConfigured = true
                    }
                }
            }

            // If we just injected DISPLAY=:1 for the first time, stop any existing headless
            // Gradle daemon so the next Gradle run inherits DISPLAY=:1.
            if (newlyConfigured) {
                backgroundScope.launch {
                    runCatching {
                        processes.start(
                            CommandRequest(
                                command = "sh",
                                arguments = listOf(
                                    "-c",
                                    "pkill -f 'GradleDaemon' >/dev/null 2>&1 || true"
                                ),
                                workingDirectory = File("/"),
                                environment = mapOf("DISPLAY" to DISPLAY_VALUE)
                            ),
                            redirectErrorStream = true
                        )
                    }
                }
            }
        }
    }

    fun ensureServerRunningAsync(workingDir: File = File("/")) {
        backgroundScope.launch {
            startServer(workingDir)
        }
    }

    suspend fun isServerRunning(host: String = "127.0.0.1", port: Int = RFB_PORT): Boolean =
        withContext(Dispatchers.IO) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 500)
                    true
                }
            } catch (_: Exception) {
                false
            }
        }

    suspend fun startServer(workingDir: File = File("/")): Result<Unit> =
        withContext(Dispatchers.IO) {
            startMutex.withLock {
                configureDisplayEnvironment()

                if (isServerRunning()) {
                    ensureWindowManagerRunning(workingDir)
                    return@withLock Result.success(Unit)
                }

                try {
                    // Clean up stale lock/socket files in the Arch root if accessible from Kotlin
                    appContext?.filesDir?.resolve("arch/tmp")?.let { archTmp ->
                        runCatching {
                            archTmp.resolve(".X1-lock").takeIf { it.exists() }?.delete()
                            archTmp.resolve(".X11-unix/X1").takeIf { it.exists() }?.delete()
                        }
                    }

                    val safeWorkDir =
                        workingDir.takeIf { it.exists() && it.isDirectory } ?: File("/")
                    val resolution = settings?.getString("resolution", "1024x768")?.takeIf {
                        it.matches(Regex("\\d{3,4}x\\d{3,4}"))
                    } ?: "1024x768"

                    val script = """
                        mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
                        rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true
                        if command -v Xvnc >/dev/null 2>&1; then
                            exec Xvnc :1 -geometry $resolution -depth 24 -SecurityTypes None -rfbport 5901 -localhost -AlwaysShared
                        elif command -v vncserver >/dev/null 2>&1; then
                            exec vncserver :1 -geometry $resolution -depth 24 -SecurityTypes None -rfbport 5901 -localhost -fg
                        else
                            echo "Neither Xvnc nor vncserver was found in PATH. Run 'Install TigerVNC and GUI dependencies' in Plugins." >&2
                            exit 1
                        fi
                    """.trimIndent()

                    val proc = processes.start(
                        CommandRequest(
                            command = "bash",
                            arguments = listOf("-l", "-c", script),
                            workingDirectory = safeWorkDir,
                            environment = mapOf("DISPLAY" to DISPLAY_VALUE)
                        ),
                        redirectErrorStream = true
                    )
                    serverProcess = proc

                    // Wait up to 5 seconds for port 5901 to accept connections
                    for (i in 0 until 25) {
                        delay(200)
                        if (isServerRunning()) {
                            ensureWindowManagerRunning(safeWorkDir)
                            return@withLock Result.success(Unit)
                        }
                    }
                    Result.failure(
                        IllegalStateException(
                            "VNC server did not respond on port $RFB_PORT. Make sure TigerVNC is installed via Plugin setup."
                        )
                    )
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }

    private fun ensureWindowManagerRunning(workingDir: File) {
        if (settings?.getString("windowManager", "openbox") == "none") return
        val safeWorkDir = workingDir.takeIf { it.exists() && it.isDirectory } ?: File("/")
        runCatching {
            processes.start(
                CommandRequest(
                    command = "bash",
                    arguments = listOf(
                        "-l",
                        "-c",
                        "if command -v openbox >/dev/null 2>&1 && ! pgrep -x openbox >/dev/null 2>&1; then DISPLAY=:1 exec openbox >/dev/null 2>&1; fi"
                    ),
                    workingDirectory = safeWorkDir,
                    environment = mapOf("DISPLAY" to DISPLAY_VALUE)
                ),
                redirectErrorStream = true
            )
        }
    }

    suspend fun stopServer(workingDir: File = File("/")): Unit = withContext(Dispatchers.IO) {
        startMutex.withLock {
            serverProcess?.destroy()
            serverProcess = null
            val safeWorkDir = workingDir.takeIf { it.exists() && it.isDirectory } ?: File("/")
            runCatching {
                processes.start(
                    CommandRequest(
                        command = "bash",
                        arguments = listOf(
                            "-l",
                            "-c",
                            "vncserver -kill :1 >/dev/null 2>&1 || pkill -f 'Xvnc :1' >/dev/null 2>&1 || true; rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true"
                        ),
                        workingDirectory = safeWorkDir,
                        environment = mapOf("DISPLAY" to DISPLAY_VALUE)
                    ),
                    redirectErrorStream = true
                ).waitFor()
            }
        }
    }

    fun shutdown() {
        runCatching { serverProcess?.destroy() }
        serverProcess = null
        backgroundScope.cancel()
    }

    companion object {
        const val DISPLAY_VALUE = ":1"
        const val RFB_PORT = 5901

        private const val BLOCK_START = "# >>> cosmic-vnc-display >>>"
        private const val BLOCK_END = "# <<< cosmic-vnc-display <<<"

        val SHELL_ENV_BLOCK = """
            $BLOCK_START
            export DISPLAY=:1
            if [ ! -S /tmp/.X11-unix/X1 ] && command -v Xvnc >/dev/null 2>&1; then
                mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
                rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true
                (Xvnc :1 -geometry 1024x768 -depth 24 -SecurityTypes None -rfbport 5901 -localhost -AlwaysShared >/dev/null 2>&1 &)
                for _vnc_i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
                    [ -S /tmp/.X11-unix/X1 ] && break
                    sleep 0.1
                done
                if command -v openbox >/dev/null 2>&1 && ! pgrep -x openbox >/dev/null 2>&1; then
                    (DISPLAY=:1 openbox >/dev/null 2>&1 &)
                fi
            fi
            $BLOCK_END
        """.trimIndent()

        private fun upsertDisplayBlock(content: String): String {
            val startIdx = content.indexOf(BLOCK_START)
            val endIdx = content.indexOf(BLOCK_END)
            return if (startIdx >= 0 && endIdx > startIdx) {
                val before = content.substring(0, startIdx)
                val after = content.substring(endIdx + BLOCK_END.length)
                before + SHELL_ENV_BLOCK + after
            } else {
                val prefix =
                    if (content.isNotEmpty() && !content.endsWith("\n")) "$content\n" else content
                "$prefix\n$SHELL_ENV_BLOCK\n"
            }
        }
    }
}

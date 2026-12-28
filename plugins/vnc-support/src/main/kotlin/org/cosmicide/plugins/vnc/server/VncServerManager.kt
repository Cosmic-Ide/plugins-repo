package org.cosmicide.plugins.vnc.server

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.cosmicide.plugin.api.PluginSettings
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.ToolProcessService
import java.io.File
import java.io.InputStream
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

    @Volatile
    private var wmProcess: Process? = null

    private val _serverRunningFlow = MutableStateFlow(false)
    val serverRunningFlow: StateFlow<Boolean> = _serverRunningFlow.asStateFlow()

    fun currentPort(): Int =
        (settings?.getInt(KEY_VNC_PORT, RFB_PORT) ?: RFB_PORT).coerceIn(5900, 5999)

    fun currentDisplayNumber(): Int = currentPort() - 5900

    fun currentResolution(): String =
        settings?.getString("resolution", "1024x768")
            ?.takeIf { RESOLUTION_REGEX.matches(it) }
            ?: "1024x768"

    fun currentWindowManager(): String =
        settings?.getString("windowManager", "openbox") ?: "openbox"

    fun configureDisplayEnvironmentAsync() {
        backgroundScope.launch {
            configureDisplayEnvironment()
        }
    }

    suspend fun configureDisplayEnvironment() = withContext(Dispatchers.IO) {
        val archRoot = appContext?.filesDir?.resolve("arch") ?: return@withContext
        if (!archRoot.exists()) return@withContext

        runCatching {
            val x11UnixDir = archRoot.resolve("tmp/.X11-unix")
            x11UnixDir.mkdirs()
            x11UnixDir.setReadable(true, false)
            x11UnixDir.setWritable(true, false)
            x11UnixDir.setExecutable(true, false)
        }

        val displayNum = currentDisplayNumber()
        val displayVal = ":$displayNum"
        val port = currentPort()
        val resolution = currentResolution()
        val wm = currentWindowManager()
        val envBlock = buildShellEnvBlock(displayNum, port, resolution, wm)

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
                val updated = upsertDisplayBlock(existing, envBlock)
                if (updated != existing) {
                    rcFile.writeText(updated)
                    newlyConfigured = true
                }
            }
        }
    }

    fun ensureServerRunningAsync(workingDir: File = File("/")) {
        backgroundScope.launch {
            startServer(workingDir)
        }
    }

    suspend fun refreshStatus(host: String = "127.0.0.1", port: Int = currentPort()): Boolean {
        val running = isServerRunning(host, port)
        _serverRunningFlow.value = running
        return running
    }

    suspend fun isServerRunning(host: String = "127.0.0.1", port: Int = currentPort()): Boolean =
        withContext(Dispatchers.IO) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 400)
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

                val port = currentPort()
                val displayNum = currentDisplayNumber()
                val displayVal = ":$displayNum"
                if (isServerRunning(port = port)) {
                    _serverRunningFlow.value = true
                    ensureWindowManagerRunning(workingDir, displayVal)
                    return@withLock Result.success(Unit)
                }

                try {
                    appContext?.filesDir?.resolve("arch/tmp")?.let { archTmp ->
                        runCatching {
                            archTmp.resolve(".X$displayNum-lock").takeIf { it.exists() }?.delete()
                            archTmp.resolve(".X11-unix/X$displayNum").takeIf { it.exists() }?.delete()
                        }
                    }

                    val safeWorkDir =
                        workingDir.takeIf { it.exists() && it.isDirectory } ?: File("/")
                    val resolution = currentResolution()

                    val script = """
                        mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
                        rm -f /tmp/.X$displayNum-lock /tmp/.X11-unix/X$displayNum 2>/dev/null || true
                        if command -v Xvnc >/dev/null 2>&1; then
                            exec Xvnc :$displayNum -geometry $resolution -depth 24 -SecurityTypes None -rfbport $port -localhost -AlwaysShared
                        elif command -v vncserver >/dev/null 2>&1; then
                            exec vncserver :$displayNum -geometry $resolution -depth 24 -SecurityTypes None -rfbport $port -localhost -fg
                        else
                            echo "Neither Xvnc nor vncserver was found in PATH. Run 'Install TigerVNC and GUI dependencies' in Plugins." >&2
                            exit 1
                        fi
                    """.trimIndent()

                    serverProcess?.destroy()
                    val proc = processes.start(
                        CommandRequest(
                            command = "bash",
                            arguments = listOf("-l", "-c", script),
                            workingDirectory = safeWorkDir,
                            environment = mapOf("DISPLAY" to displayVal)
                        ),
                        redirectErrorStream = true
                    )
                    drainStream(proc.inputStream, "xvnc-stdout-drain")
                    serverProcess = proc

                    for (i in 0 until 25) {
                        delay(200)
                        if (isServerRunning(port = port)) {
                            _serverRunningFlow.value = true
                            ensureWindowManagerRunning(safeWorkDir, displayVal)
                            return@withLock Result.success(Unit)
                        }
                    }
                    _serverRunningFlow.value = false
                    runCatching { proc.destroy() }
                    if (serverProcess === proc) serverProcess = null
                    Result.failure(
                        IllegalStateException(
                            "VNC server did not respond on port $port. Make sure TigerVNC is installed via Plugin setup."
                        )
                    )
                } catch (e: Exception) {
                    _serverRunningFlow.value = false
                    Result.failure(e)
                }
            }
        }

    private fun ensureWindowManagerRunning(workingDir: File, displayVal: String) {
        if (currentWindowManager() == "none") return
        val safeWorkDir = workingDir.takeIf { it.exists() && it.isDirectory } ?: File("/")
        runCatching {
            val proc = processes.start(
                CommandRequest(
                    command = "bash",
                    arguments = listOf(
                        "-l",
                        "-c",
                        "if command -v openbox >/dev/null 2>&1 && ! pgrep -x openbox >/dev/null 2>&1; then DISPLAY=$displayVal exec openbox >/dev/null 2>&1; fi"
                    ),
                    workingDirectory = safeWorkDir,
                    environment = mapOf("DISPLAY" to displayVal)
                ),
                redirectErrorStream = true
            )
            drainStream(proc.inputStream, "openbox-stdout-drain")
            wmProcess?.takeIf { it !== proc && it.isAlive }?.let { runCatching { it.destroy() } }
            wmProcess = proc
        }
    }

    suspend fun stopServer(workingDir: File = File("/")): Unit = withContext(Dispatchers.IO) {
        startMutex.withLock {
            runCatching { wmProcess?.destroy() }
            wmProcess = null
            runCatching { serverProcess?.destroy() }
            serverProcess = null
            val displayNum = currentDisplayNumber()
            val displayVal = ":$displayNum"
            val safeWorkDir = workingDir.takeIf { it.exists() && it.isDirectory } ?: File("/")
            runCatching {
                val proc = processes.start(
                    CommandRequest(
                        command = "bash",
                        arguments = listOf(
                            "-l",
                            "-c",
                            "vncserver -kill :$displayNum >/dev/null 2>&1 || pkill -f 'Xvnc :$displayNum' >/dev/null 2>&1 || true; rm -f /tmp/.X$displayNum-lock /tmp/.X11-unix/X$displayNum 2>/dev/null || true"
                        ),
                        workingDirectory = safeWorkDir,
                        environment = mapOf("DISPLAY" to displayVal)
                    ),
                    redirectErrorStream = true
                )
                drainStream(proc.inputStream, "vnc-stop-drain")
                proc.waitFor()
            }
            _serverRunningFlow.value = false
        }
    }

    fun shutdown() {
        runCatching { wmProcess?.destroy() }
        wmProcess = null
        runCatching { serverProcess?.destroy() }
        serverProcess = null
        _serverRunningFlow.value = false
        backgroundScope.cancel()
    }

    private fun drainStream(stream: InputStream, threadName: String) {
        Thread {
            runCatching {
                val buf = ByteArray(4096)
                while (stream.read(buf) >= 0) {
                    // discard output to avoid 64KB pipe deadlock
                }
            }
        }.apply {
            name = threadName
            isDaemon = true
            start()
        }
    }

    companion object {
        const val DISPLAY_VALUE = ":1"
        const val RFB_PORT = 5901
        const val KEY_VNC_PORT = "vncPort"
        const val KEY_SCALING_MODE = "scalingMode"
        const val KEY_CLIPBOARD_SYNC = "clipboardSync"

        private val RESOLUTION_REGEX = Regex("\\d{3,4}x\\d{3,4}")
        private const val BLOCK_START = "# >>> cosmic-vnc-display >>>"
        private const val BLOCK_END = "# <<< cosmic-vnc-display <<<"

        fun buildShellEnvBlock(
            displayNum: Int,
            port: Int,
            resolution: String,
            windowManager: String
        ): String {
            val wmSnippet = if (windowManager == "none") {
                ""
            } else {
                """
                    if command -v openbox >/dev/null 2>&1 && ! pgrep -x openbox >/dev/null 2>&1; then
                        (DISPLAY=:$displayNum openbox >/dev/null 2>&1 &)
                    fi
                """.trimIndent()
            }
            return """
                $BLOCK_START
                export DISPLAY=:$displayNum
                if [ ! -S /tmp/.X11-unix/X$displayNum ] && command -v Xvnc >/dev/null 2>&1; then
                    mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix 2>/dev/null || true
                    rm -f /tmp/.X$displayNum-lock /tmp/.X11-unix/X$displayNum 2>/dev/null || true
                    (Xvnc :$displayNum -geometry $resolution -depth 24 -SecurityTypes None -rfbport $port -localhost -AlwaysShared >/dev/null 2>&1 &)
                    for _vnc_i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
                        [ -S /tmp/.X11-unix/X$displayNum ] && break
                        sleep 0.1
                    done
                    $wmSnippet
                fi
                $BLOCK_END
            """.trimIndent()
        }

        private fun upsertDisplayBlock(content: String, block: String): String {
            val startIdx = content.indexOf(BLOCK_START)
            val endIdx = content.indexOf(BLOCK_END)
            return if (startIdx >= 0 && endIdx > startIdx) {
                val before = content.substring(0, startIdx)
                val after = content.substring(endIdx + BLOCK_END.length)
                before + block + after
            } else {
                val prefix =
                    if (content.isNotEmpty() && !content.endsWith("\n")) "$content\n" else content
                "$prefix\n$block\n"
            }
        }
    }
}

package org.cosmicide.plugins.vnc.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.MutableState
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.plugins.vnc.server.VncServerManager
import org.cosmicide.project.Project
import org.cosmicide.workspace.WorkspaceService
import java.io.File
import java.lang.ref.WeakReference
import java.util.Collections

object VncTabManager {

    const val VNC_TAB_FILE_NAME = "VNC Display"

    @Volatile
    private var workspaceService: WorkspaceService? = null

    private val autoAttachedProjects: MutableSet<String> =
        Collections.synchronizedSet(LinkedHashSet<String>())

    fun attachWorkspaceService(service: WorkspaceService?) {
        workspaceService = service
    }

    fun detachWorkspaceService() {
        workspaceService = null
        autoAttachedProjects.clear()
    }

    fun vncTabFile(project: Project): File =
        project.root.resolve(".cosmic/$VNC_TAB_FILE_NAME")

    fun isVncTab(file: File): Boolean =
        file.name == VNC_TAB_FILE_NAME || file.extension.equals("vnc", ignoreCase = true)

    /**
     * Appends the dedicated "VNC Display" tab to the editor tab bar once per project session
     * without stealing focus from the currently active code file.
     */
    fun ensureTabInBar(project: Project) {
        val projectKey = project.root.absolutePath
        if (projectKey in autoAttachedProjects) return

        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        val handler = Handler(mainLooper)

        fun tryAttach(attempt: Int) {
            if (projectKey in autoAttachedProjects) return
            val vncFile = vncTabFile(project)
            val attached = appendTabWithoutStealingFocus(vncFile)
            if (attached) {
                autoAttachedProjects.add(projectKey)
            } else if (attempt < 5) {
                handler.postDelayed({ tryAttach(attempt + 1) }, 200L)
            }
        }

        handler.postDelayed({ tryAttach(0) }, 120L)
    }

    /**
     * Opens the "VNC Display" tab and switches focus to it immediately.
     */
    fun openAndFocusVncTab(project: Project) {
        val vncFile = vncTabFile(project)
        autoAttachedProjects.add(project.root.absolutePath)

        if (workspaceService?.openFile(vncFile) == true) {
            return
        }

        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val action = Runnable {
            if (!navigateViaCoordinator(vncFile)) {
                openAndActivateOnViewModel(vncFile)
            }
        }
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post(action)
        } else {
            action.run()
        }
    }

    private fun navigateViaCoordinator(targetFile: File): Boolean {
        return runCatching {
            val loader = VncTabManager::class.java.classLoader ?: return false
            val targetClass = Class.forName(
                "org.cosmicide.editor.navigation.NavigationTarget",
                false,
                loader
            )
            val ctor = targetClass.getConstructor(
                File::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            val targetInstance = ctor.newInstance(targetFile, 0, 0, 0, 0)

            val coordClass = Class.forName(
                "org.cosmicide.editor.navigation.EditorNavigationCoordinator",
                false,
                loader
            )
            val instance =
                coordClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            val navigateMethod = coordClass.methods.firstOrNull {
                it.name == "navigate" && it.parameterTypes.size == 1
            }
            if (navigateMethod != null) {
                (navigateMethod.invoke(instance, targetInstance) as? Boolean) == true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private fun findActiveEditorViewModel(): Any? {
        return runCatching {
            val loader = VncTabManager::class.java.classLoader ?: return null
            val managerClass = Class.forName(
                "org.cosmicide.editor.lsp.WorkspaceEditManager",
                false,
                loader
            )
            val refField = managerClass.declaredFields.firstOrNull {
                WeakReference::class.java.isAssignableFrom(it.type)
            } ?: return null
            refField.isAccessible = true
            val weakRef = refField.get(null) as? WeakReference<*>
            weakRef?.get()
        }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun appendTabWithoutStealingFocus(vncFile: File): Boolean {
        val vm = findActiveEditorViewModel() ?: return false
        return runCatching {
            // Try direct property methods first
            val getOpenFiles = vm.javaClass.methods.firstOrNull {
                it.name == "getOpenFiles" && it.parameterTypes.isEmpty()
            }
            val setOpenFiles = vm.javaClass.declaredMethods.firstOrNull {
                it.name == "setOpenFiles" && it.parameterTypes.size == 1
            }
            if (getOpenFiles != null && setOpenFiles != null) {
                val current = (getOpenFiles.invoke(vm) as? List<File>) ?: return false
                if (current.none { it.absolutePath == vncFile.absolutePath }) {
                    setOpenFiles.isAccessible = true
                    setOpenFiles.invoke(vm, current + vncFile)
                }
                return true
            }

            // Fallback: inspect Compose MutableState fields on EditorViewModel (R8-safe)
            for (field in vm.javaClass.declaredFields) {
                if (MutableState::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val state = field.get(vm) as? MutableState<Any?> ?: continue
                    val value = state.value
                    if (value is List<*>) {
                        val fileList = value.filterIsInstance<File>()
                        if (fileList.none { it.absolutePath == vncFile.absolutePath }) {
                            state.value = fileList + vncFile
                        }
                        return true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun openAndActivateOnViewModel(vncFile: File): Boolean {
        val vm = findActiveEditorViewModel() ?: return false
        return runCatching {
            val openFileMethod = vm.javaClass.methods.firstOrNull {
                it.name == "openFile" && it.parameterTypes.size == 2
            }
            if (openFileMethod != null) {
                openFileMethod.invoke(vm, vncFile, null)
                return true
            }

            appendTabWithoutStealingFocus(vncFile)
            for (field in vm.javaClass.declaredFields) {
                if (MutableState::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val state = field.get(vm) as? MutableState<Any?> ?: continue
                    val value = state.value
                    if (value == null || value is File) {
                        state.value = vncFile
                        return true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }
}

class VncEditorActionProvider(
    private val serverManager: VncServerManager,
    private val settings: org.cosmicide.plugin.api.PluginSettings? = null
) : EditorActionProvider {

    override val id: String = "org.cosmicide.plugins.vnc.actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        // Ensure DISPLAY=:1 is configured and TigerVNC server is warm in the background
        if (settings?.getBoolean("autoStartServer", true) != false) {
            serverManager.ensureServerRunningAsync(project.root)
        }

        // Automatically attach the separate "VNC Display" tab in the tab bar when a code file is open
        if (file != null && !VncTabManager.isVncTab(file)) {
            VncTabManager.ensureTabInBar(project)
        }

        return listOf(
            EditorAction(
                id = "$id.openVncTab",
                label = "Open VNC Display (:1)",
                description = "Open the X11 / VNC desktop display tab (:1)",
                placement = EditorActionPlacement.PRIMARY_TOOLBAR
            ) {
                VncTabManager.openAndFocusVncTab(project)
            }
        )
    }
}

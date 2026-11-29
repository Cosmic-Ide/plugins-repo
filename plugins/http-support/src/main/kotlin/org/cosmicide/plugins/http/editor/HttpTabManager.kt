package org.cosmicide.plugins.http.editor

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.MutableState
import org.cosmicide.plugins.http.engine.HttpSessionManager
import org.cosmicide.project.Project
import java.io.File
import java.lang.ref.WeakReference

/**
 * Manages opening the dedicated "REST Client" tab in Cosmic IDE's editor tab bar.
 * Uses a virtual file `.cosmic/REST Client` inside the project root, which is
 * intercepted by `HttpWorkspaceTabProvider` (`EditorPreviewPresentation.PREVIEW_ONLY`).
 */
object HttpTabManager {

    const val REST_TAB_FILE_NAME = "REST Client"

    fun restClientTabFile(projectRoot: File): File {
        val dir = File(projectRoot, ".cosmic").apply { mkdirs() }
        val file = File(dir, REST_TAB_FILE_NAME)
        if (!file.exists()) {
            runCatching {
                file.writeText("# Cosmic IDE REST Client Workspace\n")
            }
        }
        return file
    }

    fun isRestClientTab(file: File?): Boolean {
        if (file == null) return false
        return file.name == REST_TAB_FILE_NAME && file.parentFile?.name == ".cosmic"
    }

    fun openRestClientTab(project: Project? = HttpSessionManager.activeProject()) {
        val root = project?.root ?: return
        openFileInEditor(restClientTabFile(root))
    }

    fun openFileInEditor(targetFile: File, line: Int = 0, column: Int = 0) {
        if (HttpSessionManager.workspaceService()?.openFile(targetFile, line, column) == true) {
            return
        }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val action = Runnable {
            if (!navigateViaCoordinator(targetFile, line, column)) {
                openAndActivateOnViewModel(targetFile)
            }
        }
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post(action)
        } else {
            action.run()
        }
    }

    private fun navigateViaCoordinator(targetFile: File, line: Int, column: Int): Boolean {
        return runCatching {
            val loader = HttpTabManager::class.java.classLoader ?: return false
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
            val targetInstance = ctor.newInstance(targetFile, line, column, line, column)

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
            val loader = HttpTabManager::class.java.classLoader ?: return null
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
    private fun openAndActivateOnViewModel(targetFile: File): Boolean {
        val vm = findActiveEditorViewModel() ?: return false
        return runCatching {
            val openFileMethod = vm.javaClass.methods.firstOrNull {
                it.name == "openFile" && it.parameterTypes.size == 2
            }
            if (openFileMethod != null) {
                openFileMethod.invoke(vm, targetFile, null)
                return true
            }

            for (field in vm.javaClass.declaredFields) {
                if (MutableState::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val state = field.get(vm) as? MutableState<Any?> ?: continue
                    val value = state.value
                    if (value is List<*>) {
                        val fileList = value.filterIsInstance<File>()
                        if (fileList.none { it.absolutePath == targetFile.absolutePath }) {
                            state.value = fileList + targetFile
                        }
                    } else if (value == null || value is File) {
                        state.value = targetFile
                    }
                }
            }
            true
        }.getOrDefault(false)
    }
}

package org.cosmicide.plugins.vnc.ui

import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.project.Project
import org.cosmicide.workspace.WorkspaceService
import java.io.File

object VncTabManager {

    const val VNC_TAB_FILE_NAME = "VNC Display"

    @Volatile
    private var workspaceService: WorkspaceService? = null

    fun attachWorkspaceService(service: WorkspaceService?) {
        workspaceService = service
    }

    fun detachWorkspaceService() {
        workspaceService = null
    }

    fun vncTabFile(project: Project): File =
        project.root.resolve(".cosmic/$VNC_TAB_FILE_NAME")

    fun isVncTab(file: File): Boolean =
        (file.name == VNC_TAB_FILE_NAME && file.parentFile?.name == ".cosmic") ||
            file.extension.equals("vnc", ignoreCase = true)

    fun openAndFocusVncTab(project: Project) {
        val tabFile = vncTabFile(project)
        runCatching {
            tabFile.parentFile?.mkdirs()
            if (!tabFile.exists()) tabFile.writeText("")
        }
        workspaceService?.openFile(tabFile)
    }
}

class VncEditorActionProvider : EditorActionProvider {
    override val id: String = "org.cosmicide.plugins.vnc.actions"
    override val displayName: String = "VNC Display"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        return listOf(
            EditorAction(
                id = "$id.openVncTab",
                label = "Open VNC Display",
                description = "Open the X11 / VNC desktop display tab",
                placement = EditorActionPlacement.PRIMARY_TOOLBAR
            ) {
                VncTabManager.openAndFocusVncTab(project)
            }
        )
    }
}

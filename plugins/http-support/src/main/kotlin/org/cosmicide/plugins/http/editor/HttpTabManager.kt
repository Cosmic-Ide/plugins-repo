package org.cosmicide.plugins.http.editor

import org.cosmicide.plugins.http.engine.HttpSessionManager
import org.cosmicide.project.Project
import java.io.File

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
        HttpSessionManager.workspaceService()?.openFile(targetFile, line, column)
    }
}

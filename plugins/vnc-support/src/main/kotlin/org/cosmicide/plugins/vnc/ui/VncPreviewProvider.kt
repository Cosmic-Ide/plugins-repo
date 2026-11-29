package org.cosmicide.plugins.vnc.ui

import androidx.compose.runtime.Composable
import org.cosmicide.editor.CustomEditorTabProvider
import org.cosmicide.editor.EditorPreviewPresentation
import org.cosmicide.plugins.vnc.server.VncServerManager
import org.cosmicide.project.Project
import java.io.File

class VncPreviewProvider(
    private val serverManager: VncServerManager
) : CustomEditorTabProvider {

    override val id: String = "org.cosmicide.plugins.vnc.preview"
    override val displayName: String = "VNC Display"
    override val description: String = "Interactive X11 / VNC desktop display on :1 (port 5901)"
    override val priority: Int = 340
    override val presentation: EditorPreviewPresentation = EditorPreviewPresentation.PREVIEW_ONLY

    override fun supports(project: Project, file: File): Boolean {
        return VncTabManager.isVncTab(file)
    }

    @Composable
    override fun Content(project: Project, file: File, textContent: String?) {
        VncPreviewContent(
            project = project,
            serverManager = serverManager
        )
    }
}

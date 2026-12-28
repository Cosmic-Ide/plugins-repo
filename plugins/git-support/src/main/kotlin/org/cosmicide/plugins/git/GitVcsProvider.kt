/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import org.cosmicide.plugin.api.PluginSettings
import org.cosmicide.vcs.VcsFileDiff
import org.cosmicide.vcs.VcsProvider
import org.cosmicide.vcs.VcsRepositoryStatus
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class GitVcsProvider(
    private val gitService: GitService,
    private val settings: PluginSettings
) : VcsProvider {
    override val id = "org.cosmicide.plugins.git.vcs"
    override val displayName = "Git Source Control"
    override val description = "Provides Git branch status, file badges, and editor gutter diff hunks."
    override val vcsName = "Git"

    private val statusCache = ConcurrentHashMap<String, MutableStateFlow<VcsRepositoryStatus?>>()
    private val fullStatusCache = ConcurrentHashMap<String, MutableStateFlow<GitStatus?>>()

    override fun supports(projectRoot: File): Boolean = gitService.isRepository(projectRoot)

    override fun observeStatus(projectRoot: File): Flow<VcsRepositoryStatus?> {
        if (!supports(projectRoot)) return flow { emit(null) }
        val key = canonicalKey(projectRoot)
        val state = statusCache.getOrPut(key) { MutableStateFlow(null) }
        return flow {
            if (state.value == null) {
                refreshStatus(projectRoot)
            }
            state.collect { emit(it) }
        }
    }

    fun observeFullStatus(projectRoot: File): Flow<GitStatus?> {
        val key = canonicalKey(projectRoot)
        val state = fullStatusCache.getOrPut(key) { MutableStateFlow(null) }
        return flow {
            if (state.value == null && supports(projectRoot)) {
                refreshStatus(projectRoot)
            }
            state.collect { emit(it) }
        }
    }

    override suspend fun refreshStatus(projectRoot: File): VcsRepositoryStatus? {
        val repoRoot = gitService.resolveRepoRoot(projectRoot) ?: return null
        val gitStatus = gitService.getStatus(repoRoot).getOrNull()
        val vcsStatus = gitStatus?.let(GitParsers::toVcsRepositoryStatus)
        val key = canonicalKey(projectRoot)
        val repoKey = canonicalKey(repoRoot)
        fullStatusCache.getOrPut(key) { MutableStateFlow(null) }.value = gitStatus
        statusCache.getOrPut(key) { MutableStateFlow(null) }.value = vcsStatus
        if (repoKey != key) {
            fullStatusCache.getOrPut(repoKey) { MutableStateFlow(null) }.value = gitStatus
            statusCache.getOrPut(repoKey) { MutableStateFlow(null) }.value = vcsStatus
        }
        return vcsStatus
    }

    override suspend fun getFileDiff(projectRoot: File, file: File): VcsFileDiff? {
        if (!settings.getBoolean(GitService.KEY_SHOW_GUTTER_DIFFS, true)) return null
        val repoRoot = gitService.resolveRepoRoot(projectRoot) ?: return null
        val relPath = relativePath(repoRoot, file) ?: return null
        val rawDiff = gitService.getUnifiedDiffU0(repoRoot, relPath)
        val hunks = GitParsers.parseLineHunks(rawDiff)
        return VcsFileDiff(file = file, hunks = hunks, unifiedDiff = rawDiff)
    }

    override suspend fun getOriginalContent(projectRoot: File, file: File): String? {
        val repoRoot = gitService.resolveRepoRoot(projectRoot) ?: return null
        val relPath = relativePath(repoRoot, file) ?: return null
        return gitService.getOriginalContent(repoRoot, relPath)
    }

    fun clear() {
        statusCache.clear()
        fullStatusCache.clear()
    }

    private fun relativePath(repoRoot: File, file: File): String? {
        return runCatching {
            val rootCanon = repoRoot.canonicalFile.toPath()
            val fileCanon = file.canonicalFile.toPath()
            if (fileCanon.startsWith(rootCanon)) {
                rootCanon.relativize(fileCanon).toString().replace(File.separatorChar, '/')
            } else {
                null
            }
        }.getOrNull()
    }

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalFile.absolutePath }.getOrElse { file.absolutePath }
}

/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import org.cosmicide.vcs.VcsFileChangeKind
import org.cosmicide.vcs.VcsHunkKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitParsersTest {
    @Test
    fun `parses porcelain v2 status with staged unstaged untracked and conflicted`() {
        val raw = """
            # branch.oid 0123456789abcdef0123456789abcdef01234567
            # branch.head main
            # branch.upstream origin/main
            # branch.ab +2 -1
            1 M. N... 100644 100644 100644 abc def src/App.kt
            1 .M N... 100644 100644 100644 abc def README.md
            2 R. N... 100644 100644 100644 abc def R100 new.kt	old.kt
            u UU N... 100644 100644 100644 100644 a b c conflict.txt
            ? scratch.txt
        """.trimIndent()

        val status = GitParsers.parsePorcelainV2Status(raw, GitOperationState.MERGING)
        assertEquals("main", status.branch)
        assertEquals("origin/main", status.tracking)
        assertEquals(2, status.ahead)
        assertEquals(1, status.behind)
        assertEquals(GitOperationState.MERGING, status.operationState)
        assertEquals(2, status.staged.size)
        assertEquals("src/App.kt", status.staged[0].path)
        assertEquals("new.kt", status.staged[1].path)
        assertEquals("old.kt", status.staged[1].originalPath)
        assertEquals(1, status.unstaged.size)
        assertEquals("README.md", status.unstaged[0].path)
        assertEquals(1, status.untracked.size)
        assertEquals("scratch.txt", status.untracked[0].path)
        assertEquals(1, status.conflicted.size)
        assertEquals("conflict.txt", status.conflicted[0].path)

        val vcs = GitParsers.toVcsRepositoryStatus(status)
        assertEquals(VcsFileChangeKind.CONFLICTED, vcs.files["conflict.txt"]?.changeKind)
        assertEquals(VcsFileChangeKind.UNTRACKED, vcs.files["scratch.txt"]?.changeKind)
    }

    @Test
    fun `parses unified zero diff hunks accurately`() {
        val diff = """
            @@ -10,0 +11,3 @@
            +a
            +b
            +c
            @@ -20,2 +23,0 @@
            -x
            -y
            @@ -30 +31,2 @@
            -old
            +new1
            +new2
        """.trimIndent()

        val hunks = GitParsers.parseLineHunks(diff)
        assertEquals(3, hunks.size)
        assertEquals(VcsHunkKind.ADDED, hunks[0].kind)
        assertEquals(10, hunks[0].startLine)
        assertEquals(12, hunks[0].endLine)
        assertEquals(VcsHunkKind.DELETED, hunks[1].kind)
        assertEquals(23, hunks[1].startLine)
        assertEquals(VcsHunkKind.MODIFIED, hunks[2].kind)
        assertEquals(30, hunks[2].startLine)
        assertEquals(31, hunks[2].endLine)
    }

    @Test
    fun `parses branches stashes tags remotes and blame`() {
        val branchOut = "*\tmain\trefs/heads/main\tabc123\torigin/main\tahead 1\tInitial commit\n" +
            " \torigin/dev\trefs/remotes/origin/dev\tdef456\t\t\tWork in progress\n" +
            " \torigin/HEAD\trefs/remotes/origin/HEAD\tdef456\t\t\tignored"
        val branches = GitParsers.parseBranches(branchOut)
        assertEquals(2, branches.size)
        assertTrue(branches[0].isCurrent)
        assertFalse(branches[1].isCurrent)
        assertTrue(branches[1].isRemote)

        val stashOut = "stash@{0}\u001F2 hours ago\u001FWIP on main: quick save"
        val stashes = GitParsers.parseStashes(stashOut)
        assertEquals(1, stashes.size)
        assertEquals(0, stashes[0].index)
        assertEquals("main", stashes[0].branch)
        assertEquals("quick save", stashes[0].message)

        val tagOut = "v1.0.0\u001Ftag\u001F123abc\u001FRelease 1.0\u001F1 day ago"
        val tags = GitParsers.parseTags(tagOut)
        assertEquals(1, tags.size)
        assertTrue(tags[0].isAnnotated)

        val remoteOut = "origin\thttps://github.com/a/b.git (fetch)\norigin\thttps://github.com/a/b.git (push)"
        val remotes = GitParsers.parseRemotes(remoteOut)
        assertEquals(1, remotes.size)
        assertEquals("https://github.com/a/b.git", remotes[0].fetchUrl)

        val blameOut = """
            0123456789abcdef0123456789abcdef01234567 1 1 1
            author Alice
            summary Init
            	fun main() {}
        """.trimIndent()
        val blame = GitParsers.parseBlamePorcelain(blameOut)
        assertEquals(1, blame.size)
        assertEquals("Alice", blame[0].author)
        assertEquals("fun main() {}", blame[0].content)
    }

    @Test
    fun `validates safe refs repository names and progress`() {
        assertTrue(GitParsers.isSafeRef("feature/new-ui_1.0"))
        assertFalse(GitParsers.isSafeRef("-flag"))
        assertFalse(GitParsers.isSafeRef("a..b"))
        assertFalse(GitParsers.isSafeRef("main@{0}"))
        assertEquals("Cosmic-IDE", GitParsers.repositoryName("https://github.com/org/Cosmic-IDE.git"))
        assertEquals(0.45f, GitParsers.gitProgress("Receiving objects: 45% (9/20)")!!, 0.001f)
        assertNull(GitParsers.gitProgress("no percent"))
    }
}

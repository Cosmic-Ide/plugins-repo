package org.cosmicide.plugins.diff

import org.junit.Assert.assertEquals
import org.junit.Test

class DiffToolsTest {

    @Test
    fun summarizeDiffCountsFilesAdditionsAndDeletions() {
        val patch = """
            diff --git a/Main.kt b/Main.kt
            --- a/Main.kt
            +++ b/Main.kt
            @@ -1,3 +1,4 @@
             package demo
            -val x = 1
            +val x = 2
            +val y = 3
        """.trimIndent()
        val summary = summarizeDiff(patch)
        assertEquals(1, summary.files)
        assertEquals(2, summary.additions)
        assertEquals(1, summary.deletions)
    }
}

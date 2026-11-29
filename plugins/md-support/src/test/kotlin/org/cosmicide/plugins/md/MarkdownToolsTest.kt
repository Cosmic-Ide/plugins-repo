package org.cosmicide.plugins.md

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownToolsTest {

    @Test
    fun computeStatsCountsWordsHeadingsAndReadingTime() {
        val md = """
            # Title
            
            ## Section
            Hello world from Cosmic IDE.
        """.trimIndent()
        val stats = MarkdownTools.computeStats(md, wpm = 200)
        assertEquals(2, stats.headings)
        assertEquals(4, stats.lines)
        assertEquals(1, stats.readingMinutes)
        assertTrue(stats.words >= 8)
    }

    @Test
    fun generateTocSkipsHeadingsInsideFencedCodeBlocks() {
        val md = """
            # Intro
            ```bash
            # Not a heading
            ```
            ## Details
        """.trimIndent()
        val toc = MarkdownTools.generateToc(md)
        assertTrue(toc.contains("- [Intro](#intro)"))
        assertTrue(toc.contains("  - [Details](#details)"))
        assertTrue(!toc.contains("Not a heading"))
    }

    @Test
    fun computeFoldRegionsFoldsHeadingsAndCodeBlocks() {
        val md = """
            # Top
            Intro line
            ## Sub
            ```kotlin
            fun main() {}
            ```
            Done
        """.trimIndent()
        val regions = MarkdownTools.computeFoldRegions(md)
        assertTrue(regions.any { it.startLine == 0 && it.endLine == 6 })
        assertTrue(regions.any { it.startLine == 2 && it.endLine == 6 })
        assertTrue(regions.any { it.startLine == 3 && it.endLine == 5 })
    }
}

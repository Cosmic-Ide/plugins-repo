package org.cosmicide.plugins.json

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonToolsTest {

    @Test
    fun formatSortsKeysAndIndents() {
        val raw = """{"z":1,"a":{"d":4,"b":2}}"""
        val formatted = JsonTools.format(raw, indentSpaces = 2, sortKeys = true)
        assertNotNull(formatted)
        val lines = formatted!!.trim().lines()
        val idxA = lines.indexOfFirst { it.contains("\"a\"") }
        val idxZ = lines.indexOfFirst { it.contains("\"z\"") }
        val idxB = lines.indexOfFirst { it.contains("\"b\"") }
        val idxD = lines.indexOfFirst { it.contains("\"d\"") }
        assertTrue(idxA in 0 until idxZ)
        assertTrue(idxB in 0 until idxD)
    }

    @Test
    fun minifyCompactsJson() {
        val raw = """
            {
              "name": "cosmic",
              "items": [1, 2, 3]
            }
        """.trimIndent()
        val minified = JsonTools.minify(raw)
        assertNotNull(minified)
        assertTrue(!minified!!.contains('\n'))
        assertTrue(minified.contains("\"cosmic\""))
    }

    @Test
    fun validateReportsLineForBrokenJson() {
        val broken = "{\n  \"a\": 1,\n  \"b\": \n}"
        val err = JsonTools.validate(broken)
        assertNotNull(err)
        assertTrue(err!!.line >= 2)
    }

    @Test
    fun validatePassesForValidJson() {
        assertNull(JsonTools.validate("""{"ok": true, "arr": [1, 2]}"""))
    }

    @Test
    fun foldRegionsIgnoreBracesInsideStrings() {
        val text = """
            {
              "pattern": "{not a fold}",
              "nested": {
                "x": 1
              }
            }
        """.trimIndent()
        val regions = JsonTools.computeFoldRegions(text)
        assertEquals(2, regions.size)
        assertEquals(0, regions[0].startLine)
        assertEquals(5, regions[0].endLine)
        assertEquals(2, regions[1].startLine)
        assertEquals(4, regions[1].endLine)
    }
}

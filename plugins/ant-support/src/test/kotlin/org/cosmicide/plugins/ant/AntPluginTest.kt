package org.cosmicide.plugins.ant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AntPluginTest {
    @Test
    fun parseAntTargetsIgnoresHeadersAndExtractsMainAndOtherTargets() {
        val sample = """
            Buildfile: /workspace/demo/build.xml

            Main targets:

             clean    Delete build outputs
             compile  Compile Java sources
             jar      Build JAR archive

            Other targets:

             init

            Default target: jar
        """.trimIndent()

        assertEquals(listOf("clean", "compile", "jar", "init"), parseAntTargets(sample))
    }

    @Test
    fun splitArgumentsAndShellQuotingHandleSpacesAndQuotes() {
        val args = splitAntShellArguments("""-Dmsg="hello world" -Dflag='single value' -quiet""")
        assertEquals(listOf("-Dmsg=hello world", "-Dflag=single value", "-quiet"), args)

        val cmd = antShellCommand(context = null, targets = listOf("my target"))
        assertTrue(cmd.contains("'my target'"))
        assertFalse(cmd.contains("ant my target"))
    }
}

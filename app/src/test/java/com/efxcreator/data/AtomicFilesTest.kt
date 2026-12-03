package com.efxcreator.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AtomicFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writesNewFileAndLeavesNoTempFile() {
        val f = tmp.root.resolve("a.json")
        f.writeTextAtomically("hello")
        assertEquals("hello", f.readText())
        assertEquals(listOf("a.json"), tmp.root.list()!!.toList())
    }

    @Test
    fun replacesExistingFile() {
        val f = tmp.root.resolve("a.json")
        f.writeText("old")
        f.writeTextAtomically("new")
        assertEquals("new", f.readText())
    }

    @Test
    fun failedWriteKeepsOriginalAndCleansUp() {
        val f = tmp.root.resolve("a.json")
        f.writeText("original")
        try {
            f.writeAtomically { out ->
                out.write("partial".toByteArray())
                throw IOException("disk full")
            }
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertEquals("original", f.readText())
        assertEquals(listOf("a.json"), tmp.root.list()!!.toList())
    }

    @Test
    fun createsMissingParentFolder() {
        val f = tmp.root.resolve("sub/dir/b.efx")
        f.writeBytesAtomically(byteArrayOf(1, 2, 3))
        assertTrue(f.isFile)
        assertEquals(3, f.length())
        assertFalse(f.parentFile!!.list()!!.any { it.endsWith(".tmp") })
    }
}

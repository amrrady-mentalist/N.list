package com.notesapp.offline

import com.notesapp.offline.data.SafeFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafeFileTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun writesTheWholeFileAndLeavesNoTempBehind() {
        val target = File(folder.root, "notes.json")
        assertTrue(SafeFile.writeTextAtomically(target, """[{"id":"1"}]"""))
        assertEquals("""[{"id":"1"}]""", target.readText())
        assertFalse(File(folder.root, "notes.json.tmp").exists())
    }

    @Test
    fun overwritesAnExistingFileCompletely() {
        val target = File(folder.root, "notes.json")
        SafeFile.writeTextAtomically(target, "a-long-first-version")
        SafeFile.writeTextAtomically(target, "short")
        assertEquals("short", target.readText())
    }

    @Test
    fun corruptFileIsMovedAsideNotOverwritten() {
        val target = File(folder.root, "notes.json")
        target.writeText("{not json")
        val kept = SafeFile.quarantineCorrupt(target, "notes.corrupt")
        assertNotNull(kept)
        assertFalse(target.exists())
        assertEquals("{not json", kept!!.readText())
    }

    @Test
    fun aSecondQuarantineKeepsBothCopies() {
        val first = File(folder.root, "notes.json")
        first.writeText("first-bad")
        val keptFirst = SafeFile.quarantineCorrupt(first, "notes.corrupt")

        val second = File(folder.root, "notes.json")
        second.writeText("second-bad")
        val keptSecond = SafeFile.quarantineCorrupt(second, "notes.corrupt")

        assertNotNull(keptFirst)
        assertNotNull(keptSecond)
        // Both rescue copies survive: the older one is not overwritten by the
        // newer corruption, which is what the old fixed-name copy did.
        assertEquals("first-bad", keptFirst!!.readText())
        assertEquals("second-bad", keptSecond!!.readText())
    }

    @Test
    fun onlyTheNewestRescueCopiesAreKept() {
        repeat(12) { i ->
            val f = File(folder.root, "notes.json")
            f.writeText("bad-$i")
            SafeFile.quarantineCorrupt(f, "notes.corrupt", keep = 3)
        }
        val remaining = folder.root.listFiles()!!.filter { it.name.startsWith("notes.corrupt.") }
        assertEquals(3, remaining.size)
    }
}

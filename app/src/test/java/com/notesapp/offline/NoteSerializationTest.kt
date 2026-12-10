package com.notesapp.offline

import com.notesapp.offline.data.Note
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteSerializationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun legacyInlineDrawingStillReads() {
        val legacy = """{"id":"n1","title":"t","body":"b","drawingPngBase64":"AAAA"}"""
        val note = json.decodeFromString<Note>(legacy)
        assertTrue(note.isDrawing)
        assertNull(note.drawingFile)
        assertEquals("AAAA", note.drawingPngBase64)
    }

    @Test
    fun drawingFileCountsAsADrawing() {
        val note = Note(id = "n1", drawingFile = "n1.png")
        assertTrue(note.isDrawing)
        val roundTripped = json.decodeFromString<Note>(json.encodeToString(note))
        assertEquals("n1.png", roundTripped.drawingFile)
        assertNull(roundTripped.drawingPngBase64)
    }

    @Test
    fun aNoteWithNoDrawingIsNotADrawing() {
        val note = Note(id = "n1", title = "plain")
        assertTrue(!note.isDrawing)
    }

    @Test
    fun unknownKeysFromANewerVersionAreIgnored() {
        val future = """{"id":"n1","title":"t","somethingNew":{"a":1}}"""
        val note = json.decodeFromString<Note>(future)
        assertEquals("n1", note.id)
        assertEquals("t", note.title)
    }
}

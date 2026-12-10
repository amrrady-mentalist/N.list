package com.notesapp.offline.data

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The single source of truth for notes.
 *
 * Storage is still one JSON file on disk at `filesDir/notes.json` (no
 * database, easy to inspect or pull), but the in-memory list is authoritative
 * while the app runs:
 *
 * - Every read comes from [notes], a StateFlow, so the list screen and the
 *   editor always see the same objects. Previously the editor wrote straight
 *   to disk while the list kept its own separate copy, which is how a forced
 *   note could appear in one place and not the other.
 * - Writes mutate memory immediately and are flushed to disk on a short
 *   debounce ([FLUSH_DEBOUNCE_MS]) instead of on every keystroke. Typing used
 *   to re-read *and* rewrite the whole file for every character; with drawings
 *   inline that was megabytes per keystroke.
 * - The flush is durable ([SafeFile.writeAtomically]) and reports failure
 *   through [storageError] rather than failing silently.
 * - A file that fails to parse is moved aside under a numbered name and the
 *   problem is surfaced ([loadProblem]) instead of quietly looking like "all
 *   notes are gone".
 *
 * Drawings are migrated out of the JSON into `filesDir/drawings/` on first
 * load; see [DrawingStore].
 */
class NotesRepository(context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val file: File = File(context.filesDir, "notes.json")
    private val drawings = DrawingStore(context)

    private val _notes = MutableStateFlow<List<Note>>(emptyList())
    val notes: StateFlow<List<Note>> = _notes.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Non-null when the last load found a file it could not read. The text
     *  names the rescue copy so it can be recovered by hand. */
    private val _loadProblem = MutableStateFlow<String?>(null)
    val loadProblem: StateFlow<String?> = _loadProblem.asStateFlow()

    /** Non-null when the last flush failed to write. Cleared by a successful one. */
    private val _storageError = MutableStateFlow<String?>(null)
    val storageError: StateFlow<String?> = _storageError.asStateFlow()

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dirty = AtomicBoolean(false)
    private val version = AtomicInteger(0)
    private var flushJob: Job? = null

    // ---- Reads -------------------------------------------------------

    /** Loads from disk once. Safe to call from anywhere, any number of times. */
    suspend fun ensureLoaded() {
        if (_loaded.value) return
        mutex.withLock {
            if (_loaded.value) return
            loadLocked()
        }
    }

    /** Same as before for callers that want the list; now served from memory. */
    suspend fun loadAll(): List<Note> {
        ensureLoaded()
        return _notes.value
    }

    /** Synchronous read for UI code that already knows the cache is loaded. */
    fun getNote(id: String): Note? = _notes.value.firstOrNull { it.id == id }

    /** Re-reads everything from disk, discarding unsaved in-memory changes.
     *  Used after a backup restore replaces the file underneath us. */
    suspend fun reload() {
        flushJob?.cancel()
        mutex.withLock {
            _loaded.value = false
            loadLocked()
        }
    }

    // ---- Writes ------------------------------------------------------

    /** Applies [note] to memory now and schedules a disk flush. Callable from
     *  the main thread: no I/O happens here. */
    fun upsert(note: Note) {
        if (!_loaded.value) {
            // Nothing has been read from disk yet. Applying the change to the
            // empty in-memory list first would let the next flush write a
            // one-note file over the real one, so load, then apply.
            scope.launch { ensureLoaded(); applyUpsert(note) }
            return
        }
        applyUpsert(note)
    }

    private fun applyUpsert(note: Note) {
        _notes.update { current ->
            val index = current.indexOfFirst { it.id == note.id }
            if (index >= 0) {
                current.toMutableList().also { it[index] = note }
            } else {
                listOf(note) + current
            }
        }
        markDirty()
    }

    fun delete(noteId: String) {
        if (!_loaded.value) {
            scope.launch { ensureLoaded(); delete(noteId) }
            return
        }
        val removed = _notes.value.firstOrNull { it.id == noteId }
        _notes.update { current -> current.filterNot { it.id == noteId } }
        removed?.drawingFile?.let { drawings.delete(it) }
        markDirty()
    }

    fun deleteMany(noteIds: Set<String>) {
        if (noteIds.isEmpty()) return
        if (!_loaded.value) {
            scope.launch { ensureLoaded(); deleteMany(noteIds) }
            return
        }
        val removed = _notes.value.filter { it.id in noteIds }
        _notes.update { current -> current.filterNot { it.id in noteIds } }
        removed.forEach { note -> note.drawingFile?.let { drawings.delete(it) } }
        markDirty()
    }

    /** Replaces the whole list (backup restore) and writes it out immediately. */
    suspend fun replaceAll(notes: List<Note>) = withContext(Dispatchers.IO) {
        _notes.value = notes
        _loaded.value = true
        dirty.set(true)
        version.incrementAndGet()
        mutex.withLock { flushLocked() }
    }

    /** Stores a note's drawing bytes as its own file and points the note at it. */
    suspend fun saveDrawing(noteId: String, pngBytes: ByteArray?): Note? = withContext(Dispatchers.IO) {
        ensureLoaded()
        val existing = getNote(noteId) ?: return@withContext null
        if (pngBytes == null || pngBytes.isEmpty()) {
            existing.drawingFile?.let { drawings.delete(it) }
            val updated = existing.copy(drawingFile = null, drawingPngBase64 = null, updatedAt = System.currentTimeMillis())
            upsert(updated)
            return@withContext updated
        }
        if (!drawings.write(noteId, pngBytes)) {
            _storageError.value = "Couldn't save that drawing."
            return@withContext null
        }
        val updated = existing.copy(
            drawingFile = drawings.fileName(noteId),
            drawingPngBase64 = null,
            updatedAt = System.currentTimeMillis()
        )
        upsert(updated)
        return@withContext updated
    }

    fun drawingBytes(name: String?): ByteArray? = drawings.readBytes(name)

    // ---- Flushing ----------------------------------------------------

    /** Schedules a flush after a short quiet period. Repeated calls while one
     *  is pending are free. */
    fun flushSoon() {
        synchronized(this) {
            if (flushJob?.isActive == true) return
            flushJob = scope.launch {
                delay(FLUSH_DEBOUNCE_MS)
                flushNow()
            }
        }
    }

    /** Writes any pending change immediately. Called when the app goes to the
     *  background and before anything that replaces the file. */
    suspend fun flush() = withContext(Dispatchers.IO) {
        synchronized(this@NotesRepository) { flushJob?.cancel() }
        mutex.withLock { flushLocked() }
    }

    private suspend fun flushNow() {
        mutex.withLock { flushLocked() }
    }

    private fun markDirty() {
        dirty.set(true)
        version.incrementAndGet()
        flushSoon()
    }

    /** Caller must hold [mutex]. */
    private fun flushLocked() {
        // Belt and braces: never write the file before it has been read.
        if (!_loaded.value) return
        if (!dirty.get()) return
        val snapshotVersion = version.get()
        val snapshot = _notes.value
        val ok = SafeFile.writeTextAtomically(file, json.encodeToString(snapshot))
        if (!ok) {
            _storageError.value = "Couldn't save notes to storage."
            return
        }
        _storageError.value = null
        // Only clear the flag if nothing changed while we were writing —
        // otherwise a keystroke that landed mid-write would be dropped.
        if (version.get() == snapshotVersion) dirty.set(false) else flushSoon()
    }

    // ---- Loading -----------------------------------------------------

    /** Caller must hold [mutex]. */
    private fun loadLocked() {
        val parsed: List<Note> = readNotesLocked()
        val migrated = migrateDrawingsLocked(parsed)
        _notes.value = migrated
        _loaded.value = true
        if (migrated !== parsed) {
            dirty.set(true)
            version.incrementAndGet()
            flushLocked()
        }
    }

    private fun readNotesLocked(): List<Note> {
        if (!file.exists()) return emptyList()
        val text = runCatching { file.readText() }.getOrNull()
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<Note>>(text) }
            .getOrElse {
                // Move the bad file aside under a numbered name: the bytes are
                // kept for recovery, nothing overwrites them, and the app does
                // not keep a corrupt file in place for the next save to replace.
                val kept = SafeFile.quarantineCorrupt(file, "notes.corrupt")
                _loadProblem.value = if (kept != null) {
                    "Your notes file couldn't be read. It was kept as ${kept.name} — no notes were deleted."
                } else {
                    "Your notes file couldn't be read."
                }
                emptyList()
            }
    }

    /** One-time move of inline base64 drawings into their own files. */
    private fun migrateDrawingsLocked(notes: List<Note>): List<Note> {
        val needsMigration = notes.any { it.drawingPngBase64 != null && it.drawingFile == null }
        if (!needsMigration) return notes
        // Keep a copy of the pre-migration JSON in case the decode below
        // disagrees with anything; it is small (one copy, never overwritten).
        runCatching {
            val backup = File(file.parentFile, "notes.pre-drawing-migration.json")
            if (file.exists() && !backup.exists()) file.copyTo(backup, overwrite = false)
        }
        var changed = false
        val migrated = notes.map { note ->
            val base64 = note.drawingPngBase64
            if (base64 != null && note.drawingFile == null) {
                val bytes = runCatching { Base64.decode(base64, Base64.NO_WRAP) }.getOrNull()
                if (bytes != null && bytes.isNotEmpty() && drawings.write(note.id, bytes)) {
                    changed = true
                    note.copy(drawingFile = drawings.fileName(note.id), drawingPngBase64 = null)
                } else {
                    // Leave it inline rather than lose it.
                    note
                }
            } else {
                note
            }
        }
        return if (changed) migrated else notes
    }

    companion object {
        /** Long enough to coalesce a burst of keystrokes, short enough that a
         *  process death loses at most a fraction of a second of typing. */
        const val FLUSH_DEBOUNCE_MS = 400L
    }
}

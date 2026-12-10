package com.notesapp.offline.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.notesapp.offline.data.ChecklistItem
import com.notesapp.offline.data.Note
import com.notesapp.offline.data.NoteColor
import com.notesapp.offline.data.NotesRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class NoteFilter { ALL, PINNED, CHECKLISTS, DRAWINGS, ARCHIVED }

/**
 * Filtering/search over the notes repository.
 *
 * This ViewModel no longer keeps its own copy of the notes: [NotesRepository]
 * is the single source of truth (its `notes` StateFlow), and this combines it
 * with the current filter and search query. That removes the old split where
 * the lock flow wrote notes straight to the repository while this class held a
 * separate in-memory list — the two could disagree until something forced a
 * refresh, which is exactly the kind of bug a new screen would have inherited.
 */
class NotesViewModel(private val repo: NotesRepository) : ViewModel() {

    private val _filter = MutableStateFlow(NoteFilter.ALL)
    val filter: StateFlow<NoteFilter> = _filter.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    val loaded: StateFlow<Boolean> = repo.loaded

    /** Set when notes.json could not be read on load; the list screen shows it
     *  instead of pretending the app is simply empty. */
    val loadProblem: StateFlow<String?> = repo.loadProblem

    /** Set when a save failed, so it can be reported rather than swallowed. */
    val storageError: StateFlow<String?> = repo.storageError

    val notes: StateFlow<List<Note>> = combine(repo.notes, _filter, _query) { all, filter, query ->
        val base = when (filter) {
            NoteFilter.ALL -> all.filterNot { it.archived }
            NoteFilter.PINNED -> all.filterNot { it.archived }.filter { it.pinned }
            NoteFilter.CHECKLISTS -> all.filterNot { it.archived }.filter { it.isChecklist }
            NoteFilter.DRAWINGS -> all.filterNot { it.archived }.filter { it.isDrawing }
            NoteFilter.ARCHIVED -> all.filter { it.archived }
        }
        val searched = if (query.isBlank()) {
            base
        } else {
            base.filter { n ->
                n.title.contains(query, ignoreCase = true) ||
                    n.body.contains(query, ignoreCase = true) ||
                    n.checklist.any { item -> item.text.contains(query, ignoreCase = true) }
            }
        }
        searched.sortedWith(compareByDescending<Note> { it.pinned }.thenByDescending { it.updatedAt })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        viewModelScope.launch { repo.ensureLoaded() }
    }

    /** Kept for callers that used to force a reload (e.g. leaving Magic
     *  Settings after a restore); now it just makes sure anything pending has
     *  reached disk. */
    fun refresh() {
        viewModelScope.launch {
            repo.ensureLoaded()
            repo.flush()
        }
    }

    fun setFilter(f: NoteFilter) { _filter.value = f }
    fun setQuery(q: String) { _query.value = q }

    fun getNote(id: String): Note? = repo.getNote(id)

    /** Updates memory immediately and schedules the disk write — no I/O on the
     *  main thread, so this is safe to call on every keystroke. */
    fun save(note: Note) {
        repo.upsert(note.copy(updatedAt = System.currentTimeMillis()))
    }

    fun delete(noteId: String) = repo.delete(noteId)

    fun deleteMany(noteIds: Set<String>) = repo.deleteMany(noteIds)

    fun togglePin(noteId: String) {
        val note = getNote(noteId) ?: return
        save(note.copy(pinned = !note.pinned))
    }

    fun togglePinMany(noteIds: Set<String>) {
        if (noteIds.isEmpty()) return
        val targetNotes = repo.notes.value.filter { it.id in noteIds }
        val newPinned = !(targetNotes.isNotEmpty() && targetNotes.all { it.pinned })
        val now = System.currentTimeMillis()
        targetNotes.forEach { save(it.copy(pinned = newPinned, updatedAt = now)) }
    }

    fun toggleArchive(noteId: String) {
        val note = getNote(noteId) ?: return
        save(note.copy(archived = !note.archived))
    }

    fun toggleArchiveMany(noteIds: Set<String>) {
        if (noteIds.isEmpty()) return
        val targetNotes = repo.notes.value.filter { it.id in noteIds }
        val newArchived = !(targetNotes.isNotEmpty() && targetNotes.all { it.archived })
        val now = System.currentTimeMillis()
        targetNotes.forEach { save(it.copy(archived = newArchived, updatedAt = now)) }
    }

    fun setColor(noteId: String, color: NoteColor) {
        val note = getNote(noteId) ?: return
        save(note.copy(color = color))
    }

    fun setChecklist(noteId: String, checklist: List<ChecklistItem>) {
        val note = getNote(noteId) ?: return
        save(note.copy(checklist = checklist))
    }

    /** Writes the drawing to its own PNG file (off the main thread) and points
     *  the note at it. */
    fun saveDrawing(noteId: String, pngBytes: ByteArray?) {
        viewModelScope.launch { repo.saveDrawing(noteId, pngBytes) }
    }
}

class NotesViewModelFactory(private val repo: NotesRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        @Suppress("UNCHECKED_CAST")
        return NotesViewModel(repo) as T
    }
}

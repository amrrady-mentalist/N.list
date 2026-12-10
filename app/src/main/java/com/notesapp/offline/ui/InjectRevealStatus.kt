package com.notesapp.offline.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the most recent PIN reveal needed an Inject value and didn't get one.
 *
 * The lock flow and the note screen are separate composables with no shared
 * state between them, so this tiny app-level flag is how the reveal can tell
 * the note screen "the word didn't arrive" — the note then shows a small
 * notice instead of just appearing with the placeholder quietly stripped out.
 */
object InjectRevealStatus {
    private val _valueMissing = MutableStateFlow(false)
    val valueMissing: StateFlow<Boolean> = _valueMissing.asStateFlow()

    fun setValueMissing(missing: Boolean) {
        _valueMissing.value = missing
    }

    fun clear() {
        _valueMissing.value = false
    }
}

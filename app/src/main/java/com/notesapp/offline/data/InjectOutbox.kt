package com.notesapp.offline.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Everything the Inject feature sends goes through here instead of being fired
 * from a screen's own `rememberCoroutineScope`.
 *
 * Two things used to go wrong with the old fire-and-forget sends:
 * - Leaving the note within the request's 6-second window cancelled the
 *   coroutine and the word was simply never sent, with nothing to say so.
 * - A failed POST (network drop, server error) was invisible: the Boolean
 *   result was thrown away.
 *
 * Now each send is retried a couple of times on its own application-level
 * scope (so closing the note can't cancel it), and a send that still fails
 * lands in [failed], which the note screen shows as a small "not sent" bar
 * with a retry. Nothing is silently lost, and nothing about the send is
 * visible while it succeeds.
 */
class InjectOutbox(private val client: InjectApiClient = InjectApiClient()) {

    data class FailedSend(
        val id: Long,
        val url: String,
        val value: String,
        val label: String,
        val at: Long = System.currentTimeMillis()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextId = AtomicLong(1)

    private val _failed = MutableStateFlow<List<FailedSend>>(emptyList())
    val failed: StateFlow<List<FailedSend>> = _failed.asStateFlow()

    /** Fires a send. Returns immediately; delivery happens in the background. */
    fun send(url: String?, value: String, label: String) {
        if (url.isNullOrBlank() || value.isBlank()) return
        scope.launch { deliver(url, value, label) }
    }

    private suspend fun deliver(url: String, value: String, label: String) {
        for (attempt in 0 until ATTEMPTS) {
            if (client.sendValue(url, value)) {
                // A retry that succeeds clears the matching failure entry.
                _failed.update { list -> list.filterNot { it.value == value && it.url == url } }
                return
            }
            if (attempt < ATTEMPTS - 1) delay(RETRY_DELAYS_MS[attempt])
        }
        _failed.update { list ->
            list.filterNot { it.value == value && it.url == url } +
                FailedSend(nextId.getAndIncrement(), url, value, label)
        }
    }

    fun retryAll() {
        val pending = _failed.value
        if (pending.isEmpty()) return
        _failed.value = emptyList()
        pending.forEach { send(it.url, it.value, it.label) }
    }

    fun dismissAll() {
        _failed.value = emptyList()
    }

    companion object {
        /** Shared instance: the note editor, the list screen's Delete Peek
         *  trigger and the lock flow all send through the same queue. */
        val shared = InjectOutbox()

        private const val ATTEMPTS = 3
        private val RETRY_DELAYS_MS = longArrayOf(700L, 2500L)
    }
}

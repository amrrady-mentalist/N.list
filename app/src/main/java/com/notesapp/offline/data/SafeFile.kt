package com.notesapp.offline.data

import java.io.File
import java.io.FileOutputStream

/**
 * Crash-safe file helpers shared by every repository.
 *
 * Two problems this exists to fix, both of which used to be able to destroy
 * real user data:
 *
 * 1. `writeText()` + `renameTo()` without checking anything. The rename's
 *    Boolean result was ignored, and the bytes were never flushed to the
 *    device — a power loss or a low-memory kill right after the write could
 *    leave the old file intact while the app believed the new one was saved,
 *    or leave a zero-length file behind. [writeAtomically] fsyncs the temp
 *    file before renaming it over the target, verifies the rename, and
 *    reports honestly whether the bytes actually landed.
 *
 * 2. Overwriting the only copy of a corrupt file. The old code copied a
 *    failed-to-parse `notes.json` to a fixed `notes.corrupt.json` name with
 *    `overwrite = true`, so a second corruption destroyed the first one's
 *    rescue copy — and the live file was then overwritten by the next save
 *    anyway. [quarantineCorrupt] *moves* the bad file aside under a
 *    timestamped name (never overwriting an earlier rescue copy), prunes
 *    only the oldest ones, and leaves no half-read file behind for the next
 *    save to clobber.
 */
object SafeFile {

    /** Writes [bytes] to [target] durably: full write to a sibling temp file,
     *  fsync, then rename over the target. Returns true only when the target
     *  now holds exactly [bytes]. Never throws. */
    fun writeAtomically(target: File, bytes: ByteArray): Boolean {
        val dir = target.parentFile ?: return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val tmp = File(dir, target.name + ".tmp")
        val wrote = runCatching {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                // Forces the bytes onto the physical device before the rename,
                // so the rename can never publish a file whose contents were
                // still sitting in the page cache when the process died.
                out.fd.sync()
            }
            true
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { tmp.delete() }
            return false
        }
        if (runCatching { tmp.renameTo(target) }.getOrDefault(false)) return true
        // Some filesystems refuse rename-over-existing; drop the target first
        // and try once more. The window here is a single rename, not a write.
        val replaced = runCatching { target.delete() && tmp.renameTo(target) }.getOrDefault(false)
        if (!replaced) runCatching { tmp.delete() }
        return replaced
    }

    fun writeTextAtomically(target: File, text: String): Boolean =
        writeAtomically(target, text.toByteArray(Charsets.UTF_8))

    /**
     * Moves [file] aside as `<prefix>.<timestamp>.json` so its bytes survive a
     * parse failure instead of being overwritten by the next save. Keeps the
     * newest [keep] rescue copies and deletes only older ones. Returns the
     * file the bytes now live in, or null if nothing could be preserved.
     */
    fun quarantineCorrupt(file: File, prefix: String, keep: Int = 8): File? {
        if (!file.exists()) return null
        val dir = file.parentFile ?: return null
        val dest = File(dir, "$prefix.${nextStamp()}.json")
        val moved = runCatching { file.renameTo(dest) }.getOrDefault(false)
        val result = if (moved) dest else runCatching {
            file.copyTo(dest, overwrite = false)
            file.delete()
            dest
        }.getOrNull()
        prune(dir, prefix, keep)
        return result
    }

    /** Strictly increasing millisecond stamp, so two corruptions in the same
     *  millisecond can never pick the same file name and overwrite each other. */
    private val lastStamp = java.util.concurrent.atomic.AtomicLong(0L)

    private fun nextStamp(): Long {
        while (true) {
            val previous = lastStamp.get()
            val next = maxOf(System.currentTimeMillis(), previous + 1)
            if (lastStamp.compareAndSet(previous, next)) return next
        }
    }

    /** Oldest-first cleanup of `<prefix>.<digits>.json` rescue copies. */
    private fun prune(dir: File, prefix: String, keep: Int) {
        val pattern = Regex("^${Regex.escape(prefix)}\\.(\\d+)\\.json$")
        val rescued = dir.listFiles()
            ?.mapNotNull { f -> pattern.matchEntire(f.name)?.let { f to it.groupValues[1].toLongOrNull() } }
            ?.sortedByDescending { it.second }
            ?: return
        rescued.drop(keep).forEach { (f, _) -> runCatching { f.delete() } }
    }
}

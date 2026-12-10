package com.notesapp.offline.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
private data class BackupManifest(
    val formatVersion: Int = 2,
    val exportedAt: Long = System.currentTimeMillis()
)

/** Result of a successful [BackupRepository.import] — just enough for the
 *  settings screen to show a meaningful "restored N notes, M effects"
 *  confirmation instead of a bare "Done". */
data class BackupSummary(
    val noteCount: Int,
    val effectCount: Int,
    /** True if the backup had a home-screen widget picked — since a real
     *  widget binding can't survive being copied to a different install
     *  (or even a fresh reinstall of the same app), the caller should tell
     *  the person they'll need to re-pick it in Settings. */
    val widgetNeedsRepick: Boolean,
    /** Name of the snapshot directory holding the state from *before* this
     *  restore, so it can be undone from Settings. Null if nothing needed
     *  saving (fresh install with no data). */
    val previousStateSnapshot: String? = null
)

/** Thrown when [BackupRepository.import] is given a file that isn't a
 *  backup this app produced (wrong format, corrupted zip, notes.json
 *  missing entirely, etc.) — callers show its message to the user rather
 *  than silently doing nothing or half-restoring. */
class InvalidBackupException(message: String) : Exception(message)

/**
 * Exports/imports everything the app knows about — notes, every Magic
 * Settings effect, drawings, and the actual bytes of every photo/icon
 * override those effects reference — as one self-contained ZIP file.
 *
 * Restoring is still a full replace, not a merge. What changed is that it is
 * now *all or nothing*:
 *
 * 1. Every entry is streamed into a staging directory and validated first.
 *    Nothing in the live app is touched until the whole backup has been read
 *    and its notes have parsed.
 * 2. The current state is copied into a timestamped snapshot
 *    (`filesDir/restore_snapshots/…`) before anything is replaced, so a
 *    restore can be undone from Settings.
 * 3. Only then are the files swapped in, drawings and media first and the
 *    JSON last, so the JSON never points at a file that isn't there yet.
 *
 * Entry names coming out of the zip are never used as paths: media is stored
 * under a content hash, and drawing entries must match a strict pattern. A
 * hand-made or hostile zip therefore cannot write outside the app's own
 * directories (previously a `../` in an entry name could).
 */
class BackupRepository(
    private val notesRepo: NotesRepository,
    private val magicRepo: MagicRepository,
    private val themeRepo: ThemeRepository,
    private val filesDir: File = magicRepo.mediaDir.parentFile ?: magicRepo.mediaDir
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val drawingsDir: File get() = File(filesDir, DrawingStore.DRAWINGS_DIR)
    private val snapshotsDir: File get() = File(filesDir, SNAPSHOTS_DIR)

    // ---- Export ------------------------------------------------------

    suspend fun export(output: OutputStream) = withContext(Dispatchers.IO) {
        val notes = notesRepo.loadAll()
        val store = magicRepo.load()
        val theme = themeRepo.load()

        ZipOutputStream(output).use { zip ->
            fun writeEntry(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }

            writeEntry("manifest.json", json.encodeToString(BackupManifest()).toByteArray())
            writeEntry("notes.json", json.encodeToString(notes).toByteArray())
            writeEntry("magic_store.json", json.encodeToString(store).toByteArray())
            writeEntry("theme.json", json.encodeToString(mapOf("mode" to theme.name)).toByteArray())

            // Every photo/icon override the Magic Settings reference, keyed
            // by filename under media/ — a plain Set so a file referenced
            // from more than one field (unlikely, but cheap to guard) isn't
            // written twice.
            val mediaPaths = buildSet {
                store.lockBackgroundPath?.let { add(it) }
                store.homeWallpaperPath?.let { add(it) }
                store.notesIconPath?.let { add(it) }
                addAll(store.appIconOverrides.values)
            }
            for (path in mediaPaths) {
                val file = File(path)
                if (file.exists() && file.length() in 1..MAX_MEDIA_BYTES) {
                    writeEntry("media/${file.name}", file.readBytes())
                }
            }

            // Drawings live outside notes.json now; carry their bytes too.
            for (note in notes) {
                val name = note.drawingFile ?: continue
                val file = File(drawingsDir, name)
                if (file.exists()) writeEntry("drawings/$name", file.readBytes())
            }
        }
    }

    // ---- Import ------------------------------------------------------

    suspend fun import(input: InputStream): BackupSummary = withContext(Dispatchers.IO) {
        val staging = newWorkDir("restore_staging")
        try {
            val staged = stageZip(input, staging)
            applyStaged(staged)
        } finally {
            // On failure nothing outside the staging directory was touched;
            // on success everything was already copied out of it.
            staging.deleteRecursively()
        }
    }

    /** Restores the newest pre-restore snapshot, if there is one. */
    suspend fun undoLastRestore(): BackupSummary = withContext(Dispatchers.IO) {
        val snapshot = latestSnapshot() ?: throw InvalidBackupException("There's no earlier state saved to go back to.")
        val staging = newWorkDir("restore_undo")
        try {
            val staged = StageDir(
                notes = readStagedNotes(snapshot) ?: throw InvalidBackupException("That saved state is unreadable."),
                store = readStagedStore(snapshot),
                theme = readStagedTheme(snapshot),
                media = copyDir(File(snapshot, "media"), File(staging, "media")),
                drawings = copyDir(File(snapshot, "drawings"), File(staging, "drawings"))
            )
            applyStaged(staged)
        } finally {
            staging.deleteRecursively()
        }
    }

    fun hasSnapshot(): Boolean = latestSnapshot() != null

    // ---- Staging -----------------------------------------------------

    private data class StageDir(
        val notes: List<Note>,
        val store: MagicStore?,
        val theme: ThemeMode?,
        val media: Map<String, File>,
        val drawings: Map<String, File>
    )

    /**
     * Reads the zip into [staging] and validates it. Returns the parsed notes,
     * store and the staged file maps. Throws [InvalidBackupException] for
     * anything that isn't a backup this app wrote.
     */
    private fun stageZip(input: InputStream, staging: File): StageDir {
        val mediaDir = File(staging, "media").apply { mkdirs() }
        val drawingsOut = File(staging, "drawings").apply { mkdirs() }
        val mediaIndex = mutableMapOf<String, File>()
        var totalBytes = 0L

        ZipInputStream(input).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                val rawName = entry.name
                if (!entry.isDirectory) {
                    val safe = rawName.replace('\\', '/')
                    when {
                        safe == "notes.json" -> streamTo(zip, File(staging, "notes.json"), MAX_JSON_BYTES)
                        safe == "magic_store.json" -> streamTo(zip, File(staging, "magic_store.json"), MAX_JSON_BYTES)
                        safe == "theme.json" -> streamTo(zip, File(staging, "theme.json"), MAX_JSON_BYTES)
                        safe.startsWith("media/") -> {
                            val original = safe.removePrefix("media/")
                            val temp = File(mediaDir, "entry_${mediaIndex.size}_${System.nanoTime()}")
                            streamTo(zip, temp, MAX_MEDIA_BYTES)
                            totalBytes += temp.length()
                            if (original.isNotBlank() && temp.length() > 0) {
                                // Store under a content hash so two different
                                // files that happen to share a name can't
                                // overwrite each other, and so a name from the
                                // zip can never decide the destination path.
                                val stored = File(mediaDir, hashNameFor(original, temp))
                                if (temp.renameTo(stored) || temp.copyTo(stored, overwrite = true).exists()) {
                                    temp.delete()
                                    mediaIndex[original] = stored
                                }
                            } else {
                                temp.delete()
                            }
                        }
                        safe.startsWith("drawings/") -> {
                            val name = safe.removePrefix("drawings/")
                            if (DRAWING_NAME.matches(name)) {
                                streamTo(zip, File(drawingsOut, name), MAX_MEDIA_BYTES)
                            }
                        }
                        // manifest.json and anything else: ignored.
                    }
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw InvalidBackupException("That backup is too large to restore.")
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return finishStaging(staging, mediaIndex)
    }

    private fun finishStaging(staging: File, mediaIndex: Map<String, File>): StageDir {
        val notes = readStagedNotes(staging)
            ?: throw InvalidBackupException("That file doesn't look like a N.list backup — nothing was restored.")
        val store = readStagedStore(staging)
        val theme = readStagedTheme(staging)
        val media = mediaIndex
        val drawings = File(staging, "drawings").listFiles()?.associateBy { it.name } ?: emptyMap()
        return StageDir(notes, store, theme, media, drawings)
    }

    private fun readStagedNotes(dir: File): List<Note>? {
        val f = File(dir, "notes.json")
        if (!f.exists()) return null
        return runCatching { json.decodeFromString<List<Note>>(f.readText()) }.getOrNull()
    }

    private fun readStagedStore(dir: File): MagicStore? {
        val f = File(dir, "magic_store.json")
        if (!f.exists()) return null
        return runCatching { json.decodeFromString<MagicStore>(f.readText()) }.getOrNull()
    }

    private fun readStagedTheme(dir: File): ThemeMode? {
        val f = File(dir, "theme_mode.txt")
        if (f.exists()) return runCatching { ThemeMode.valueOf(f.readText().trim()) }.getOrNull()
        val legacy = File(dir, "theme.json")
        if (!legacy.exists()) return null
        return runCatching {
            val map = json.decodeFromString<Map<String, String>>(legacy.readText())
            map["mode"]?.let { ThemeMode.valueOf(it) }
        }.getOrNull()
    }

    // ---- Apply -------------------------------------------------------

    /**
     * Replaces the live data with [staged]. The current state is snapshotted
     * first; drawings and media are written before the JSON that references
     * them.
     */
    private suspend fun applyStaged(staged: StageDir): BackupSummary {
        val snapshotName = snapshotCurrentState()

        // 1. Drawings.
        drawingsDir.mkdirs()
        for ((name, file) in staged.drawings) {
            if (!DRAWING_NAME.matches(name)) continue
            runCatching { file.copyTo(File(drawingsDir, name), overwrite = true) }
            DrawingImages.forget(name)
        }

        // 2. Media, and the store's paths pointed at this install.
        magicRepo.mediaDir.mkdirs()
        val remappedByOriginalName = mutableMapOf<String, String>()
        for ((original, stagedFile) in staged.media) {
            val dest = File(magicRepo.mediaDir, stagedFile.name)
            runCatching { stagedFile.copyTo(dest, overwrite = true) }
            remappedByOriginalName[original] = dest.absolutePath
        }

        val hadWidget = staged.store?.homeWidgetProvider != null && (staged.store?.homeWidgetId ?: -1) >= 0
        val restoredStore = (staged.store ?: MagicStore()).let { s ->
            fun remap(path: String?): String? = path?.let { p ->
                remappedByOriginalName[File(p).name] ?: p
            }
            s.copy(
                lockBackgroundPath = remap(s.lockBackgroundPath),
                homeWallpaperPath = remap(s.homeWallpaperPath),
                notesIconPath = remap(s.notesIconPath),
                appIconOverrides = s.appIconOverrides.mapValues { (_, p) -> remap(p) ?: p },
                // A widget's binding is tied to the AppWidgetHost of the
                // install that picked it — it cannot be carried over to a
                // different install (or even survive a fresh reinstall of
                // this same app), so this always comes back unset rather
                // than pointing at an ID that no longer means anything.
                homeWidgetProvider = null,
                homeWidgetId = -1
            )
        }

        // 3. JSON last: notes, then magic store, then theme.
        val notesBytes = json.encodeToString(staged.notes).toByteArray()
        if (!SafeFile.writeAtomically(File(filesDir, "notes.json"), notesBytes)) {
            throw InvalidBackupException("Couldn't write the restored notes to storage.")
        }
        if (!SafeFile.writeTextAtomically(File(filesDir, "magic_store.json"), json.encodeToString(restoredStore))) {
            throw InvalidBackupException("Couldn't write the restored settings to storage.")
        }
        staged.theme?.let { runCatching { themeRepo.save(it) } }

        // The repository's in-memory list is authoritative, so it has to be
        // re-read from the file that was just written.
        notesRepo.reload()

        return BackupSummary(
            noteCount = staged.notes.size,
            effectCount = restoredStore.effects.size,
            widgetNeedsRepick = hadWidget,
            previousStateSnapshot = snapshotName
        )
    }

    /**
     * Copies the current notes/settings/media/drawings into a timestamped
     * snapshot directory. Keeps the newest [MAX_SNAPSHOTS]. Returns its name,
     * or null when there was nothing worth keeping.
     */
    private fun snapshotCurrentState(): String? {
        val notesFile = File(filesDir, "notes.json")
        val storeFile = File(filesDir, "magic_store.json")
        val themeFile = File(filesDir, "theme_mode.txt")
        val hasData = (notesFile.exists() && notesFile.length() > 2) ||
            (storeFile.exists() && storeFile.length() > 2) ||
            (drawingsDir.exists() && (drawingsDir.list()?.isNotEmpty() == true))
        if (!hasData) return null

        val name = "restore_${System.currentTimeMillis()}"
        val dir = File(snapshotsDir, name).apply { mkdirs() }
        runCatching { if (notesFile.exists()) notesFile.copyTo(File(dir, "notes.json"), overwrite = true) }
        runCatching { if (storeFile.exists()) storeFile.copyTo(File(dir, "magic_store.json"), overwrite = true) }
        runCatching { if (themeFile.exists()) themeFile.copyTo(File(dir, "theme_mode.txt"), overwrite = true) }
        copyDir(magicRepo.mediaDir, File(dir, "media"))
        copyDir(drawingsDir, File(dir, "drawings"))
        pruneSnapshots()
        return name
    }

    private fun latestSnapshot(): File? =
        snapshotsDir.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }?.takeIf {
            File(it, "notes.json").exists()
        }

    private fun pruneSnapshots() {
        val all = snapshotsDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: return
        all.drop(MAX_SNAPSHOTS).forEach { runCatching { it.deleteRecursively() } }
    }

    // ---- Small helpers ----------------------------------------------

    private fun newWorkDir(prefix: String): File =
        File(filesDir, "${prefix}_${System.currentTimeMillis()}").apply { mkdirs() }

    private fun copyDir(from: File, to: File): Map<String, File> {
        if (!from.exists()) return emptyMap()
        to.mkdirs()
        val out = mutableMapOf<String, File>()
        from.listFiles()?.filter { it.isFile }?.forEach { f ->
            val dest = File(to, f.name)
            runCatching { f.copyTo(dest, overwrite = true) }
            out[f.name] = dest
        }
        return out
    }

    /** Streams the current zip entry into [target], aborting past [limit]. */
    private fun streamTo(zip: ZipInputStream, target: File, limit: Long): Long {
        var written = 0L
        target.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = zip.read(buffer)
                if (read <= 0) break
                written += read
                if (written > limit) throw InvalidBackupException("That backup contains a file that is too large to restore.")
                out.write(buffer, 0, read)
            }
            out.flush()
        }
        return written
    }

    private fun hashNameFor(originalName: String, file: File): String {
        val ext = originalName.substringAfterLast('.', "").takeIf { it.length in 1..5 && it.all { c -> c.isLetterOrDigit() } }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        val hex = digest.joinToString("") { "%02x".format(it) }.take(16)
        return if (ext != null) "$hex.$ext" else hex
    }

    companion object {
        private const val SNAPSHOTS_DIR = "restore_snapshots"
        private const val MAX_SNAPSHOTS = 3
        private const val MAX_JSON_BYTES = 128L * 1024 * 1024
        private const val MAX_MEDIA_BYTES = 64L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
        private val DRAWING_NAME = Regex("^[A-Za-z0-9._-]{1,120}\\.png$")
    }
}

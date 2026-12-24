package com.carettafriends.data

import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/** Platform app-writable directory (Android filesDir / iOS Documents). */
expect fun appDirPath(): String

/**
 * Client-generated stable UUID for every user-created row.
 * A stable PK created offline never needs a server round-trip — the #1 prerequisite for
 * FK-safe offline sync and collision-free upserts (replaces the old resets-to-1000 counter).
 */
expect fun newUuid(): String

/** A write in progress. Complete but not yet in place only if the process died between two renames. */
private const val TEMP = ".tmp"

/** The copy the last successful save replaced. */
private const val PREVIOUS = ".previous"

/** A copy that could not be read, kept for recovery by hand: ".unreadable-1", "-2"… */
private const val UNREADABLE = ".unreadable-"

/** The app's own files, in the platform's private directory. */
object LocalStore : FileStore(FileSystem.SYSTEM, { appDirPath().toPath() })

/**
 * Offline-first key→text files in one directory (the app state as JSON, the session).
 *
 * A write never touches the file it replaces until the new content is complete on disk: a phone
 * that dies or runs out of space in the middle of a save keeps the last good copy.
 */
open class FileStore(private val fs: FileSystem, private val root: () -> Path) {

    fun readText(name: String): String? = try {
        val p = root() / name
        if (fs.exists(p)) fs.read(p) { readUtf8() } else null
    } catch (e: Throwable) {
        null
    }

    /**
     * Replace [name] with [text]: temp file first, then an atomic move. False if it couldn't be
     * stored, in which case the old content is still there. [keepPrevious] also keeps the replaced
     * copy for [readLatest] to fall back on.
     */
    fun writeText(name: String, text: String, keepPrevious: Boolean = false): Boolean {
        var temp: Path? = null
        return try {
            val target = root() / name
            temp = root() / (name + TEMP)
            fs.delete(temp, mustExist = false)
            fs.openReadWrite(temp).use { file ->
                file.sink().buffer().use { it.writeUtf8(text) }
                // Out of the OS cache before the rename, or a dead battery could leave the new name
                // pointing at nothing. Android syncs here; iOS only hands the bytes to the system.
                file.flush()
            }
            if (keepPrevious && fs.exists(target)) {
                val previous = root() / (name + PREVIOUS)
                fs.atomicMove(target, previous)
                try {
                    fs.atomicMove(temp, target)
                } catch (e: Throwable) {
                    fs.atomicMove(previous, target)
                    throw e
                }
            } else {
                fs.atomicMove(temp, target)
            }
            true
        } catch (e: Throwable) {
            temp?.let { runCatching { fs.delete(it, mustExist = false) } }
            false
        }
    }

    /**
     * The newest copy of [name] that [decode] accepts, or null if there is none.
     *
     * Null alone doesn't mean "first launch": a copy that exists but can't be decoded is moved
     * aside first, so whatever the caller writes next can't destroy it.
     */
    fun <T : Any> readLatest(name: String, decode: (String) -> T): T? = try {
        val target = root() / name
        val temp = root() / (name + TEMP)
        listOf(target, temp, root() / (name + PREVIOUS)).firstNotNullOfOrNull { copy ->
            if (!fs.exists(copy)) return@firstNotNullOfOrNull null
            val value = runCatching { decode(fs.read(copy) { readUtf8() }) }.getOrNull()
            when {
                // The save finished but its last rename didn't: finish it, the next save reuses the name.
                value != null && copy == temp -> runCatching { fs.atomicMove(temp, target) }
                // An unreadable temp file is a save that was never acknowledged; nothing to keep.
                value == null && copy != temp -> runCatching { fs.atomicMove(copy, freeUnreadableName(name)) }
            }
            value
        }
    } catch (e: Throwable) {
        null
    }

    private fun freeUnreadableName(name: String): Path {
        var n = 1
        while (fs.exists(root() / "$name$UNREADABLE$n")) n++
        return root() / "$name$UNREADABLE$n"
    }

    /** Remove a stored file and every copy kept beside it (temp, previous, unreadable). Used by
     *  account deletion, which must leave nothing behind on device. */
    fun delete(name: String) {
        try {
            fs.list(root()).filter { it.name == name || it.name.startsWith("$name.") }
                .forEach { runCatching { fs.delete(it) } }
        } catch (e: Throwable) {
            // best-effort; ignore delete failures
        }
    }

    /** Erase every photo this device holds: the download cache and our own captures. Their EXIF
     *  carries protected-nest coordinates, so "delete my account" has to take them with it. */
    fun deletePhotos() {
        try {
            val dir = root()
            val cache = dir / "photos"
            if (fs.exists(cache)) fs.deleteRecursively(cache)
            fs.list(dir).filter { it.name.startsWith("nest_") }.forEach { runCatching { fs.delete(it) } }
        } catch (e: Throwable) {
            // best-effort; ignore
        }
    }

    /**
     * Copy a picked photo in here, where it stays until the app deletes it. Returns the path of a
     * complete copy, or null, in which case nothing is left behind.
     */
    fun importPhoto(from: String): String? {
        val dest = root() / "nest_${newUuid()}.jpg"
        return try {
            fs.copy(from.toPath(), dest)
            check(fs.metadata(dest).size == fs.metadata(from.toPath()).size) { "incomplete copy" }
            dest.toString()
        } catch (e: Throwable) {
            runCatching { fs.delete(dest, mustExist = false) }
            null
        }
    }

    /**
     * Where the photo recorded at [stored] is now, or null if this phone doesn't have it. Records
     * hold absolute paths, and iOS moves the app's directory with every update: the file is still
     * here, under the same name.
     */
    fun locatePhoto(stored: String): String? {
        if (existsAbs(stored)) return stored
        return runCatching { (root() / stored.toPath().name).toString() }.getOrNull()?.takeIf { existsAbs(it) }
    }

    /** Does a file exist at this ABSOLUTE path? */
    fun existsAbs(absPath: String): Boolean = try {
        fs.exists(absPath.toPath())
    } catch (e: Throwable) {
        false
    }

    /** Write bytes to an ABSOLUTE path, creating parent directories. False if it couldn't be written. */
    fun writeBytesAbs(absPath: String, bytes: ByteArray): Boolean = try {
        val p = absPath.toPath()
        p.parent?.let { fs.createDirectories(it) }
        fs.write(p) { write(bytes) }
        true
    } catch (e: Throwable) {
        false
    }

    /** Read raw bytes at an ABSOLUTE path (e.g. a camera photo file). Null if missing/unreadable. */
    fun readBytesAbs(absPath: String): ByteArray? = try {
        val p = absPath.toPath()
        if (fs.exists(p)) fs.read(p) { readByteArray() } else null
    } catch (e: Throwable) {
        null
    }
}

/**
 * Content identity of an image file — `"md5:<hex>"`, or null if it can't be read.
 *
 * Used to notice that the volunteer just picked the SAME photo again (which otherwise silently
 * created a second nest). Valid only for files copied byte-for-byte from the original: the gallery
 * pickers do that, while the iOS camera re-encodes with a burned-in overlay and passes the source
 * asset's id instead.
 */
fun photoFingerprint(absPath: String): String? =
    LocalStore.readBytesAbs(absPath)?.let { "md5:" + it.toByteString().md5().hex() }

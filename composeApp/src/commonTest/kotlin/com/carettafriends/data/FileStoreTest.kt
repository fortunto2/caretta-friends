package com.carettafriends.data

import okio.FileHandle
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What is on disk when a save goes wrong. Every nest a volunteer recorded without signal exists
 * only in this file, so no failure may cost more than the save that failed.
 */
class FileStoreTest {
    private val disk = FileSystem.SYSTEM
    private val dir: Path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "caretta-${newUuid()}"

    @BeforeTest
    fun create() = disk.createDirectories(dir)

    @AfterTest
    fun remove() = disk.deleteRecursively(dir)

    private fun names(): List<String> = disk.list(dir).map { it.name }.sorted()

    /** Reads only what our own writes produce, the way a JSON decoder rejects half a document. */
    private fun decode(text: String): String {
        require(text.startsWith("<") && text.endsWith(">")) { "damaged" }
        return text
    }

    @Test
    fun a_save_that_runs_out_of_space_keeps_the_last_good_copy() {
        val fs = FaultyFileSystem(disk)
        val store = FileStore(fs) { dir }
        store.writeText("state", "<20 nests>", keepPrevious = true)

        fs.full = true
        assertFalse(store.writeText("state", "<21 nests>", keepPrevious = true))
        assertEquals("<20 nests>", store.readText("state"))

        fs.full = false
        assertTrue(store.writeText("state", "<21 nests>", keepPrevious = true))
        assertEquals("<21 nests>", store.readText("state"))
    }

    /** Wherever between the renames the phone dies, the next launch finds a whole copy. */
    @Test
    fun dying_between_the_renames_loses_nothing_that_was_acknowledged() {
        for (renamesBeforeDeath in 0..1) {
            val name = "state$renamesBeforeDeath"
            FileStore(disk) { dir }.writeText(name, "<20 nests>", keepPrevious = true)
            val dying = FaultyFileSystem(disk).apply { renamesLeft = renamesBeforeDeath }
            assertFalse(FileStore(dying) { dir }.writeText(name, "<21 nests>", keepPrevious = true))

            val nextLaunch = FileStore(disk) { dir }
            val found = nextLaunch.readLatest(name, ::decode)
            assertTrue(found == "<20 nests>" || found == "<21 nests>", "found $found")
            // The save that follows works from there and still keeps what it replaced.
            assertTrue(nextLaunch.writeText(name, "<22 nests>", keepPrevious = true))
            assertEquals("<22 nests>", nextLaunch.readLatest(name, ::decode))
        }
    }

    @Test
    fun a_damaged_file_is_set_aside_and_the_previous_copy_used() {
        val store = FileStore(disk) { dir }
        store.writeText("state", "<20 nests>", keepPrevious = true)
        store.writeText("state", "<21 nests>", keepPrevious = true)
        disk.write(dir / "state") { writeUtf8("<21 ne") }

        assertEquals("<20 nests>", store.readLatest("state", ::decode))
        assertEquals("<21 ne", store.readText("state.unreadable-1"))
    }

    @Test
    fun a_damaged_file_without_a_previous_copy_survives_the_saves_that_follow() {
        val store = FileStore(disk) { dir }
        disk.write(dir / "state") { writeUtf8("<20 ne") }
        assertNull(store.readLatest("state", ::decode))

        repeat(3) { store.writeText("state", "<seed>", keepPrevious = true) }
        assertEquals("<20 ne", store.readText("state.unreadable-1"))
    }

    /** The picker's file goes away by itself, so ours has to be a whole one of its own. */
    @Test
    fun a_picked_photo_is_copied_in_whole_or_not_at_all() {
        val fs = FaultyFileSystem(disk)
        val store = FileStore(fs) { dir / "app" }
        disk.createDirectories(dir / "app")
        val picked = dir / "picked.jpg"
        disk.write(picked) { writeUtf8("a picture") }

        fs.full = true
        assertNull(store.importPhoto(picked.toString()))
        assertEquals(emptyList(), disk.list(dir / "app"), "half a photo was left behind")

        fs.full = false
        val copy = assertNotNull(store.importPhoto(picked.toString()))
        disk.delete(picked)
        assertEquals("a picture", store.readBytesAbs(copy)?.decodeToString())
        assertEquals(listOf(dir / "app"), listOf(copy.toPath().parent), "kept outside the app's own directory")
        store.deletePhotos()
        assertEquals(emptyList(), disk.list(dir / "app"), "deleting the account leaves the photo")
    }

    @Test
    fun a_first_launch_finds_nothing_and_leaves_nothing() {
        assertNull(FileStore(disk) { dir }.readLatest("state", ::decode))
        assertEquals(emptyList(), names())
    }

    @Test
    fun deleting_takes_every_copy_and_no_other_file() {
        val store = FileStore(disk) { dir }
        disk.write(dir / "state") { writeUtf8("damaged") }
        store.readLatest("state", ::decode)
        repeat(2) { store.writeText("state", "<20 nests>", keepPrevious = true) }
        disk.write(dir / "state.tmp") { writeUtf8("<21 ne") }
        store.writeText("other", "x")

        store.delete("state")
        assertEquals(listOf("other"), names())
    }
}

/** A disk that can be full, or die after a given number of renames. */
internal class FaultyFileSystem(delegate: FileSystem) : ForwardingFileSystem(delegate) {
    var full = false
    var renamesLeft = Int.MAX_VALUE
    var afterRename: (Path) -> Unit = {}
    private var dead = false

    private fun checkAlive() {
        if (dead) throw IOException("the process is gone")
    }

    // Like the real thing: opening for writing empties the file, then the write fails.
    override fun sink(file: Path, mustCreate: Boolean): Sink {
        checkAlive()
        val sink = super.sink(file, mustCreate)
        if (!full) return sink
        sink.close()
        throw IOException("no space left on device")
    }

    override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle {
        checkAlive()
        val handle = super.openReadWrite(file, mustCreate, mustExist)
        if (!full) return handle
        handle.close()
        throw IOException("no space left on device")
    }

    override fun atomicMove(source: Path, target: Path) {
        if (renamesLeft-- <= 0) dead = true
        checkAlive()
        super.atomicMove(source, target)
        afterRename(target)
    }

    override fun delete(path: Path, mustExist: Boolean) {
        checkAlive()
        super.delete(path, mustExist)
    }
}

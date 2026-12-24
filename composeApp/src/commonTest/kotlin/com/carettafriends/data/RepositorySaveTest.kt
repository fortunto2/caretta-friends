package com.carettafriends.data

import com.carettafriends.content.appStrings
import com.carettafriends.domain.MarkerType
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.ViolationKind
import com.carettafriends.domain.Visibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Saved" has to mean on disk: the volunteer closes the app and walks on the moment they see it. */
class RepositorySaveTest {
    private val phone = TestPhone()

    @AfterTest
    fun discard() = phone.discard()

    @Test
    fun a_record_is_on_disk_by_the_time_the_form_may_close() = runBlocking<Unit> {
        phone.install(installedState(listOf(crawl("old", "GZP-7"))))
        val repo = phone.launch()
        assertNotNull(repo.state.value.nest("old"), "an existing install keeps its records")

        repeat(20) { n ->
            repo.toggleWatch("w$n")     // keeps the background saver busy alongside
            val id = assertNotNull(repo.recordCrawl())
            assertNotNull(phone.stateOnDisk()?.nest(id), "capture $n was acknowledged but not on disk")
        }
        // Numbered on from the highest code in use, each once.
        assertEquals((7..27).map { "GZP-$it" }, repo.state.value.nests.map { it.code })
    }

    @Test
    fun a_full_phone_refuses_the_save_and_keeps_everything_else() = runBlocking<Unit> {
        phone.install(installedState(listOf(crawl("old", "GZP-7"))))
        val repo = phone.launch()
        phone.disk.full = true

        assertNull(repo.recordCrawl())
        assertNull(repo.addSimpleMarker(MarkerType.TRASH, TEST_POINT, ""))
        assertNull(repo.addViolation(TEST_POINT, ViolationKind.TENT, "", Visibility.PRIVATE, anonymous = true))
        assertNull(repo.saveUpdate("old", UpdateKind.OBSERVATION, "seen"))

        // Nothing half-exists: a second tap on Save must not end up as two records.
        assertEquals(listOf("old"), repo.state.value.nests.map { it.id })
        assertTrue(repo.state.value.nest("old")!!.updates.isEmpty())
        assertTrue(repo.state.value.markers.isEmpty())
        assertFalse(phone.cloud.pushedNests.isCompleted, "a refused record was uploaded")
        assertNotNull(phone.stateOnDisk()?.nest("old"), "the failed save damaged the stored state")

        phone.disk.full = false
        val id = assertNotNull(repo.recordCrawl())
        assertNotNull(phone.stateOnDisk()?.nest(id))
        assertNotNull(repo.saveUpdate("old", UpdateKind.OBSERVATION, "seen"))
        assertEquals("seen", phone.stateOnDisk()?.nest("old")?.updates?.single()?.body)
        assertNull(repo.saveUpdate("gone", UpdateKind.OBSERVATION, "seen"), "no such nest to add to")
    }

    /** With no previous copy it falls back to the seed instead; [FileStoreTest] covers that, because
     *  a seeded start asks OpenStreetMap for beaches and a test must not. */
    @Test
    fun an_unreadable_state_is_kept_and_the_previous_one_opened() = runBlocking<Unit> {
        val previous = testJson.encodeToString(
            com.carettafriends.domain.AppState.serializer(),
            installedState(listOf(crawl("old", "GZP-7"))),
        )
        val damaged = previous.dropLast(40)
        FileSystem.SYSTEM.write(phone.dir / INSTALLED_STATE_FILE) { writeUtf8(damaged) }
        FileSystem.SYSTEM.write(phone.dir / "$INSTALLED_STATE_FILE.previous") { writeUtf8(previous) }

        val repo = phone.launch()
        assertNotNull(repo.state.value.nest("old"), "the previous copy was not used")
        repo.setDisplayName("Somebody")
        eventually("the new state is saved") { phone.stateOnDisk()?.profile?.displayName == "Somebody" }
        assertTrue(damaged in phone.files().values, "the unreadable copy was overwritten")
    }

    @Test
    fun deleting_the_account_leaves_no_coordinates_on_the_phone() = runBlocking<Unit> {
        phone.install(installedState(listOf(crawl("old", "GZP-7"))))
        FileSystem.SYSTEM.write(phone.dir / "$INSTALLED_STATE_FILE.unreadable-1") { writeUtf8("${TEST_POINT.lat}") }
        val repo = phone.launch()
        assertNotNull(repo.recordCrawl())
        assertTrue(phone.files().size > 2, "expected a previous copy beside the state")

        val done = CompletableDeferred<String?>()
        repo.deleteAccount { done.complete(it) }
        assertNull(done.await())
        eventually("the first-run state is saved") { phone.stateOnDisk() != null }
        repo.setDisplayName("Somebody")
        eventually("the next save lands") { phone.stateOnDisk()?.profile?.displayName == "Somebody" }

        val leaks = phone.files().filterValues { TEST_POINT.lat.toString() in it }.keys
        assertEquals(emptySet(), leaks)
    }

    @Test
    fun the_failure_message_exists_in_every_language() {
        assertEquals(3, listOf("en", "ru", "tr").map { appStrings(it).saveFailed }.toSet().size)
    }
}

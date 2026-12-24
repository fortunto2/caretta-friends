package com.carettafriends.data

import com.carettafriends.content.appStrings
import com.carettafriends.domain.Excavation
import com.carettafriends.domain.LocationSource
import com.carettafriends.domain.MarkerType
import com.carettafriends.domain.NestConfidence
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.ViolationKind
import com.carettafriends.domain.Visibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.minus
import okio.FileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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

        // Nothing half-exists: a second tap on Save must not end up as two records.
        assertEquals(listOf("old"), repo.state.value.nests.map { it.id })
        assertTrue(repo.state.value.nest("old")!!.updates.isEmpty())
        assertTrue(repo.state.value.markers.isEmpty())
        assertNotNull(phone.stateOnDisk()?.nest("old"), "the failed save damaged the stored state")

        phone.disk.full = false
        val id = assertNotNull(repo.recordCrawl())
        assertNotNull(phone.stateOnDisk()?.nest(id))
        assertEquals(id, phone.cloud.pushedNests.await().id, "a refused record was uploaded")
    }

    /** A walk can't be repeated: it counts as saved, and as shared, only once it is on disk. */
    @Test
    fun a_patrol_on_a_full_phone_is_refused_and_can_be_saved_again() = runBlocking<Unit> {
        phone.install(installedState())
        val repo = phone.launch()
        phone.disk.full = true
        assertNull(repo.addPatrol("osm-1", 1500, listOf(TEST_POINT), 600))
        assertTrue(repo.state.value.patrols.isEmpty(), "a walk that isn't on disk was shown as saved")
        assertEquals(0, repo.state.value.profile.patrols)

        phone.disk.full = false
        val id = assertNotNull(repo.addPatrol("osm-1", 1500, listOf(TEST_POINT), 600))
        assertEquals(listOf(TEST_POINT), phone.stateOnDisk()?.patrols?.single { it.id == id }?.track)

        phone.disk.full = true
        assertEquals(SaveOutcome.NOT_WRITTEN, repo.publishPatrol(id))
        assertEquals(false, repo.state.value.patrols.single().published)
        phone.disk.full = false
        assertEquals(SaveOutcome.SAVED, repo.publishPatrol(id))
        assertEquals(true, phone.stateOnDisk()?.patrols?.single()?.published)
    }

    /** The record lands, then sync changes something and the last free space goes, both before the
     *  record is shown. "Not saved" would be false: entered again, it would be there twice. */
    @Test
    fun a_record_that_reached_the_disk_is_never_reported_as_refused() = runBlocking<Unit> {
        phone.install(installedState(listOf(crawl("old", "GZP-7"))))
        val repo = phone.launch()
        phone.disk.afterRename = { target ->
            if (target.name == INSTALLED_STATE_FILE && "GZP-8" in FileSystem.SYSTEM.read(target) { readUtf8() } && !phone.disk.full) {
                phone.disk.full = true
                repo.toggleWatch("meanwhile")
            }
        }
        val id = assertNotNull(repo.recordCrawl(), "the form says it is not saved, but it is on disk")
        assertTrue(phone.disk.full, "nothing happened during the write")
        assertNotNull(repo.state.value.nest(id))
        assertNotNull(phone.stateOnDisk()?.nest(id))
        assertTrue("meanwhile" in repo.state.value.profile.watchedNestIds)

        phone.disk.afterRename = {}
        phone.disk.full = false
        eventually("the change made meanwhile is saved too") { phone.stateOnDisk() == repo.state.value }
    }

    /** The photo didn't say when or where. That is saved as it is, and can be corrected later. */
    @Test
    fun a_find_of_unknown_date_and_place_is_saved_as_such() = runBlocking<Unit> {
        phone.install(installedState())
        val repo = phone.launch()
        val id = assertNotNull(repo.recordCrawl(phone.dir / "nest_1.jpg", foundDate = null))
        val stored = assertNotNull(phone.stateOnDisk()?.nest(id))
        assertEquals(false, stored.foundDateKnown)
        assertEquals(NestConfidence.UNCONFIRMED, stored.confidence)
        assertEquals(LocationSource.NONE, stored.locationSource)

        val yesterday = today().minus(DatePeriod(days = 1))
        assertEquals(SaveOutcome.SAVED, repo.setFoundDate(id, yesterday))
        val corrected = assertNotNull(phone.stateOnDisk()?.nest(id))
        assertEquals(yesterday to true, corrected.foundDate to corrected.foundDateKnown)
    }

    /** The observation, the excavation, the status and the found date, each on a full phone and again
     *  once there is room. */
    @Test
    fun a_full_phone_refuses_every_edit_of_a_nest_and_says_so() = runBlocking<Unit> {
        val before = crawl("old", "GZP-7", ME)
        phone.install(installedState(listOf(before)))
        val repo = phone.launch()
        val yesterday = today().minus(DatePeriod(days = 1))
        val edits = listOf<suspend (String) -> SaveOutcome>(
            { repo.addUpdate(it, UpdateKind.OBSERVATION, "seen") },
            { repo.setFoundDate(it, yesterday) },
            { repo.setStatus(it, NestStatus.LOST) },
            { repo.setExcavation(it, Excavation(shells = 80, unhatched = 5)) },
        )
        phone.disk.full = true
        edits.forEachIndexed { i, edit ->
            assertEquals(SaveOutcome.NOT_WRITTEN, edit("old"), "edit $i")
            assertEquals(before, repo.state.value.nest("old"), "edit $i shows as recorded but isn't stored")
        }
        assertEquals(before, phone.stateOnDisk()?.nest("old"))

        phone.disk.full = false
        edits.forEachIndexed { i, edit ->
            assertEquals(SaveOutcome.SAVED, edit("old"), "edit $i")
            assertEquals(repo.state.value.nest("old"), phone.stateOnDisk()?.nest("old"), "edit $i isn't on disk")
        }
        val stored = assertNotNull(phone.stateOnDisk()?.nest("old"))
        eventually("every edit is uploaded") { phone.cloud.nestPushes.value.lastOrNull()?.updates == stored.updates }
        // Edits made in quick succession may go up together, but never one that was refused.
        phone.cloud.nestPushes.value.forEach {
            assertEquals(stored.updates.take(it.updates.size), it.updates, "a refused edit was uploaded")
        }
        assertEquals(80, stored.excavation?.shells)
        assertEquals(yesterday, stored.foundDate)
        // Once each: the refused attempts left nothing behind.
        assertEquals(
            listOf(UpdateKind.OBSERVATION, UpdateKind.STATUS_CHANGE, UpdateKind.EXCAVATED),
            stored.updates.map { it.kind },
        )

        // A nest retired by sync is not a full phone, and the volunteer is not told it is.
        edits.forEachIndexed { i, edit -> assertEquals(SaveOutcome.NEST_GONE, edit("gone"), "edit $i") }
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
    fun the_failure_messages_exist_in_every_language() {
        val messages = listOf("en", "ru", "tr").map { appStrings(it) }.flatMap { listOf(it.saveFailed, it.saveNestGone) }
        assertEquals(6, messages.toSet().size)
    }
}

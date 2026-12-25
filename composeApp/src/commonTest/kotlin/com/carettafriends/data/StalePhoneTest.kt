package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Excavation
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.NestUpdate
import com.carettafriends.domain.PhotoRef
import com.carettafriends.domain.PhotoSource
import com.carettafriends.domain.TemperatureReading
import com.carettafriends.domain.Unsent
import com.carettafriends.domain.UpdateKind
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.minus
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Two phones, one account: the one that was away must not undo what the other recorded. */
class StalePhoneTest {
    private val phone = TestPhone()
    private val cloud = phone.cloud

    @AfterTest
    fun discard() = phone.discard()

    private val incubating = Nest(
        id = "n", code = "GZP-1", beachId = "osm-1", point = TEST_POINT, foundDate = today().minus(DatePeriod(days = 20)),
        foundByUserId = ME, updatedAtMillis = 100, lastTempDay = Int.MAX_VALUE,
        updates = listOf(NestUpdate("found", UpdateKind.FOUND, createdEpochMillis = 100)),
    )
    private val dug = incubating.copy(
        status = NestStatus.EXCAVATED, excavation = Excavation(shells = 80, unhatched = 5), updatedAtMillis = 200,
        updates = incubating.updates + NestUpdate("dug", UpdateKind.EXCAVATED, createdEpochMillis = 200),
    )

    private fun installed(nest: Nest): AppState =
        installedState(listOf(nest)).let { it.copy(profile = it.profile.copy(userId = ME)) }

    private suspend fun CarettaRepository.settled() = eventually("everything is sent") { state.value.waiting.nests.isEmpty() }

    private fun assertDug(nest: Nest?, vararg notes: String) {
        assertEquals(NestStatus.EXCAVATED, nest?.status)
        assertEquals(80, nest?.excavation?.shells)
        assertEquals(listOf("found", "dug"), nest?.updates?.map { it.id }?.take(2))
        assertEquals(notes.toList(), nest?.updates?.drop(2)?.map { it.body })
    }

    @Test
    fun a_note_from_a_phone_that_missed_the_excavation_joins_it() = runBlocking<Unit> {
        phone.install(installed(incubating).copy(unsent = Unsent()))
        cloud.put(dug)
        val repo = phone.launch()
        repo.addUpdate("n", UpdateKind.OBSERVATION, "late note")
        repo.settled()
        assertDug(cloud.nests.value["n"]?.nest, "late note")
        assertDug(repo.state.value.nest("n"), "late note")
        eventually("it is on disk") { phone.stateOnDisk() == repo.state.value }
    }

    /** 1.0.7 moved the change clock whenever it fetched the weather, so its old copy may look newer. */
    @Test
    fun an_old_copy_from_a_store_version_does_not_replace_the_newer_one() = runBlocking<Unit> {
        phone.install(installed(incubating.copy(updatedAtMillis = 300)))
        cloud.put(dug)
        val repo = phone.launch()
        repo.settled()
        assertDug(cloud.nests.value["n"]?.nest)
        assertDug(repo.state.value.nest("n"))
    }

    /** The other phone still has 1.0.7 and writes its old copy over the excavation. */
    @Test
    fun a_record_undone_on_the_server_is_put_back() = runBlocking<Unit> {
        phone.install(installed(dug).copy(unsent = Unsent()))
        cloud.put(incubating.copy(updatedAtMillis = 300))
        val repo = phone.launch()
        cloud.online.complete(Unit)
        eventually("the excavation is back") { cloud.nests.value["n"]?.nest?.excavation != null }
        repo.settled()
        assertDug(cloud.nests.value["n"]?.nest)
        assertDug(repo.state.value.nest("n"))
    }

    /** Without it the merge would take the volunteer's edit for the older one. */
    @Test
    fun an_edit_moves_the_change_clock() = runBlocking<Unit> {
        phone.install(installed(incubating).copy(unsent = Unsent()))
        cloud.put(incubating.copy(foundDate = incubating.foundDate.minus(DatePeriod(days = 1)), updatedAtMillis = 200))
        val repo = phone.launch()
        val corrected = incubating.foundDate.minus(DatePeriod(days = 5))
        repo.setFoundDate("n", corrected)
        repo.settled()
        assertEquals(corrected, cloud.nests.value["n"]?.nest?.foundDate)
        assertEquals(corrected, repo.state.value.nest("n")?.foundDate)
    }

    @Test
    fun a_write_that_comes_in_between_is_merged_not_overwritten() = runBlocking<Unit> {
        phone.install(installed(incubating).copy(unsent = Unsent()))
        cloud.put(incubating)
        // The other phone's excavation arrives after ours has read the nest and before it writes.
        cloud.answer = {
            if (it == "n" && cloud.nests.value["n"]?.nest?.excavation == null) cloud.put(dug)
            PushResult.SENT
        }
        val repo = phone.launch()
        repo.addUpdate("n", UpdateKind.OBSERVATION, "note")
        repo.settled()
        assertDug(cloud.nests.value["n"]?.nest, "note")
        assertDug(repo.state.value.nest("n"), "note")
        assertEquals(1, cloud.nestPushes.value.size)
    }

    @Test
    fun each_side_keeps_its_own_changes() {
        val day = incubating.foundDate
        val earlier = day.minus(DatePeriod(days = 3))
        val local = incubating.copy(updates = incubating.updates + NestUpdate("a", UpdateKind.COMMENT, createdEpochMillis = 150), updatedAtMillis = 400)
        // They corrected the date before we wrote our note: ours is later, but says nothing about the date.
        assertEquals(earlier, mergeNest(incubating, local, incubating.copy(foundDate = earlier, updatedAtMillis = 300)).foundDate)
        assertEquals(earlier, mergeNest(incubating, local.copy(foundDate = earlier), incubating.copy(updatedAtMillis = 500)).foundDate)
        // Put back by an old version: not a correction.
        assertEquals(day, mergeNest(incubating, local, incubating.copy(foundDate = earlier, updatedAtMillis = 50)).foundDate)
        // Whether the date is known goes with the date.
        val undated = incubating.copy(foundDateKnown = false)
        assertEquals(true, mergeNest(undated, undated.copy(foundDateKnown = true, updatedAtMillis = 200), undated).foundDateKnown)
        assertEquals(false, mergeNest(undated, undated.copy(updatedAtMillis = 200), undated).foundDateKnown)

        val lost = incubating.copy(status = NestStatus.LOST)
        assertEquals(NestStatus.INCUBATING, mergeNest(lost, incubating, lost).status, "a verdict can't be taken back")
        assertEquals(NestStatus.LOST, mergeNest(incubating, local, lost).status)

        val shot = PhotoRef("p", PhotoSource.CAMERA, localUri = "/mine.jpg")
        val both = mergeNest(
            incubating,
            local.copy(photos = listOf(shot), temps = listOf(TemperatureReading("d", "t", 30.0)), airTempC = 30.0),
            incubating.copy(photos = listOf(PhotoRef("q", PhotoSource.CAMERA), shot.copy(localUri = null, remotePath = "u/n/p.jpg"))),
        )
        assertEquals(listOf("q", "p"), both.photos.map { it.id })
        assertEquals(shot.copy(remotePath = "u/n/p.jpg"), both.photos.last())
        assertEquals(30.0, both.airTempC)
        assertEquals(listOf("found", "a"), both.updates.map { it.id })
    }

    @Test
    fun an_admins_correction_reaches_a_phone_that_has_nothing_to_send() {
        val state = installed(dug).copy(unsent = Unsent())
        val fixed = dug.copy(status = NestStatus.HATCHED, excavation = null)
        val after = state.withServerNests(listOf(fixed), emptySet())
        assertEquals(NestStatus.HATCHED, after.nest("n")?.status)
        assertNull(after.nest("n")?.excavation)
        assertEquals(emptyMap(), after.waiting.nests)
        assertEquals(emptyList(), state.withServerNests(listOf(fixed), setOf("n")).nests)
    }

    @Test
    fun the_server_is_asked_to_write_only_over_what_was_read() = runBlocking<Unit> {
        var rows = """[{"id":"n"}]"""
        val requests = mutableListOf<HttpRequestData>()
        val api = SupabaseCloud(FakeAuth(), FakeServer { requests += it; 200 to rows })
        val revision = "2026-01-02T03:04:05.123456+00:00"
        assertEquals(PushResult.SENT, api.pushNest(incubating, "c", ME, revision))
        val change = requests.single()
        assertEquals("PATCH", change.method.value)
        assertEquals("eq.$revision", change.url.parameters["updated_at"])
        assertEquals("eq.n", change.url.parameters["id"])
        assertEquals(false, "+" in change.url.encodedQuery, "the server would read a plus as a space")
        assertEquals("return=representation", change.headers["Prefer"])
        rows = "[]"
        assertEquals(PushResult.STALE, api.pushNest(incubating, "c", ME, revision))
        assertEquals(PushResult.STALE, api.pushNest(incubating, "c", ME, null))
        assertEquals("resolution=ignore-duplicates,return=representation", requests.last().headers["Prefer"])

        assertNull(api.pullNest("n"))
        val payload = testJson.encodeToString(Nest.serializer(), incubating.copy(foundByUserId = null))
        rows = """[{"id":"n","owner_id":"$ME","updated_at":"$revision","deleted_at":null,"payload":$payload}]"""
        val there = assertNotNull(api.pullNest("n"))
        assertEquals(ServerNest(incubating, ME, revision), there)
    }
}

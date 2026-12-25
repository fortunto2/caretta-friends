package com.carettafriends.data

import com.carettafriends.content.appStrings
import com.carettafriends.domain.AppState
import com.carettafriends.domain.Excavation
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestUpdate
import com.carettafriends.domain.TemperatureReading
import com.carettafriends.domain.Unsent
import com.carettafriends.domain.UpdateKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The server takes changes to a nest from one account only. The app has to know that before it says "saved". */
class NestOwnershipTest {
    private val phone = TestPhone()

    @AfterTest
    fun discard() = phone.discard()

    @Test
    fun an_edit_the_server_would_refuse_is_not_accepted_here_either() = runBlocking<Unit> {
        val theirs = crawl("theirs", "GZP-7")
        phone.install(installedState(listOf(theirs)))
        val repo = phone.launch()
        listOf<suspend () -> SaveOutcome>(
            { repo.addUpdate("theirs", UpdateKind.OBSERVATION, "seen", photoPath = "/nowhere.jpg") },
            { repo.setFoundDate("theirs", today()) },
            { repo.setExcavation("theirs", Excavation(shells = 80)) },
        ).forEach { edit -> assertEquals(SaveOutcome.NOT_YOURS, edit()) }
        assertEquals(theirs, repo.state.value.nest("theirs"), "it shows as recorded, and nobody else will ever see it")
        assertEquals(emptyMap(), repo.state.value.waiting.nests)

        // Our own is open for edits from the first moment, and stays so once the server has it.
        val mine = assertNotNull(repo.recordCrawl())
        assertEquals(SaveOutcome.SAVED, repo.addUpdate(mine, UpdateKind.OBSERVATION, "one"))
        eventually("it is sent") { repo.state.value.waiting.nests.isEmpty() }
        assertEquals(SaveOutcome.SAVED, repo.addUpdate(mine, UpdateKind.OBSERVATION, "two"))
    }

    @Test
    fun a_nest_takes_edits_from_the_account_that_owns_its_row() {
        val s = installedState().let { it.copy(profile = it.profile.copy(knownUserIds = setOf("earlier"), userId = ME)) }
        assertTrue(s.canEdit(crawl("n", "GZP-1", ME)))
        assertFalse(s.canEdit(crawl("n", "GZP-1", "someone-else")))
        assertFalse(s.canEdit(crawl("n", "GZP-1", "earlier")), "the row still belongs to the earlier account")
        assertFalse(s.canEdit(crawl("n", "GZP-1", null)), "a row without an owner takes edits from nobody")

        // Recorded before the first sign-in, or before the account changed, and never sent.
        val unsent = s.copy(unsent = Unsent(nests = mapOf("n" to null)))
        assertTrue(unsent.canEdit(crawl("n", "GZP-1", null)))
        assertTrue(unsent.canEdit(crawl("n", "GZP-1", "earlier")))
        assertFalse(unsent.canEdit(crawl("n", "GZP-1", "someone-else")))
    }

    /** 1.0.7 after an account change: it went on adding the weather to a nest the server had closed to it. */
    private fun fromTheStore(nest: Nest) = installedState(listOf(nest)).let {
        it.copy(profile = it.profile.copy(userId = ME, knownUserIds = setOf("earlier")))
    }
    private val weather = listOf(TemperatureReading("d", "air_daily", 30.0))

    @Test
    fun a_nest_of_an_earlier_account_does_not_wait_for_ever_because_of_the_weather() = runBlocking<Unit> {
        val there = crawl("old", "GZP-7", "earlier").copy(updatedAtMillis = 100)
        phone.install(fromTheStore(there.copy(temps = weather, lastTempDay = 9, updatedAtMillis = 300)))
        phone.cloud.put(there)
        val repo = phone.launch()
        eventually("nothing waits") { repo.state.value.waiting.nests.isEmpty() }
        phone.cloud.online.complete(Unit)
        eventually("the pull is over") { "osm-1" in phone.cloud.tried.value && repo.state.value.nest("old")?.updatedAtMillis == 100L }
        delay(200)

        val s = repo.state.value
        assertEquals(emptyMap(), s.waiting.nests)
        assertEquals(weather, s.nest("old")?.temps)
        assertFalse(s.canEdit(s.nest("old")!!))
        assertFalse("old" in phone.cloud.tried.value)
        eventually("it is on disk") { phone.stateOnDisk()?.waiting?.nests?.isEmpty() == true }
    }

    /** What a volunteer wrote is kept and still listed, but nobody is told that it is on its way. */
    @Test
    fun a_note_the_server_closed_the_nest_to_is_kept_and_marked_as_refused() = runBlocking<Unit> {
        val there = crawl("old", "GZP-7", "earlier").copy(updatedAtMillis = 100)
        val note = NestUpdate("note", UpdateKind.COMMENT, body = "seen", createdEpochMillis = 200)
        phone.install(fromTheStore(there.copy(updates = listOf(note), temps = weather, updatedAtMillis = 300)))
        phone.cloud.put(there)
        val repo = phone.launch(networkRetryMs = 20)
        eventually("the answer is in") { "old" in repo.state.value.refused }
        delay(200)

        fun check(s: AppState) {
            assertEquals(setOf("old"), s.waiting.nests.keys)
            assertEquals(listOf(note), s.nest("old")?.updates)
            assertFalse(s.canEdit(s.nest("old")!!))
            assertTrue(s.isRefused(s.nest("old")!!))
        }
        check(repo.state.value)
        assertFalse("old" in phone.cloud.tried.value, "it was written over and over")
        eventually("it is on disk") { phone.stateOnDisk()?.waiting?.nests?.get("old") == there }
        check(phone.stateOnDisk()!!)
    }

    @Test
    fun the_weather_queues_only_a_nest_the_server_takes_from_us() {
        val mine = crawl("mine", "GZP-1", ME)
        val s = installedState(listOf(mine, crawl("theirs", "GZP-2"))).let { it.copy(profile = it.profile.copy(userId = ME)) }
        val after = listOf("mine", "theirs").fold(s) { st, id -> st.withNest(id) { it.copy(airTempC = 30.0) } }
        assertEquals(listOf<Double?>(30.0, 30.0), after.nests.map { it.airTempC })
        assertEquals(mapOf<String, Nest?>("mine" to mine), after.waiting.nests)
    }

    @Test
    fun the_reason_is_given_in_every_language() {
        val all = listOf("en", "ru", "tr").map { appStrings(it) }
        assertEquals(9, all.flatMap { listOf(it.nestLocked, it.saveNotYours, it.dupSaveSeparate) }.toSet().size)
        assertTrue(all.all { "%s" in it.nestLocked })
    }
}

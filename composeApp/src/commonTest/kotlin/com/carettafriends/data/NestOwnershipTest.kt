package com.carettafriends.data

import com.carettafriends.content.appStrings
import com.carettafriends.domain.Excavation
import com.carettafriends.domain.Unsent
import com.carettafriends.domain.UpdateKind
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

    @Test
    fun the_reason_is_given_in_every_language() {
        val all = listOf("en", "ru", "tr").map { appStrings(it) }
        assertEquals(9, all.flatMap { listOf(it.nestLocked, it.saveNotYours, it.dupSaveSeparate) }.toSet().size)
        assertTrue(all.all { "%s" in it.nestLocked })
    }
}

package com.carettafriends.ui

import com.carettafriends.content.appStrings
import com.carettafriends.data.SaveOutcome
import com.carettafriends.data.seedCommunity
import com.carettafriends.domain.AppState
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.Nest
import com.carettafriends.domain.Profile
import com.carettafriends.domain.Unsent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A form may close only when its record is on disk, and has to say why when it doesn't. */
class FormSaveTest {
    private val form = FormSave(CoroutineScope(Dispatchers.Unconfined))
    private val s = appStrings("en")
    private var closed = 0

    @Test
    fun a_failed_save_keeps_the_form_open_and_names_the_cause() {
        assertNull(saveFailureText(form.failure, s))

        form.run({ closed++ }) { SaveOutcome.NOT_WRITTEN }
        assertEquals(s.saveFailed, saveFailureText(form.failure, s))

        form.run({ closed++ }) { SaveOutcome.NEST_GONE }
        assertEquals(s.saveNestGone, saveFailureText(form.failure, s))

        form.run({ closed++ }) { SaveOutcome.NOT_YOURS }
        assertEquals(s.saveNotYours, saveFailureText(form.failure, s))

        form.runNew({ closed++ }) { null }
        assertEquals(s.saveFailed, saveFailureText(form.failure, s))
        assertEquals(0, closed)
        assertFalse(form.locked, "the volunteer can't try again")

        form.run({ closed++ }) { SaveOutcome.SAVED }
        assertEquals(1, closed)
        assertNull(form.failure)
    }

    /** The same rule decides on the nest screen and in the "already marked here" question. */
    @Test
    fun a_nest_of_another_account_says_so_before_anybody_types() {
        val state = AppState(
            community = seedCommunity(), beaches = emptyList(), nests = emptyList(), markers = emptyList(),
            patrols = emptyList(), facts = emptyList(), guide = emptyList(), badges = emptyList(),
            profile = Profile(userId = "me"),
        )
        val nest = Nest(
            id = "n", code = "GZP-1", beachId = "b", point = GeoPoint(1.0, 2.0), foundDate = LocalDate(2026, 6, 1),
            foundBy = "Dune Keeper", foundByUserId = "me",
        )
        assertNull(nestLockedText(nest, state, s))
        assertNull(notSharedText(nest, state, s))
        val waits = state.copy(unsent = Unsent(nests = mapOf("n" to nest)))
        assertEquals(s.notSentYet, notSharedText(nest, waits, s))
        assertEquals(s.notAccepted, notSharedText(nest, waits.copy(refused = setOf("n")), s))
        assertEquals(s.notAccepted, notSharedText(nest.copy(foundByUserId = "somebody"), waits, s), "locked, and yet on its way?")

        val reason = nestLockedText(nest.copy(foundByUserId = "somebody"), state, s)
        assertEquals(true, reason?.contains("Dune Keeper"))
    }

    @Test
    fun the_form_waits_for_the_disk_and_ignores_every_other_tap() {
        val disk = CompletableDeferred<String?>()
        val ids = mutableListOf<String>()
        var writes = 0
        val tap = { form.runNew({ ids += it }) { writes++; disk.await() } }
        tap()
        tap()
        assertTrue(form.locked)
        assertEquals(emptyList(), ids)

        disk.complete("nest-1")
        tap()   // the form is still on screen while it slides away
        assertEquals(listOf("nest-1"), ids)
        assertEquals(1, writes)
    }
}

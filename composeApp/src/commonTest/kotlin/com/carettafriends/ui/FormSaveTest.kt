package com.carettafriends.ui

import com.carettafriends.content.appStrings
import com.carettafriends.data.SaveOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

        form.runNew({ closed++ }) { null }
        assertEquals(s.saveFailed, saveFailureText(form.failure, s))
        assertEquals(0, closed)
        assertFalse(form.locked, "the volunteer can't try again")

        form.run({ closed++ }) { SaveOutcome.SAVED }
        assertEquals(1, closed)
        assertNull(form.failure)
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

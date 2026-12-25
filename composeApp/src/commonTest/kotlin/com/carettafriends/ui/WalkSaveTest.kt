package com.carettafriends.ui

import com.carettafriends.data.SaveOutcome
import com.carettafriends.domain.GeoPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class WalkSaveTest {
    private val walk = FinishedWalk("b", 500, listOf(GeoPoint(1.0, 2.0), GeoPoint(1.0, 2.1)), 60)
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @Test
    fun a_walk_the_phone_could_not_store_is_kept_and_can_be_saved_again() {
        var room = false
        val walks = WalkSave(scope, { if (room) "p" else null }, { SaveOutcome.SAVED })
        walks.save(walk)
        assertSame(walk, walks.unsaved)
        assertNull(walks.savedId)
        val again = assertNotNull(walks.again, "nobody is told")

        room = true
        again()
        assertNull(walks.unsaved)
        assertEquals("p", walks.savedId)
    }

    @Test
    fun a_second_tap_does_not_record_it_twice() {
        val disk = CompletableDeferred<String?>()
        var written = 0
        val walks = WalkSave(scope, { written++; disk.await() }, { SaveOutcome.SAVED })
        walks.save(walk)
        walks.retry()
        disk.complete("p")
        walks.retry()
        assertEquals(1, written)
    }
}

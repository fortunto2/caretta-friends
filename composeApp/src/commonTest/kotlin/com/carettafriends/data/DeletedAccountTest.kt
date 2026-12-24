package com.carettafriends.data

import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.NestUpdate
import com.carettafriends.domain.UpdateKind
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** A volunteer deleted the account. Phones that synced the nests before still hold the name. */
class DeletedAccountTest {
    private val json = Json { encodeDefaults = true }
    private val named = Nest(
        id = "n", code = "T-1", beachId = "b", point = GeoPoint(1.0, 2.0), foundDate = LocalDate(2026, 1, 2),
        foundBy = "Test Finder", foundByUserId = "uid-gone", updatedAtMillis = 5,
        updates = listOf(NestUpdate("u1", UpdateKind.FOUND, author = "Test Finder", authorUserId = "uid-gone", createdEpochMillis = 1)),
    )
    private val anonymous = named.copy(
        foundBy = "anonymous", foundByUserId = null,
        updates = named.updates.map { it.copy(author = "anonymous", authorUserId = null) },
    )

    private fun row(owner: String?, nest: Nest) = NestRow(
        id = nest.id, code = nest.code, beachId = nest.beachId, ownerId = owner, lat = 1.0, lng = 2.0, species = "",
        isNest = true, confidence = "", status = "", foundDate = "", createdBy = nest.foundBy,
        payload = json.encodeToJsonElement(Nest.serializer(), nest),
    )

    @Test
    fun the_owner_on_the_server_decides_whose_nest_it_is() {
        assertNull(row(owner = null, named).nest()?.foundByUserId)
        assertEquals("uid-now", row(owner = "uid-now", named).nest()?.foundByUserId)
    }

    @Test
    fun what_the_server_took_off_is_not_filled_back_in() {
        val merged = mergeNest(named, anonymous)
        assertFalse("Test Finder" in merged.toString() || "uid-gone" in merged.toString(), "$merged")
    }

    @Test
    fun not_even_when_this_phone_has_the_later_edit() {
        val note = NestUpdate("u2", UpdateKind.COMMENT, author = "Somebody", authorUserId = "uid-b", createdEpochMillis = 2)
        val edited = named.copy(updatedAtMillis = 9, status = NestStatus.HATCHING, updates = named.updates + note)
        val merged = mergeNest(edited, anonymous)
        assertFalse("Test Finder" in merged.toString() || "uid-gone" in merged.toString(), "$merged")
        // The edit itself, and who made it, stay.
        assertEquals(NestStatus.HATCHING, merged.status)
        assertEquals(note, merged.updates.last())
    }
}

package com.carettafriends.data

import com.carettafriends.content.appStrings
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.LocationSource
import com.carettafriends.domain.Nest
import com.carettafriends.domain.PhotoRef
import com.carettafriends.domain.PhotoSource
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two volunteers without signal record the same nest, or two nests under one code. */
class LookAlikesTest {
    private val day = LocalDate(2026, 6, 1)
    private val mine = Nest(id = "a", code = "GZP-31", beachId = "b", point = TEST_POINT, foundDate = day, foundByUserId = ME)

    /** About [m] metres north. */
    private fun GeoPoint.north(m: Double) = copy(lat = lat + m / 111_195.0)

    private fun seen(other: Nest, nest: Nest = mine): String? =
        installedState(listOf(nest, other)).lookAlikes(nest).singleOrNull()?.let {
            listOfNotNull("nest".takeIf { _ -> it.sameNest }, "code".takeIf { _ -> it.sameCode }).joinToString("+")
        }

    @Test
    fun both_records_of_one_nest_are_flagged_after_the_sync_and_kept() {
        val theirs = mine.copy(id = "b", foundByUserId = "somebody", point = TEST_POINT.north(5.0))
        val synced = installedState(listOf(mine)).withServerNests(listOf(theirs), emptySet())
        assertEquals(listOf("a" to "GZP-31", "b" to "GZP-31"), synced.nests.map { it.id to it.code })
        synced.nests.forEach { n ->
            val hit = synced.lookAlikes(n).single()
            assertTrue(hit.sameNest && hit.sameCode)
            assertEquals(5.0, hit.distanceM, 0.1)
        }
    }

    @Test
    fun only_records_that_can_be_confused_are_flagged() {
        val other = mine.copy(id = "b", code = "GZP-32")
        assertEquals("nest", seen(other))
        assertEquals(null, seen(other.copy(point = TEST_POINT.north(12.0))), "a neighbour")
        assertEquals("code", seen(other.copy(code = "GZP-31", point = TEST_POINT.north(900.0))))
        assertEquals(null, seen(other.copy(foundDate = day.plus(DatePeriod(days = 90)))), "another season's nest")
        assertEquals(null, seen(other.copy(locationSource = LocationSource.NONE)), "a pin put on the middle of the beach")
        assertEquals(null, seen(other.copy(isNest = false)), "a crawl beside a nest")

        val crawl = mine.copy(isNest = false, incubationDaysEst = 0)
        assertEquals("nest", seen(crawl.copy(id = "b", code = "GZP-32", foundDate = day.plus(DatePeriod(days = 1))), crawl))
        assertEquals(null, seen(crawl.copy(id = "b", code = "GZP-32", foundDate = day.plus(DatePeriod(days = 20))), crawl))

        // One photo, sent by two people from two places.
        fun Nest.with(hash: String?) = copy(photos = listOf(PhotoRef("p$id", PhotoSource.GALLERY, hash = hash)))
        val far = other.copy(point = TEST_POINT.north(900.0))
        assertEquals("nest", seen(far.with("h"), mine.with("h")))
        assertEquals(null, seen(far.with(null), mine.with(null)))
    }

    @Test
    fun the_notices_exist_in_every_language() {
        val all = listOf("en", "ru", "tr").map { appStrings(it) }.flatMap { listOf(it.maybeSameNest, it.sameCodeElsewhere) }
        assertEquals(6, all.toSet().size)
        assertTrue(all.all { "%s" in it })
    }
}

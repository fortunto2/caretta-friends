package com.carettafriends.data

import com.carettafriends.domain.MarkerType
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.SimpleMarker
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.minus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What each filter chip leaves on the map. */
class MapPinsTest {
    private val now = 1_000L * 24 * 3600 * 1000
    private val lastWeek = today().minus(DatePeriod(days = 7))
    private val state = installedState(
        listOf(
            crawl("fresh", "GZP-1").copy(status = NestStatus.INCUBATING, isNest = true),
            crawl("hatching", "GZP-2").copy(status = NestStatus.HATCHING, isNest = true, foundDate = lastWeek),
            crawl("dug", "GZP-3").copy(status = NestStatus.EXCAVATED, isNest = true, foundDate = lastWeek),
        ),
    ).copy(
        markers = listOf(
            SimpleMarker("litter", MarkerType.TRASH, TEST_POINT),
            SimpleMarker("rock", MarkerType.LANDMARK, TEST_POINT),
            SimpleMarker("tent", MarkerType.VIOLATION, TEST_POINT, createdEpochMillis = now - 1),
            SimpleMarker("old-tent", MarkerType.VIOLATION, TEST_POINT, createdEpochMillis = 1),
        ),
    )

    private fun ids(filter: String, upToDay: Int? = null) = state.mapPins(filter, upToDay, now).map { it.id }

    @Test
    fun every_filter_shows_its_own_records() {
        assertEquals(listOf("hatching"), ids("hatching"))
        assertEquals(listOf("litter"), ids("trash"))
        assertEquals(listOf("tent"), ids("violations"))
        assertEquals(listOf("fresh", "hatching", "dug"), ids("nests"))
        assertEquals(listOf("fresh", "hatching", "dug", "litter", "rock"), ids("all"))
    }

    @Test
    fun the_timelapse_keeps_to_the_filter() {
        assertEquals(listOf("hatching", "dug"), ids("nests", lastWeek.toEpochDays()))
        assertEquals(listOf("hatching"), ids("hatching", lastWeek.toEpochDays()))
    }

    @Test
    fun a_pin_says_what_it_is() {
        val pins = state.mapPins("all", now = now).associateBy { it.id }
        assertEquals("emerging", pins.getValue("hatching").phase)
        assertEquals(MapPin.Kind.MARKER to MapPin.NO_NEST, pins.getValue("litter").let { it.kind to it.phase })
        assertTrue(pins.values.none { it.phase.isEmpty() }, "both maps draw an empty phase as an incubating nest")
    }
}

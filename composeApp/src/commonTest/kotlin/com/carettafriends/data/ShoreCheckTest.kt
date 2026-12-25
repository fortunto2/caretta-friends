package com.carettafriends.data

import com.carettafriends.domain.Beach
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.LocationSource
import com.carettafriends.domain.NestConfidence
import com.carettafriends.domain.ProtectedArea
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A nest on a shore the phone doesn't know yet, recorded without a signal. */
class ShoreCheckTest {
    private val phone = TestPhone()

    /** One bay further than the cached map reaches. */
    private val nextBay = GeoPoint(1.5, 2.5)

    @AfterTest
    fun clean() = phone.discard()

    private suspend fun CarettaRepository.recordThere() = assertNotNull(
        recordCrawl(phone.dir / "nest_1.jpg", point = nextBay, locationSource = LocationSource.PHOTO_EXIF, onShore = false),
        "refused for want of a map",
    )

    @Test
    fun it_is_saved_where_it_is_and_confirmed_once_the_map_can_be_asked() = runBlocking<Unit> {
        phone.install(installedState())
        phone.cloud.online.complete(Unit)
        val id = phone.launch().recordThere()
        val saved = assertNotNull(phone.stateOnDisk()?.nest(id))
        assertEquals(nextBay to NestConfidence.UNCONFIRMED, saved.point to saved.confidence)
        assertTrue(saved.awaitsShoreCheck)

        val online = phone.launch(map = FakeMap(coast = listOf(listOf(nextBay, GeoPoint(1.5, 2.6)))))
        eventually("the shore is found") { online.state.value.nest(id)?.confidence == NestConfidence.CONFIRMED }
        val confirmed = assertNotNull(online.state.value.nest(id))
        assertEquals("osm-bay", confirmed.beachId)
        assertEquals(nextBay, confirmed.point)
        eventually("the others are told") {
            phone.cloud.pullNest(id)?.nest?.let { it.confidence to it.beachId } == NestConfidence.CONFIRMED to "osm-bay"
        }
    }

    @Test
    fun a_photo_taken_inland_stays_unconfirmed() = runBlocking<Unit> {
        phone.install(installedState())
        phone.cloud.online.complete(Unit)
        val id = phone.launch().recordThere()
        val map = FakeMap(coast = emptyList(), beaches = emptyList())
        val online = phone.launch(map = map)
        eventually("the map is asked") { map.asked.value == 1 }
        eventually("the nest is sent") { phone.cloud.pullNest(id) != null }
        assertEquals(NestConfidence.UNCONFIRMED, online.state.value.nest(id)?.confidence)
        assertEquals(false, online.discoverBeachAt(nextBay), "the map was reached, and has no shore there")
        assertEquals(null, phone.launch().discoverBeachAt(nextBay), "no connection is no answer")
    }

    @Test
    fun a_spot_without_a_shore_is_asked_about_once_a_start() = runBlocking<Unit> {
        phone.install(installedState())
        phone.cloud.online.complete(Unit)
        phone.launch().recordThere()
        // A server that fails makes the phone go through the whole round again and again.
        phone.cloud.failing = true
        val before = phone.cloud.pulls.value
        val map = FakeMap(coast = emptyList(), beaches = emptyList())
        phone.launch(map = map, networkRetryMs = 20)
        eventually("four more rounds") { phone.cloud.pulls.value >= before + 4 }
        assertEquals(1, map.asked.value)
    }

    @Test
    fun asking_twice_about_a_spot_does_not_grow_the_map() {
        val coast = listOf(listOf(nextBay, GeoPoint(1.5, 2.6)))
        val once = installedState().withShore(emptyList(), coast)
        assertEquals(once.shoreline, once.withShore(emptyList(), coast).shoreline)
    }

    private inner class FakeMap(
        private val coast: List<List<GeoPoint>>,
        private val beaches: List<Beach> = listOf(Beach("osm-bay", seedCommunity().id, "Next Bay", "Test", nextBay, polygon = listOf(nextBay))),
    ) : ShoreMap {
        val asked = MutableStateFlow(0)
        override suspend fun nearby(lat: Double, lng: Double, radiusM: Int, communityId: String, areas: List<ProtectedArea>): List<Beach> {
            asked.update { it + 1 }
            return beaches
        }
        override suspend fun coastlineNear(lat: Double, lng: Double, radiusM: Int) = coast
    }
}

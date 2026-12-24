package com.carettafriends.data

import com.carettafriends.domain.COARSE_ERROR_M
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.coarse
import com.carettafriends.domain.distanceMeters
import io.ktor.client.HttpClient
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The outside services learn roughly where to look, never where a nest is. Synthetic places. */
class CoarsePlaceTest {
    private val nest = GeoPoint(10.123456, 20.087654)
    private val neighbour = GeoPoint(10.076543, 20.141234)      // 8 km away, in the same cell
    private val asked = mutableListOf<String>()

    private fun server(answer: String = "{}") = HttpClient(FakeServer { request ->
        asked += "${request.url} " + ((request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString() ?: "")
        200 to answer
    })

    /** Nothing in a request may tell two places in one cell apart. */
    private fun assertSameQuestion(ask: suspend (GeoPoint) -> Unit) = runBlocking<Unit> {
        val questions = listOf(nest, neighbour).map { point ->
            asked.clear()
            ask(point)
            asked.toList()
        }
        assertTrue(questions[0].isNotEmpty())
        assertEquals(questions[0], questions[1])
        assertTrue(questions[0].all { "10.1" in it && "20.1" in it }, "asked about the right cell: ${questions[0]}")
    }

    @Test
    fun weather_is_asked_for_the_cell_at_sea_level() {
        assertSameQuestion { WeatherService(server()).fetch(it.lat, it.lng) }
        assertTrue("elevation=0&" in asked.single())
    }

    @Test
    fun air_is_asked_for_the_cell() = assertSameQuestion { point ->
        AirQualityService(server()).run { comfort(point.lat, point.lng); near(point.lat, point.lng) }
    }

    @Test
    fun the_map_is_asked_for_the_cell() = assertSameQuestion { point ->
        BeachDiscovery(server()).run {
            nearby(point.lat, point.lng, 3_000, "c", emptyList())
            coastlineNear(point.lat, point.lng, 5_000)
        }
    }

    @Test
    fun the_wider_circle_holds_the_one_that_was_meant() {
        // The far corners of a cell, where a degree of longitude is longest and further north.
        listOf(GeoPoint(0.0499999, 0.0499999), GeoPoint(-0.0499999, 20.0500001), GeoPoint(45.0499999, 0.0499999)).forEach {
            assertTrue(distanceMeters(it, coarse(it)) <= COARSE_ERROR_M, "$it")
        }
        runBlocking { BeachDiscovery(server()).nearby(nest.lat, nest.lng, 3_000, "c", emptyList()) }
        assertTrue("(around:${3_000 + COARSE_ERROR_M}," in asked.single())
    }

    @Test
    fun what_is_near_is_decided_on_the_phone() = runBlocking<Unit> {
        fun line(north: Double) = """[{"lat":${nest.lat + north},"lon":20.08},{"lat":${nest.lat + north},"lon":20.09},
            {"lat":${nest.lat + north + 0.001},"lon":20.09}]"""
        fun way(id: Int, north: Double) = """{"type":"way","id":$id,"tags":{"name":"Beach $id"},"geometry":${line(north)}}"""
        // 0.02 degrees of latitude are 2.2 km, 0.04 are 4.4 km, 0.06 are 6.7 km.
        val map = BeachDiscovery(server("""{"elements":[${way(1, 0.02)},${way(2, 0.04)},${way(3, 0.06)}]}"""))
        assertEquals(listOf("osm-way-1"), map.nearby(nest.lat, nest.lng, 3_000, "c", emptyList()).map { it.id })
        assertEquals(2, map.coastlineNear(nest.lat, nest.lng, 5_000).size)
    }

    @Test
    fun the_weather_that_comes_back_is_read() = runBlocking<Unit> {
        val daily = """{"daily":{"time":["d1","d2"],"temperature_2m_mean":[20.0,22.0],"precipitation_sum":[1.0,2.0]}}"""
        val weather = assertNotNull(WeatherService(server(daily)).fetch(nest.lat, nest.lng))
        assertEquals(22.0 to 3.0, weather.airTempC to weather.rainMm7d)
    }
}

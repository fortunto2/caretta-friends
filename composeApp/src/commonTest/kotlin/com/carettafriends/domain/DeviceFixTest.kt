package com.carettafriends.domain

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which position of the phone may become the position of a nest. */
class DeviceFixTest {
    private val here = GeoPoint(1.0, 2.0)
    private val elsewhere = GeoPoint(1.5, 2.5)

    @Test
    fun the_newest_position_is_no_good_if_it_is_old_or_vague() {
        val yesterday = DeviceFix(elsewhere, ageMillis = 24 * 3_600_000L, accuracyM = 5.0)
        val cellTower = DeviceFix(elsewhere, ageMillis = 1_000, accuracyM = 1_500.0)
        val unrated = DeviceFix(elsewhere, ageMillis = 1_000, accuracyM = -1.0)
        assertEquals(null, bestFix(listOf(yesterday, cellTower, unrated)))
        assertEquals(null, bestFix(emptyList()))
    }

    @Test
    fun of_the_good_ones_the_most_accurate_wins() {
        val vaguer = DeviceFix(elsewhere, ageMillis = 500, accuracyM = 40.0)
        assertEquals(here, bestFix(listOf(vaguer, DeviceFix(here, ageMillis = 20_000, accuracyM = 6.0))))
    }
}

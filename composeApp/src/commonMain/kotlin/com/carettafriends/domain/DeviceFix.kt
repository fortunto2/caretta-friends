package com.carettafriends.domain

/** A position the phone's location service offers. [accuracyM] is negative when it gives none. */
data class DeviceFix(val point: GeoPoint, val ageMillis: Long, val accuracyM: Double)

/** Longer ago than this the volunteer may have been somewhere else: a minute of walking is 80 m. */
const val FIX_MAX_AGE_MS = 60_000L

/** Under the open sky a phone is good to 5-15 m. Worse than this is a guess from cell towers or an
 *  approximate-location setting, and nobody finds a nest by it. */
const val FIX_MAX_ERROR_M = 50.0

/**
 * Is this where the phone was when the picture was taken? Location services also hand out the last
 * position they remember, hours old or kilometres wide. Taken for the nest's, it confirms a nest on
 * yesterday's beach.
 */
fun isUsableFix(ageMillis: Long, accuracyM: Double): Boolean =
    ageMillis in 0..FIX_MAX_AGE_MS && accuracyM >= 0 && accuracyM <= FIX_MAX_ERROR_M

/** The most accurate of the usable ones, or null: then the place of the photo is not known. */
fun bestFix(offered: List<DeviceFix>): GeoPoint? =
    offered.filter { isUsableFix(it.ageMillis, it.accuracyM) }.minByOrNull { it.accuracyM }?.point

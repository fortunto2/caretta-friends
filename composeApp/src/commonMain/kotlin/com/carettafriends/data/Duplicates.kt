package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.LocationSource
import com.carettafriends.domain.Nest
import com.carettafriends.domain.distanceMeters
import kotlin.math.abs

/**
 * How close two nests must be before we ask whether it's the same one.
 *
 * Caretta females do nest within a few metres of each other on a good stretch of sand, so this has
 * to stay tight — 25 m would have flagged genuinely separate nests as duplicates. Kept just under
 * a phone's GPS scatter: the exact-photo check is what catches a re-upload, and this only catches
 * re-photographing the same nest on the spot. Either way it's a QUESTION with the distance shown,
 * never an automatic merge.
 */
const val DUPLICATE_RADIUS_M = 8.0

/** Why a new record looks like one that already exists. */
enum class DuplicateReason { SAME_PHOTO, SAME_SPOT }

/** An existing nest a to-be-saved one collides with (same photo, or same patch of sand). */
data class DuplicateHit(val nest: Nest, val reason: DuplicateReason, val distanceM: Double)

/**
 * Does this photo/point already belong to a nest we know about?
 *
 * Volunteers re-send the same photo (a second attempt, a photo forwarded from a colleague) and
 * photograph the same nest twice on one walk. Before this check every attempt minted a fresh
 * nest — production has three nests at the same EXIF coordinate from one afternoon.
 *
 * Two signals, strongest first:
 *  - SAME_PHOTO — literally the same source image (see [PhotoRef.hash]); certain duplicate.
 *  - SAME_SPOT  — a nest within [DUPLICATE_RADIUS_M]; almost certainly the same nest, but the
 *                 volunteer decides (two real nests CAN be metres apart on a busy beach).
 * Records pinned to a beach centre for lack of GPS are excluded from the distance test — they
 * all share one coordinate, so they'd all look like duplicates of each other.
 */
internal fun AppState.duplicateOf(point: GeoPoint, photoHash: String?, hasFix: Boolean): DuplicateHit? {
    if (photoHash != null) {
        nests.firstOrNull { n -> n.photos.any { it.hash == photoHash } }?.let {
            return DuplicateHit(it, DuplicateReason.SAME_PHOTO, distanceMeters(point, it.point))
        }
    }
    if (!hasFix) return null
    return nests
        .filter { it.locationSource != LocationSource.NONE }
        .map { it to distanceMeters(point, it.point) }
        .filter { (_, d) -> d <= DUPLICATE_RADIUS_M }
        .minByOrNull { (_, d) -> d }
        ?.let { (n, d) -> DuplicateHit(n, DuplicateReason.SAME_SPOT, d) }
}

/** Another record that may be of the same nest, or that carries the same field code. */
data class LookAlike(val nest: Nest, val sameNest: Boolean, val sameCode: Boolean, val distanceM: Double)

/** Tracks in the sand last a few days, so a crawl is only compared with those logged close in time. */
private const val CRAWL_DAYS = 3

/**
 * Records that two phones made without knowing of each other.
 *
 * [duplicateOf] asks before saving, but it can't see what another phone recorded without signal: the
 * two only meet after the sync, with the same code or on the same spot. Nothing is merged or renumbered
 * here, since two real nests can be metres apart and the code may already be written on a stake. The
 * people on the beach are told, and they decide.
 */
fun AppState.lookAlikes(nest: Nest): List<LookAlike> = nests.mapNotNull { other ->
    if (other.id == nest.id) return@mapNotNull null
    val distance = distanceMeters(nest.point, other.point)
    val days = abs(nest.foundDate.toEpochDays() - other.foundDate.toEpochDays())
    val sameSpot = other.isNest == nest.isNest &&
        nest.locationSource != LocationSource.NONE && other.locationSource != LocationSource.NONE &&
        distance <= DUPLICATE_RADIUS_M &&
        days <= if (nest.isNest) maxOf(nest.incubationDaysEst, other.incubationDaysEst) else CRAWL_DAYS
    val samePhoto = nest.photos.any { p -> p.hash != null && other.photos.any { it.hash == p.hash } }
    LookAlike(other, sameNest = sameSpot || samePhoto, sameCode = other.code == nest.code, distance)
        .takeIf { it.sameNest || it.sameCode }
}.sortedBy { it.distanceM }

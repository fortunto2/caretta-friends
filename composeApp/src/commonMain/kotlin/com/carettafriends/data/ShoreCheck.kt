package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Beach
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestConfidence
import com.carettafriends.domain.ProtectedArea
import com.carettafriends.domain.beachAt
import com.carettafriends.domain.metersFromNestingGround

// A nest recorded where the cached map shows no shore. The volunteer may be right and the cache too
// small, so it is saved unconfirmed with its real position and checked once the map can be asked.

/** Where beaches and the coast come from: OpenStreetMap, or a test's own map. Both throw without a
 *  connection. */
internal interface ShoreMap {
    suspend fun nearby(lat: Double, lng: Double, radiusM: Int, communityId: String, areas: List<ProtectedArea>): List<Beach>
    suspend fun coastlineNear(lat: Double, lng: Double, radiusM: Int): List<List<GeoPoint>>
}

internal fun AppState.withShore(beaches: List<Beach>, coast: List<List<GeoPoint>>): AppState = copy(
    beaches = if (beaches.isEmpty()) {
        this.beaches
    } else {
        normalizeBeaches(mergeById(this.beaches, beaches) { it.id }, community.id)
    },
    // The same spot is asked about more than once, and this is part of what every save writes.
    shoreline = (shoreline + coast).distinct(),
)

/** The nests that can be confirmed with the map this phone has. */
internal fun AppState.shoreFound(): List<Nest> = nests.filter {
    it.awaitsShoreCheck && canEdit(it) && metersFromNestingGround(it.point, beaches, shoreline) == 0.0
}

/** The nest once its spot turned out to be a shore: on the beach it lies on, if that one has a name. */
internal fun Nest.confirmedOnShore(beaches: List<Beach>): Nest = copy(
    confidence = NestConfidence.CONFIRMED,
    beachId = beachAt(point, beaches)?.first?.id ?: beachId,
)

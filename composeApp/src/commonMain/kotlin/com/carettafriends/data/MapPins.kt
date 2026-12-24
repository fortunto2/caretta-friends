package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.MarkerType
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.SimpleMarker
import kotlinx.datetime.Clock

/** Violations leave the map after this long. They stay in the database for complaints. */
private const val VIOLATION_ON_MAP_MS = 14L * 24 * 3600 * 1000

/** A nest or a marker as both maps draw it. */
data class MapPin(
    val id: String,
    val point: GeoPoint,
    val kind: Kind,
    /** The colour of the dot: see [nestMapPhase], or [NO_NEST]. */
    val phase: String,
    val title: String = "",
    /** Somewhere on this beach: see [Nest.spotKnown]. */
    val approximate: Boolean = false,
) {
    enum class Kind { NEST, MARKER, VIOLATION }

    companion object {
        /** Litter and the like. Without a phase of its own it was drawn as an incubating nest. */
        const val NO_NEST = "marker"
    }
}

/**
 * What the map shows under a filter chip ("all", "nests", "hatching", "trash" or "violations"), on
 * Android and iOS alike. [upToDay] (epoch days) leaves out the nests found later: the timelapse.
 */
fun AppState.mapPins(filter: String, upToDay: Int? = null, now: Long = Clock.System.now().toEpochMilliseconds()): List<MapPin> =
    nests.filter { it.shownUnder(filter) && (upToDay == null || it.foundDate.toEpochDays() <= upToDay) }
        .map { MapPin(it.id, it.point, MapPin.Kind.NEST, nestMapPhase(it), it.code, approximate = !it.spotKnown) } +
        markers.filter { it.shownUnder(filter) }
            .filter { it.type != MarkerType.VIOLATION || it.createdEpochMillis >= now - VIOLATION_ON_MAP_MS }
            .map {
                val kind = if (it.type == MarkerType.VIOLATION) MapPin.Kind.VIOLATION else MapPin.Kind.MARKER
                MapPin(it.id, it.point, kind, MapPin.NO_NEST, it.violationKind?.name.orEmpty())
            }

private fun Nest.shownUnder(filter: String): Boolean = when (filter) {
    "all", "nests" -> true
    "hatching" -> status == NestStatus.HATCHING
    else -> false
}

private fun SimpleMarker.shownUnder(filter: String): Boolean = when (filter) {
    "all" -> type != MarkerType.VIOLATION // violations are filter-gated (hidden from casual view)
    "trash" -> type == MarkerType.TRASH
    "violations" -> type == MarkerType.VIOLATION
    else -> false
}

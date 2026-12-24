package com.carettafriends.data

import com.carettafriends.domain.Nest
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn

// What a sync does with nests that arrive or are already here: pure rules, no state of their own.

/** Nest merge: scalars last-write-wins by updatedAtMillis, timeline UNIONed by update id.
 *  This is the fix for the old "remote clobbers local" bug — two volunteers adding observations
 *  offline to the same nest no longer lose each other's entries. */
internal fun mergeNests(local: List<Nest>, remote: List<Nest>): List<Nest> {
    val byId = local.associateBy { it.id }.toMutableMap()
    for (r in remote) byId[r.id] = byId[r.id]?.let { mergeNest(it, r) } ?: r
    return byId.values.toList()
}

private fun mergeNest(local: Nest, remote: Nest): Nest {
    val updates = (local.updates + remote.updates).distinctBy { it.id }.sortedBy { it.createdEpochMillis }
    val base = if (remote.updatedAtMillis >= local.updatedAtMillis) remote else local
    return base.copy(updates = updates)
}

/**
 * Give every timeline entry a real timestamp.
 *
 * Entries written before 2026-08 got `createdEpochMillis = 0`: the activity feed sorts on it and
 * filters time ranges by it, so a nest you had just logged sank below everything else and vanished
 * entirely under Today/Week/Month. Backfill from the date the entry actually refers to (its
 * back-date, else the nest's found date) at midday, spaced a second apart to keep their order.
 */
internal fun repairTimestamps(nests: List<Nest>): List<Nest> = nests.map { n ->
    if (n.updates.none { it.createdEpochMillis <= 0L }) return@map n
    n.copy(
        updates = n.updates.mapIndexed { i, u ->
            if (u.createdEpochMillis > 0L) u
            else u.copy(
                createdEpochMillis = (u.obsDate ?: n.foundDate)
                    .atStartOfDayIn(TimeZone.currentSystemDefault())
                    .toEpochMilliseconds() + 12 * 3600 * 1000L + i * 1000L,
            )
        },
    )
}

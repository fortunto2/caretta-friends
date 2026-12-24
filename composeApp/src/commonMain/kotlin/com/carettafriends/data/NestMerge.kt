package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Nest
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.Visibility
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
 * A private nest that, as far as this phone can tell, somebody else recorded.
 *
 * No when in doubt. The server takes changes to a nest from its finder only, so a timeline entry
 * signed by anyone else was made on this phone. An entry without a uid was written before its author
 * first got one: FOUND is always the finder's, any other goes by the name on it, and versions before
 * 2026-08 left no name, so a comment of theirs may be ours. A photo file taken here or our own name
 * on the nest mean the finder may be an earlier uid of ours.
 */
internal fun AppState.looksForeign(n: Nest, store: FileStore): Boolean =
    n.visibility == Visibility.PRIVATE && n.foundByUserId != null && n.foundByUserId !in myUserIds &&
        n.updates.all {
            it.authorUserId == n.foundByUserId ||
                it.authorUserId == null && (it.kind == UpdateKind.FOUND || it.author == n.foundBy)
        } &&
        !n.foundBy.equals(profile.displayName, ignoreCase = true) &&
        n.photos.none { photo -> photo.localUri?.let { store.existsAbs(it) } == true }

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

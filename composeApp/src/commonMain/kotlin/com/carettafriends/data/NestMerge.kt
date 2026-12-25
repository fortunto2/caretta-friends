package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.PhotoRef
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.Visibility
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn

// What a sync does with nests that arrive or are already here: pure rules, no state of their own.

/** The way every nest goes, in order. The other statuses are verdicts and can be corrected. */
private val LIFECYCLE = listOf(NestStatus.INCUBATING, NestStatus.HATCHING, NestStatus.HATCHED, NestStatus.EXCAVATED)

/**
 * One nest changed in two places.
 *
 * The lifecycle only moves forward, a dig count is never dropped, the timeline and the photos are the
 * union: a phone that was offline for a week adds its note to an excavated nest without turning it back
 * into an incubating one. That holds against the versions up to 1.0.7 too, which write their whole old
 * copy over the server's at every launch.
 *
 * For the rest, [base] is the copy both sides started from. What differs from it was changed on that
 * side, and each keeps its own changes; where both changed the same thing, or [base] is unknown, the
 * later edit wins.
 *
 * Whatever a volunteer can change after the nest was recorded has to be named here. The rest is the
 * server's, names and uids too: it takes them off its copy when a volunteer deletes the account
 * (0012_anonymous_after_deletion.sql), and a phone that still has them must not fill them back in.
 */
internal fun mergeNest(base: Nest?, local: Nest, remote: Nest): Nest {
    fun <T> later(mine: T, theirs: T) = if (local.updatedAtMillis > remote.updatedAtMillis) mine else theirs
    // An old version may have put back a copy from before our starting point.
    val start = base?.takeIf { remote.updatedAtMillis >= it.updatedAtMillis }
    fun <T> pick(field: (Nest) -> T): T {
        val mine = field(local)
        val theirs = field(remote)
        return when {
            start == null -> later(mine, theirs)
            mine == field(start) -> theirs
            theirs == field(start) -> mine
            else -> later(mine, theirs)
        }
    }
    // Filled in by the app itself, one reading a day: the longer series is the better one.
    val weather = maxOf(remote, local, compareBy({ it.lastTempDay }, { it.temps.size }))
    val (foundDate, foundDateKnown) = pick { it.foundDate to it.foundDateKnown }
    return remote.copy(
        foundDate = foundDate,
        foundDateKnown = foundDateKnown,
        confidence = pick { it.confidence },
        beachId = pick { it.beachId },
        status = if (local.status in LIFECYCLE && remote.status in LIFECYCLE) {
            maxOf(local.status, remote.status, compareBy { LIFECYCLE.indexOf(it) })
        } else {
            pick { it.status }
        },
        excavation = if (local.excavation == null || remote.excavation == null) {
            local.excavation ?: remote.excavation
        } else {
            pick { it.excavation }
        },
        updates = union(local.updates, remote.updates, { it.id }) { mine, theirs ->
            if (mine.photo == null || theirs.photo == null) theirs
            else theirs.copy(photo = mergePhoto(mine.photo, theirs.photo))
        }.sortedBy { it.createdEpochMillis },
        photos = union(local.photos, remote.photos, { it.id }, ::mergePhoto),
        airTempC = weather.airTempC,
        rainMm7d = weather.rainMm7d,
        temps = weather.temps,
        lastTempDay = weather.lastTempDay,
        predictedFemaleLow = weather.predictedFemaleLow,
        predictedFemaleHigh = weather.predictedFemaleHigh,
        updatedAtMillis = maxOf(local.updatedAtMillis, remote.updatedAtMillis),
    )
}

/** The path is only good on the phone that has the file, so ours stays ours. */
private fun mergePhoto(mine: PhotoRef, theirs: PhotoRef) = theirs.copy(
    localUri = mine.localUri ?: theirs.localUri,
    remotePath = theirs.remotePath ?: mine.remotePath,
)

private fun <T> union(mine: List<T>, theirs: List<T>, id: (T) -> String, both: (T, T) -> T): List<T> {
    val left = mine.associateByTo(LinkedHashMap(), id)
    return theirs.map { t -> left.remove(id(t))?.let { both(it, t) } ?: t } + left.values
}

/** What volunteers put in, without what the app fills in by itself: weather, the change clock, and
 *  where this phone keeps a picture. */
private fun Nest.entered(): Nest = copy(
    airTempC = null, rainMm7d = null, temps = emptyList(), lastTempDay = 0,
    predictedFemaleLow = null, predictedFemaleHigh = null, updatedAtMillis = 0,
    photos = photos.map { it.copy(localUri = null) },
    updates = updates.map { it.copy(photo = it.photo?.copy(localUri = null)) }.sortedBy { it.id },
)

/** Change a nest and put it among the ones to send, unless the server wouldn't take it. */
internal fun AppState.withNest(nestId: String, transform: (Nest) -> Nest): AppState {
    val before = nest(nestId) ?: return this
    return copy(
        nests = nests.map { if (it.id == nestId) transform(it) else it },
        unsent = when {
            nestId in waiting.nests || !canEdit(before) -> waiting
            else -> waiting.copy(nests = waiting.nests + (nestId to before))
        },
    )
}

/** This state with the nests the server has, less the ones an admin retired. */
internal fun AppState.withServerNests(remote: List<Nest>, gone: Set<String>): AppState {
    val byId = nests.associateByTo(LinkedHashMap()) { it.id }
    val unsentNests = waiting.nests.toMutableMap()
    for (r in repairTimestamps(remote)) {
        val local = byId[r.id]
        val waits = r.id in unsentNests
        val merged = if (local == null) r else mergeNest(unsentNests[r.id], local, r)
        // No volunteer has touched it since we last had it from there: a difference is an admin's
        // correction, and that may go back.
        val corrected = !waits && local?.updatedAtMillis == r.updatedAtMillis
        // Another account's row never takes our weather readings, so they are no reason to wait.
        val nothingToSend = r.foundByUserId != profile.userId && merged.entered() == r.entered()
        byId[r.id] = when {
            corrected -> merged.copy(
                status = r.status, excavation = r.excavation,
                foundDate = r.foundDate, foundDateKnown = r.foundDateKnown,
            )
            nothingToSend -> merged.copy(updatedAtMillis = r.updatedAtMillis)
            else -> merged
        }
        if (merged == r || nothingToSend) {
            unsentNests.remove(r.id)
        } else if (waits || !corrected && canEdit(merged)) {
            unsentNests[r.id] = r   // ours has more than the server's: send it (again)
        }
    }
    return copy(
        nests = byId.values.filterNot { it.id in gone },
        unsent = waiting.copy(nests = unsentNests - gone),
    )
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

package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Beach
import com.carettafriends.domain.Nest
import com.carettafriends.domain.Unsent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How often one nest is merged again when others keep writing to it, before it waits for the next round. */
private const val WRITE_ATTEMPTS = 3

/**
 * Carries records between this phone and the server.
 *
 * What was recorded here waits in [AppState.unsent], on disk, until the server has confirmed it.
 * Nothing leaves that list because a request was made; only an answer takes it off.
 */
internal class CloudSync(
    private val state: MutableStateFlow<AppState>,
    private val auth: AuthBackend,
    private val cloud: CloudBackend,
    private val store: FileStore,
) {
    /** One record at a time, and never beside a merge: an older answer can't land on a newer one. */
    private val lock = Mutex()

    /** Beaches known to be on the server. A nest is accepted only once its beach is there. */
    private val beachesThere = mutableSetOf<String>()

    /** Send everything that waits. False if some of it should be tried again later. */
    suspend fun send(): Boolean = lock.withLock {
        val waiting = state.value.waiting
        if (waiting == Unsent()) return true
        val uid = auth.ensureSession()?.userId ?: return false
        state.update { it.signedInAs(uid) }
        val community = state.value.community.id
        val done = waiting.nests.keys.map { id ->
            attempt(id) { sendNest(id, community, uid) }
        } + waiting.markers.map { id ->
            attempt(id) {
                val marker = state.value.markers.firstOrNull { it.id == id }
                sendBeach(marker?.beachId)
                (marker?.let { cloud.pushMarker(it, uid) } ?: PushResult.SENT)
                    .ifSent { it.copy(markers = it.markers - id) }
            }
        } + waiting.patrols.map { id ->
            attempt(id) {
                val patrol = state.value.patrols.firstOrNull { it.id == id }
                sendBeach(patrol?.beachId)
                (patrol?.let { cloud.pushPatrol(it, uid) } ?: PushResult.SENT)
                    .ifSent { it.copy(patrols = it.patrols - id) }
            }
        }
        done.all { it }
    }

    /** False if [send] should be tried again later. A server that can't take this one may take the
     *  next; no connection at all ends the round, because it is thrown past here. */
    private suspend fun attempt(id: String, send: suspend () -> PushResult): Boolean {
        if (id in state.value.refused) return true
        try {
            if (send() == PushResult.REFUSED) state.update { it.copy(refused = it.refused + id) }
            return true
        } catch (e: CloudBusy) {
            return false
        }
    }

    private fun PushResult.ifSent(change: (Unsent) -> Unsent): PushResult = also {
        if (it == PushResult.SENT) state.update { s -> s.copy(unsent = change(s.waiting)) }
    }

    /** Fetch the nest as it is now, merge our change into it, write it back on the condition that
     *  nobody has written in between. Somebody has: start over from their copy. */
    private suspend fun sendNest(id: String, community: String, uid: String): PushResult {
        sendBeach(state.value.nest(id)?.beachId)
        var there: ServerNest? = null
        repeat(WRITE_ATTEMPTS) {
            there = cloud.pullNest(id)
            val s = state.value
            val mine = s.nest(id)
            if (mine == null || there?.retired == true) return dropNest(id)
            there?.let { if (it.ownerId != uid) return settleWithForeign(it.nest) }
            val theirs = there?.nest?.let { repairTimestamps(listOf(it)).single() }
            val merged = if (theirs == null) mine.copy(foundByUserId = uid) else mergeNest(s.waiting.nests[id], mine, theirs)
            val result = if (merged == theirs) PushResult.SENT else cloud.pushNest(merged, community, uid, there?.revision)
            if (result == PushResult.SENT) confirmNest(mine, merged)
            if (result != PushResult.STALE) return result
        }
        // A row that exists but isn't shown to us is somebody else's.
        return if (there == null) PushResult.REFUSED else throw CloudBusy("nest $id keeps changing")
    }

    /** The server has [confirmed], made from [sent]. A change made here meanwhile still waits. */
    private fun confirmNest(sent: Nest, confirmed: Nest) = state.update { s ->
        val id = sent.id
        val changedSince = s.nest(id) != sent
        s.copy(
            nests = s.nests.map {
                if (it.id != id) it else if (changedSince) mergeNest(sent, it, confirmed) else confirmed
            },
            unsent = s.waiting.copy(nests = s.waiting.nests - id + if (changedSince) mapOf(id to confirmed) else emptyMap()),
        )
    }

    /** The row belongs to another account, possibly an earlier one of this phone, and won't change for
     *  us. Without anything of ours missing from it, there is nothing left to send. */
    private fun settleWithForeign(there: Nest): PushResult {
        val after = state.updateAndGet { it.withServerNests(listOf(there), emptySet()) }
        return if (there.id in after.waiting.nests) PushResult.REFUSED else PushResult.SENT
    }

    private fun dropNest(id: String): PushResult {
        state.update { s ->
            s.copy(nests = s.nests.filterNot { it.id == id }, unsent = s.waiting.copy(nests = s.waiting.nests - id))
        }
        return PushResult.SENT
    }

    private suspend fun sendBeach(id: String?) {
        if (id == null || id in beachesThere) return
        state.value.beach(id)?.let { cloud.pushBeach(it) }
        beachesThere += id
    }

    /**
     * Private nests that look like somebody else's and that the server didn't send. One could be ours,
     * recorded under a uid this phone never noted down and never sent: offered once a start, the server
     * keeps it if it has none by that id. Returns the ones it took, which are ours now.
     */
    private suspend fun claimDoubtful(uid: String, there: Set<String>): List<Nest> {
        val s = state.value
        val doubtful = s.hiddenNests + s.nests.filter { s.looksForeign(it, store) }
        return doubtful.filter { it.id !in there && it.id !in s.refused }.mapNotNull { nest ->
            val ours = nest.copy(foundByUserId = uid)
            var taken = false
            attempt(nest.id) {
                sendBeach(nest.beachId)
                taken = cloud.pushNest(ours, s.community.id, uid, revision = null) == PushResult.SENT
                if (taken) PushResult.SENT else PushResult.REFUSED
            }
            ours.takeIf { taken }
        }
    }

    /** Another account may be allowed what the last one wasn't. */
    suspend fun forgetRefusals() = lock.withLock { state.update { it.copy(refused = emptySet()) } }

    /** Fetch what everybody recorded and merge it in. Throws if the server can't be reached. */
    suspend fun pull() {
        val remoteBeaches = cloud.pullBeaches()
        val there = remoteBeaches.map { it.id }.toSet()
        // Beaches this phone discovered propagate to the others.
        state.value.beaches.filter { it.id !in there }.forEach { runCatching { cloud.pushBeach(it) } }
        lock.withLock {
            beachesThere += there
            val remoteNests = cloud.pullNests()
            val remoteMarkers = cloud.pullMarkers()
            // A record an admin retired has to leave this phone too. The merge is a union, so
            // without the tombstones a nest deleted in the cloud would live on every device that
            // had already synced it — which is how a cleared map stayed dirty for the volunteers
            // who actually use it.
            val goneNests = runCatching { cloud.pullDeletedIds("nests") }.getOrDefault(emptySet())
            val goneMarkers = runCatching { cloud.pullDeletedIds("markers") }.getOrDefault(emptySet())
            val gonePatrols = runCatching { cloud.pullDeletedIds("patrols") }.getOrDefault(emptySet())
            val uid = auth.currentUserId()
            val there = remoteNests.map { it.id }.toSet() + goneNests
            val claimed = if (uid == null) emptyList() else claimDoubtful(uid, there)
            state.update { s ->
                val merged = s.copy(nests = s.nests + s.hiddenNests).withServerNests(remoteNests + claimed, goneNests)
                // With no uid nobody can tell whose a nest is: then everything stays where it was.
                val before = s.hiddenNests.map { it.id }.toSet()
                val (hidden, shown) = merged.nests.partition { if (uid != null) s.looksForeign(it, store) else it.id in before }
                merged.copy(
                    nests = shown,
                    hiddenNests = hidden,
                    // Normalize again: the cloud may still hold ghosts we can't delete via RLS, so keep them
                    // off the map here (remote-wins merge would otherwise reintroduce them).
                    beaches = normalizeBeaches(mergeBeaches(s.beaches, remoteBeaches), s.community.id),
                    markers = mergeById(s.markers, remoteMarkers) { it.id }.filterNot { it.id in goneMarkers },
                    patrols = s.patrols.filterNot { it.id in gonePatrols },
                    unsent = merged.waiting.copy(
                        markers = s.waiting.markers - remoteMarkers.map { it.id }.toSet() - goneMarkers,
                        patrols = s.waiting.patrols - gonePatrols,
                    ),
                )
            }
        }
    }
}

/** Remote wins, except where it has no outline and ours does: without one the beach is not drawn. */
private fun mergeBeaches(local: List<Beach>, remote: List<Beach>): List<Beach> {
    val outlined = local.filter { it.polygon.isNotEmpty() }.map { it.id }.toSet()
    return mergeById(local, remote.filter { it.polygon.isNotEmpty() || it.id !in outlined }) { it.id }
}

/** Union by id; remote wins on conflict — safe for append-only entities (beaches, markers). */
internal fun <T> mergeById(local: List<T>, remote: List<T>, id: (T) -> String): List<T> =
    (local.associateBy(id) + remote.associateBy(id)).values.toList()

/** Remove stale/ghost beaches and reconcile seed beaches to their canonical coordinates.
 *  Keep a beach only if it's a current seed beach OR an OSM beach WITH a polygon outline. This
 *  drops the leftovers the old append-only merge kept forever: earlier point-only seed dups
 *  (old inland "bidibidi", "selinus") and centroid-less OSM relation duplicates (e.g. a "Koru
 *  Plaj" relation shadowing the real "Koru Plajı" way). Runs on start and after every pull so
 *  neither the local cache nor the cloud can reintroduce a ghost. */
internal fun normalizeBeaches(beaches: List<Beach>, communityId: String): List<Beach> {
    val seeds = seedBeaches(communityId).associateBy { it.id }
    return beaches
        .filter { it.id in seeds.keys || (it.id.startsWith("osm-") && it.polygon.isNotEmpty()) }
        .map { seeds[it.id] ?: it }          // reconcile seed beaches to canonical coord/protected
        .distinctBy { it.id }
}

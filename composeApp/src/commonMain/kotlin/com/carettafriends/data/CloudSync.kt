package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Beach
import com.carettafriends.domain.Unsent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
) {
    /** One record at a time, and never beside a merge: an older answer can't land on a newer one. */
    private val lock = Mutex()

    /** Records the server won't take as they are. Asked again after a restart or a sign-in, not on
     *  every retry: they stay in the list, but must not keep the radio busy. */
    private val refused = mutableSetOf<String>()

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
        if (id in refused) return true
        try {
            if (send() == PushResult.REFUSED) refused += id
            return true
        } catch (e: CloudBusy) {
            return false
        }
    }

    private fun PushResult.ifSent(change: (Unsent) -> Unsent): PushResult = also {
        if (it == PushResult.SENT) state.update { s -> s.copy(unsent = change(s.waiting)) }
    }

    private suspend fun sendNest(id: String, community: String, uid: String): PushResult {
        val nest = state.value.nest(id) ?: return PushResult.SENT.ifSent { it.copy(nests = it.nests - id) }
        sendBeach(nest.beachId)
        val sent = nest.copy(foundByUserId = uid)
        val result = cloud.pushNest(sent, community, uid)
        if (result == PushResult.SENT) {
            state.update { s ->
                // A change made here while the record was on its way still waits.
                val others = s.waiting.nests - id
                s.copy(
                    nests = s.nests.map { if (it.id == id) it.copy(foundByUserId = uid) else it },
                    unsent = s.waiting.copy(nests = if (s.nest(id) == nest) others else others + (id to sent)),
                )
            }
        }
        return result
    }

    private suspend fun sendBeach(id: String?) {
        if (id == null || id in beachesThere) return
        state.value.beach(id)?.let { cloud.pushBeach(it) }
        beachesThere += id
    }

    /** Another account may be allowed what the last one wasn't. */
    suspend fun forgetRefusals() = lock.withLock { refused.clear() }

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
            state.update { s ->
                s.copy(
                    // Normalize again: the cloud may still hold ghosts we can't delete via RLS, so keep them
                    // off the map here (remote-wins merge would otherwise reintroduce them).
                    beaches = normalizeBeaches(mergeBeaches(s.beaches, remoteBeaches), s.community.id),
                    nests = repairTimestamps(mergeNests(s.nests, remoteNests)).filterNot { it.id in goneNests },
                    markers = mergeById(s.markers, remoteMarkers) { it.id }.filterNot { it.id in goneMarkers },
                    patrols = s.patrols.filterNot { it.id in gonePatrols },
                    unsent = s.waiting.let {
                        it.copy(
                            nests = it.nests - goneNests,
                            markers = it.markers - remoteMarkers.map { m -> m.id }.toSet() - goneMarkers,
                            patrols = it.patrols - gonePatrols,
                        )
                    },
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

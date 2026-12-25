package com.carettafriends.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.carettafriends.data.SaveOutcome
import com.carettafriends.domain.GeoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A patrol that has ended. */
class FinishedWalk(val beachId: String, val meters: Int, val track: List<GeoPoint>, val seconds: Int)

/**
 * Keeps a finished walk until it is on disk: it can't be walked again. Belongs to the whole app, not to
 * the map screen, so that opening another tab doesn't drop a walk the phone had no room for.
 */
class WalkSave(
    private val scope: CoroutineScope,
    /** Returns the patrol's id, or null if the phone couldn't store it. */
    private val add: suspend (FinishedWalk) -> String?,
    private val publish: suspend (String) -> SaveOutcome,
) {
    var unsaved by mutableStateOf<FinishedWalk?>(null)
        private set

    /** The walk just saved: the volunteer is asked whether to share it. */
    var savedId by mutableStateOf<String?>(null)

    /** What to do again after the phone couldn't store it; not null while the volunteer is told. */
    var again by mutableStateOf<(() -> Unit)?>(null)
    private var saving = false

    fun save(walk: FinishedWalk) {
        unsaved = walk
        retry()
    }

    fun retry() {
        val walk = unsaved ?: return
        if (saving) return
        saving = true
        scope.launch {
            val id = add(walk)
            if (id != null) unsaved = null else again = ::retry
            savedId = id
            saving = false
        }
    }

    fun share(id: String) {
        scope.launch { if (publish(id) == SaveOutcome.NOT_WRITTEN) again = { share(id) } }
    }
}

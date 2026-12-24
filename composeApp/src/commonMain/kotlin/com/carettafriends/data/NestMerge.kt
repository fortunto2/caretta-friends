package com.carettafriends.data

import com.carettafriends.domain.Nest

/** One nest from two places: scalars last-write-wins by updatedAtMillis, timeline UNIONed by update id.
 *  This is the fix for the old "remote clobbers local" bug — two volunteers adding observations
 *  offline to the same nest no longer lose each other's entries. */
internal fun mergeNest(local: Nest, remote: Nest): Nest {
    val updates = (local.updates + remote.updates).distinctBy { it.id }.sortedBy { it.createdEpochMillis }
    val base = if (remote.updatedAtMillis >= local.updatedAtMillis) remote else local
    return base.copy(updates = updates).signedAs(remote)
}

/**
 * This nest with the names and uids the server has for it, on the find and on each entry it knows.
 *
 * When a volunteer deletes the account, the server takes them off its copy (0012_anonymous_after_deletion.sql).
 * Every phone that synced the nest before still has them, so they are never filled back in from here.
 */
internal fun Nest.signedAs(server: Nest): Nest {
    val entries = server.updates.associateBy { it.id }
    return copy(
        foundBy = server.foundBy,
        foundByUserId = server.foundByUserId,
        updates = updates.map { u -> entries[u.id]?.let { u.copy(author = it.author, authorUserId = it.authorUserId) } ?: u },
    )
}

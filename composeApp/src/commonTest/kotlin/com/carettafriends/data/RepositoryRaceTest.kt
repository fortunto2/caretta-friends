package com.carettafriends.data

import com.carettafriends.domain.Nest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Sync, weather and photo uploads finish whenever they finish. None may undo what the volunteer did. */
class RepositoryRaceTest {

    /** The merge computes the new state from a snapshot; the nest is recorded in the middle of that. */
    @Test
    fun a_nest_recorded_while_sync_is_merging_is_kept() = runBlocking<Unit> {
        lateinit var repo: CarettaRepository
        var recorded: String? = null
        val pulled = HookedList(listOf(crawl("remote", "GZP-8"))) {
            if (recorded == null) recorded = runBlocking { repo.recordCrawl() }
        }
        val phone = TestPhone(FakeCloud(pulled))
        try {
            phone.install(installedState(listOf(crawl("old", "GZP-7"))))
            repo = phone.launch()
            phone.cloud.online.complete(Unit)

            eventually("the pulled nest arrives") { repo.state.value.nest("remote") != null }
            val id = assertNotNull(recorded)
            assertNotNull(repo.state.value.nest("old"))
            assertNotNull(repo.state.value.nest(id), "sync erased the nest recorded while it was merging")
            eventually("all three are saved") { phone.stateOnDisk()?.nests?.size == 3 }
        } finally {
            phone.discard()
        }
    }

    @Test
    fun changes_made_at_the_same_moment_all_survive() = runBlocking<Unit> {
        val phone = TestPhone()
        try {
            phone.install(installedState(listOf(crawl("old", "GZP-7", ME))))
            val repo = phone.launch()
            val each = 250
            listOf<suspend (Int) -> Unit>(
                { repo.toggleWatch("a$it") },
                { repo.toggleWatch("b$it") },
                { repo.addPatrol("osm-1", 1000, emptyList(), 60) },
                { repo.setStatus("old", com.carettafriends.domain.NestStatus.FALSE_CRAWL) },
            ).map { change -> launch(Dispatchers.Default) { repeat(each) { change(it) } } }.joinAll()

            val s = repo.state.value
            assertEquals(2 * each, s.profile.watchedNestIds.size)
            assertEquals(each, s.patrols.size)
            assertEquals(each, s.profile.patrols)
            assertEquals(each, s.nest("old")!!.updates.map { it.id }.toSet().size)
            eventually("the last state is the one saved") { phone.stateOnDisk() == repo.state.value }
        } finally {
            phone.discard()
        }
    }
}

/** A list that runs [onRead] when something starts walking through it. */
private class HookedList(private val inner: List<Nest>, private val onRead: () -> Unit) : List<Nest> by inner {
    override fun iterator(): Iterator<Nest> {
        onRead()
        return inner.iterator()
    }
}

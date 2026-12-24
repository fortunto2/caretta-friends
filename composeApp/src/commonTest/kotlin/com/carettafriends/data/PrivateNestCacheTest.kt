package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.NestUpdate
import com.carettafriends.domain.PhotoRef
import com.carettafriends.domain.PhotoSource
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.Visibility
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Private nests of other volunteers, synced before migration 0011, are hidden and never deleted. */
class PrivateNestCacheTest {
    private val phones = mutableListOf<TestPhone>()

    @AfterTest
    fun discard() = phones.forEach { it.discard() }

    private fun private(id: String) = crawl(id, id).copy(visibility = Visibility.PRIVATE)

    /** Open the app on [state] and let one whole sync through. "synced" is the last nest to arrive. */
    private suspend fun synced(state: AppState, cloud: FakeCloud = FakeCloud(listOf(crawl("synced", "S"))), uid: String? = "test-user"): Pair<TestPhone, CarettaRepository> {
        val phone = TestPhone(cloud, uid).also { phones += it }
        phone.install(state)
        val repo = phone.launch()
        cloud.online.complete(Unit)
        eventually("sync merged") { repo.state.value.nests.any { it.id == "synced" } }
        return phone to repo
    }

    private fun CarettaRepository.shown() = state.value.nests.map { it.id }.filter { it != "synced" }
    private fun CarettaRepository.hidden() = state.value.hiddenNests.map { it.id }

    @Test
    fun a_private_nest_of_someone_else_is_hidden_and_stays_on_disk() = runBlocking {
        val (phone, repo) = synced(installedState(listOf(private("theirs"), crawl("public", "P"))))
        assertEquals(listOf("public"), repo.shown())
        eventually("it is still in the file") { phone.stateOnDisk()?.hiddenNests?.map { it.id } == listOf("theirs") }
    }

    @Test
    fun one_the_server_still_sends_is_hidden_too() = runBlocking {
        val (_, repo) = synced(installedState(), FakeCloud(listOf(private("theirs"), crawl("synced", "S"))))
        assertEquals(emptyList(), repo.shown())
        assertEquals(listOf("theirs"), repo.hidden())
    }

    @Test
    fun whatever_may_be_ours_stays_visible() = runBlocking {
        val taken = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "caretta-${newUuid()}.jpg"
        FileSystem.SYSTEM.write(taken) { writeUtf8("x") }
        fun entry(author: String?) = listOf(NestUpdate("u", UpdateKind.COMMENT, authorUserId = author))
        val ours = listOf(
            private("mine").copy(foundByUserId = "test-user"),
            private("unknown-finder").copy(foundByUserId = null),
            private("photographed-here").copy(photos = listOf(PhotoRef("ph", PhotoSource.CAMERA, localUri = taken.toString()))),
            private("observed").copy(updates = entry("test-user")),
            private("observed-before-any-uid").copy(updates = entry(null)),
            private("observed-under-a-lost-uid").copy(updates = entry("lost-uid")),
            private("signed-with-our-name").copy(foundBy = "Tester"),
        )
        val (_, repo) = synced(installedState(ours))
        FileSystem.SYSTEM.delete(taken)
        assertEquals(ours.map { it.id }, repo.shown())
    }

    @Test
    fun without_an_account_nothing_is_hidden() = runBlocking {
        val state = installedState(listOf(private("whose?")))
        val (_, repo) = synced(state.copy(profile = state.profile.copy(userId = "earlier-me")), uid = null)
        assertEquals(listOf("whose?"), repo.shown())
    }

    @Test
    fun before_the_first_sync_nothing_is_hidden() = runBlocking {
        val phone = TestPhone().also { phones += it }
        phone.install(installedState(listOf(private("whose?"))))
        assertEquals(listOf("whose?"), phone.launch().shown())
    }

    @Test
    fun our_own_unsent_nest_under_a_lost_uid_is_sent_and_stays_visible() = runBlocking {
        val unsent = private("unsent").copy(foundByUserId = "lost-uid")
        val (_, repo) = synced(installedState(listOf(unsent)), FakeCloud(listOf(crawl("synced", "S")), free = setOf("unsent")))
        assertEquals(listOf("unsent"), repo.shown())
    }

    @Test
    fun a_nest_hidden_by_mistake_comes_back() = runBlocking {
        val state = installedState().copy(
            hiddenNests = listOf(private("unsent"), private("mine").copy(foundByUserId = "test-user"), private("theirs")),
        )
        val (_, repo) = synced(state, FakeCloud(listOf(crawl("synced", "S")), free = setOf("unsent")))
        assertEquals(setOf("unsent", "mine"), repo.shown().toSet())
        assertEquals(listOf("theirs"), repo.hidden())
    }

    @Test
    fun the_uid_an_older_version_noted_is_not_forgotten() = runBlocking {
        val state = installedState(listOf(private("mine").copy(foundByUserId = "earlier-me")))
        val (_, repo) = synced(state.copy(profile = state.profile.copy(userId = "earlier-me")))
        assertEquals(listOf("mine"), repo.shown())
        assertTrue("earlier-me" in repo.state.value.myUserIds)
    }
}

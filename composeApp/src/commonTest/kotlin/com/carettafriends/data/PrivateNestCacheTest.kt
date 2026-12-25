package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.NestUpdate
import com.carettafriends.domain.PhotoRef
import com.carettafriends.domain.PhotoSource
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.Visibility
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okio.FileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Somebody else's private nests the server has and, since 0011, doesn't show us. */
private val CLOSED = setOf("theirs", "old-version")

/** Private nests of other volunteers, synced before migration 0011, are hidden and never deleted. */
class PrivateNestCacheTest {
    private val phones = mutableListOf<TestPhone>()

    @AfterTest
    fun discard() = phones.forEach { it.discard() }

    private fun private(id: String) = crawl(id, id).copy(visibility = Visibility.PRIVATE)

    /** Open the app on [state] and let one whole sync through. "synced" is the last nest to arrive. */
    private suspend fun synced(
        state: AppState,
        cloud: FakeCloud = FakeCloud(listOf(crawl("synced", "S")), closed = CLOSED),
        uid: String? = "test-user",
        renewed: String? = uid,
    ): Pair<TestPhone, CarettaRepository> {
        val phone = TestPhone(cloud, uid, renewed).also { phones += it }
        phone.install(state)
        val repo = phone.launch()
        cloud.online.complete(Unit)
        eventually("sync merged") { repo.state.value.nests.any { it.id == "synced" } }
        return phone to repo
    }

    private fun entry(uid: String?, name: String = "you") = listOf(NestUpdate("u", UpdateKind.COMMENT, author = name, authorUserId = uid))

    private fun CarettaRepository.shown() = state.value.nests.map { it.id }.filter { it != "synced" }
    private fun CarettaRepository.hidden() = state.value.hiddenNests.map { it.id }

    @Test
    fun a_private_nest_of_someone_else_is_hidden_and_stays_on_disk() = runBlocking {
        val (phone, repo) = synced(installedState(listOf(private("theirs"), crawl("public", "P"))))
        assertEquals(listOf("public"), repo.shown())
        eventually("it is still in the file") { phone.stateOnDisk()?.hiddenNests?.map { it.id } == listOf("theirs") }
    }

    @Test
    fun it_is_hidden_even_if_its_finder_had_no_uid_when_recording() = runBlocking {
        val theirs = private("theirs").copy(foundBy = "Someone", updates = entry(null, "Someone"))
        val nameless = NestUpdate("found", UpdateKind.FOUND)   // as versions before 2026-08 wrote it
        val old = private("old-version").copy(foundBy = "Someone", updates = listOf(nameless))
        val (_, repo) = synced(installedState(listOf(theirs, old)))
        assertEquals(listOf("theirs", "old-version"), repo.hidden())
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
        val ours = listOf(
            private("mine").copy(foundByUserId = "test-user"),
            private("unknown-finder").copy(foundByUserId = null),
            private("photographed-here").copy(photos = listOf(PhotoRef("ph", PhotoSource.CAMERA, localUri = taken.toString()))),
            private("observed").copy(updates = entry("test-user")),
            private("observed-before-any-uid").copy(updates = entry(null, "Our earlier name")),
            private("observed-in-an-old-version").copy(foundBy = "Someone", updates = entry(null)),
            private("observed-under-a-lost-uid").copy(updates = entry("lost-uid")),
            private("signed-with-our-name").copy(foundBy = "Tester"),
        )
        val (_, repo) = synced(installedState(ours))
        FileSystem.SYSTEM.delete(taken)
        assertEquals(ours.map { it.id }, repo.shown())
    }

    @Test
    fun without_an_account_nothing_is_hidden() = runBlocking {
        val state = installedState(listOf(private("whose?"))).copy(hiddenNests = listOf(private("theirs")))
        val (_, repo) = synced(state.copy(profile = state.profile.copy(userId = "earlier-me")), uid = null)
        assertEquals(listOf("whose?"), repo.shown())
        assertEquals(listOf("theirs"), repo.hidden())   // and nothing hidden is shown again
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
        val (_, repo) = synced(installedState(listOf(unsent)), FakeCloud(listOf(crawl("synced", "S")), closed = CLOSED))
        assertEquals(listOf("unsent"), repo.shown())
    }

    @Test
    fun a_nest_hidden_by_mistake_comes_back() = runBlocking {
        val state = installedState().copy(
            hiddenNests = listOf(private("unsent"), private("mine").copy(foundByUserId = "test-user"), private("theirs")),
        )
        val (_, repo) = synced(state, FakeCloud(listOf(crawl("synced", "S")), closed = CLOSED))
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

    @Test
    fun a_uid_replaced_at_start_is_noted_first() = runBlocking {
        val state = installedState(listOf(private("mine").copy(foundByUserId = "expired")))
        val (_, repo) = synced(state, uid = "expired", renewed = "test-user")
        assertEquals(listOf("mine"), repo.shown())
    }

    @Test
    fun the_uid_a_nest_is_recorded_under_is_noted_with_it() = runBlocking {
        val (phone, repo) = synced(installedState())
        phone.auth.uid = "changed-meanwhile"
        repo.recordCrawl()
        assertTrue("changed-meanwhile" in repo.state.value.myUserIds)
    }

    @Test
    fun a_hidden_nest_keeps_its_code_to_itself() = runBlocking {
        val (_, repo) = synced(installedState().copy(hiddenNests = listOf(private("theirs").copy(code = "GZP-7"))))
        val id = repo.recordCrawl()
        assertEquals("GZP-8", repo.state.value.nest(id!!)?.code)
    }

    @Test
    fun a_hidden_nest_retired_by_an_admin_is_gone() = runBlocking {
        val cloud = FakeCloud(listOf(crawl("synced", "S")), gone = setOf("theirs"))
        val (_, repo) = synced(installedState().copy(hiddenNests = listOf(private("theirs"))), cloud)
        assertEquals(emptyList(), repo.hidden())
    }

    @Test
    fun a_file_from_an_earlier_version_still_loads() = runBlocking {
        val phone = TestPhone().also { phones += it }
        val old = testJson.encodeToString(installedState(listOf(crawl("public", "P")))).replace("\"hiddenNests\":[],", "")
        assertTrue("hiddenNests" !in old)
        FileSystem.SYSTEM.write(phone.dir / INSTALLED_STATE_FILE) { writeUtf8(old) }
        assertEquals(listOf("public"), phone.launch().shown())
    }
}

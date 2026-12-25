package com.carettafriends.data

import com.carettafriends.content.appStrings
import com.carettafriends.domain.MarkerType
import com.carettafriends.domain.PhotoRef
import com.carettafriends.domain.PhotoSource
import com.carettafriends.domain.SimpleMarker
import com.carettafriends.domain.Unsent
import com.carettafriends.domain.UpdateKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okio.FileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What is recorded without signal goes up when the signal is back, and only an answer counts as sent. */
class SyncRetryTest {
    private val phone = TestPhone()
    private val noSignal: (String) -> PushResult = { error("no connection") }

    @AfterTest
    fun discard() = phone.discard()

    @Test
    fun captures_made_without_signal_go_up_in_the_same_session() = runBlocking<Unit> {
        phone.install(installedState())
        phone.cloud.answer = noSignal
        val repo = phone.launch(networkRetryMs = 20)
        val nests = List(3) { assertNotNull(repo.recordCrawl()) }
        val marker = assertNotNull(repo.addSimpleMarker(MarkerType.TRASH, TEST_POINT, ""))
        val patrol = assertNotNull(repo.addPatrol("osm-1", 1000, emptyList(), 60))
        repo.publishPatrol(patrol)
        eventually("the phone notes on disk what is not sent") {
            phone.stateOnDisk()?.waiting?.let {
                it.nests.keys == nests.toSet() && it.markers == setOf(marker) && it.patrols == setOf(patrol)
            } == true
        }

        phone.cloud.answer = { PushResult.SENT }
        eventually("nothing waits any more") { phone.stateOnDisk()?.waiting == Unsent() }
        assertEquals(nests, phone.cloud.nestPushes.value.map { it.id })
        assertTrue(phone.cloud.tried.value.containsAll(listOf(marker, patrol)))
    }

    @Test
    fun coming_back_to_the_app_does_not_wait_for_the_timer() = runBlocking<Unit> {
        phone.install(installedState())
        phone.cloud.answer = noSignal
        val repo = phone.launch()
        val id = assertNotNull(repo.recordCrawl())
        eventually("the first try fails") { phone.cloud.tried.value.isNotEmpty() }
        delay(100)

        phone.cloud.answer = { PushResult.SENT }
        delay(200)
        assertTrue(id in repo.state.value.waiting.nests)
        repo.onForeground()
        eventually("it is sent") { repo.state.value.waiting.nests.isEmpty() }
    }

    @Test
    fun an_app_closed_before_the_signal_came_back_sends_it_next_time_and_once() = runBlocking<Unit> {
        phone.install(installedState())
        val id = assertNotNull(phone.launch(FakeCloud().also { it.answer = noSignal }).recordCrawl())

        phone.launch()
        eventually("the next launch sends it") { phone.stateOnDisk()?.waiting?.nests?.isEmpty() == true }
        assertEquals(listOf(id), phone.cloud.nestPushes.value.map { it.id })

        val third = FakeCloud()
        val repo = phone.launch(third)
        repo.addSimpleMarker(MarkerType.TRASH, TEST_POINT, "")
        eventually("the third launch sends what is new") { repo.state.value.waiting.markers.isEmpty() }
        assertEquals(emptyList(), third.nestPushes.value, "a nest nobody changed was sent again")
    }

    /** The picture follows by itself, and one that storage refuses isn't sent over and over. */
    @Test
    fun a_photo_taken_without_signal_follows_its_record() = runBlocking<Unit> {
        phone.install(installedState())
        val shot = phone.dir / "nest_1.jpg"
        val odd = phone.dir / "nest_2.jpg"
        listOf(shot, odd).forEach { FileSystem.SYSTEM.write(it) { writeUtf8("a picture $it") } }
        val signal = MutableStateFlow(false)
        val uploads = MutableStateFlow<List<String>>(emptyList())
        val repo = phone.launch(networkRetryMs = 20, photos = object : PhotoStorage {
            override suspend fun upload(path: String, bytes: ByteArray): String? {
                if (!signal.value) error("no connection")
                uploads.update { it + path }
                return path.takeUnless { odd.name in bytes.decodeToString() }
            }
            override suspend fun download(path: String): ByteArray? = null
        })
        val id = assertNotNull(repo.recordCrawl(shot))
        assertNotNull(repo.recordCrawl(odd))
        val recordedAt = repo.state.value.nest(id)?.updatedAtMillis
        delay(100)
        signal.value = true
        eventually("the others learn where the picture is") {
            phone.cloud.nestPushes.value.any { it.id == id && it.photos.single().remotePath != null }
        }
        assertEquals(recordedAt, repo.state.value.nest(id)?.updatedAtMillis, "the phone passes for the later editor")
        eventually("both were offered") { uploads.value.size == 2 }
        repo.onForeground()
        delay(200)
        assertEquals(2, uploads.value.size)
    }

    /** iOS gives the app another directory with every update; the record still names the old one. */
    @Test
    fun a_photo_is_still_found_after_an_update_moved_the_app() = runBlocking<Unit> {
        val moved = PhotoRef("ph", PhotoSource.GALLERY, localUri = "/before/the/update/nest_1.jpg")
        val old = installedState(listOf(crawl("n", "GZP-1", ME).copy(photos = listOf(moved))))
        phone.install(old.copy(profile = old.profile.copy(userId = ME)))
        FileSystem.SYSTEM.write(phone.dir / "nest_1.jpg") { writeUtf8("a picture") }
        val uploaded = MutableStateFlow<String?>(null)
        phone.launch(photos = object : PhotoStorage {
            override suspend fun upload(path: String, bytes: ByteArray): String? {
                uploaded.value = bytes.decodeToString()
                return path
            }
            override suspend fun download(path: String): ByteArray? = null
        })
        eventually("the picture is sent") { uploaded.value == "a picture" }
    }

    /** One record the server won't take must neither count as sent, nor block the rest, nor be asked
     *  about over and over. */
    @Test
    fun a_refused_record_stays_listed_and_out_of_the_way() = runBlocking<Unit> {
        phone.install(installedState())
        phone.cloud.answer = noSignal
        val repo = phone.launch(networkRetryMs = 20)
        val bad = assertNotNull(repo.recordCrawl())
        val busy = assertNotNull(repo.recordCrawl())
        val good = assertNotNull(repo.recordCrawl())
        val badMarker = assertNotNull(repo.addSimpleMarker(MarkerType.TRASH, TEST_POINT, ""))

        phone.cloud.answer = { if (it == bad || it == badMarker) PushResult.REFUSED else if (it == busy) throw CloudBusy("HTTP 503") else PushResult.SENT }
        eventually("the good one is sent") { good !in repo.state.value.waiting.nests }
        delay(300)
        assertEquals(setOf(bad, busy), repo.state.value.waiting.nests.keys)
        assertEquals(setOf(badMarker), repo.state.value.waiting.markers)
        val s = repo.state.value
        assertEquals(listOf(true, false), listOf(bad, busy).map { s.isRefused(s.nest(it)!!) }, "\"keeps trying\" is true of one only")
        val asked = phone.cloud.tried.value.dropWhile { it != good }.drop(1)
        assertTrue(bad !in asked, "the refused record was sent again and again")
        assertTrue(busy in asked, "a server that was busy was not asked again")
    }

    /** 1.0.7 kept no track of what was sent, so its records have to be offered once more. */
    @Test
    fun an_install_from_the_store_keeps_everything_and_offers_what_is_its_own() = runBlocking<Unit> {
        val old = installedState(listOf(crawl("mine", "GZP-1", ME), crawl("theirs", "GZP-2"), crawl("unsigned", "GZP-3", null)))
            .let { it.copy(profile = it.profile.copy(userId = ME)) }
        val file = testJson.encodeToString(old)
        FileSystem.SYSTEM.write(phone.dir / INSTALLED_STATE_FILE) { writeUtf8(file.replace(",\"unsent\":null", "").also { check(it != file) }) }

        val repo = phone.launch()
        assertEquals(listOf("mine", "theirs", "unsigned"), repo.state.value.nests.map { it.id })
        eventually("its own are confirmed") { repo.state.value.waiting.nests.isEmpty() }
        assertEquals(setOf("mine", "unsigned"), phone.cloud.nestPushes.value.map { it.id }.toSet())
    }

    @Test
    fun an_edit_made_while_the_record_is_on_its_way_is_sent_too() = runBlocking<Unit> {
        phone.install(installedState(listOf(crawl("old", "GZP-7", ME))))
        lateinit var repo: CarettaRepository
        phone.cloud.answer = {
            if (it == "old" && repo.state.value.nest("old")!!.updates.size == 1) {
                runBlocking { repo.addUpdate("old", UpdateKind.OBSERVATION, "second") }
            }
            PushResult.SENT
        }
        repo = phone.launch()
        repo.addUpdate("old", UpdateKind.OBSERVATION, "first")
        eventually("both arrive") { phone.cloud.nestPushes.value.lastOrNull()?.updates?.map { it.body } == listOf("first", "second") }
        eventually("nothing waits") { repo.state.value.waiting.nests.isEmpty() }
    }

    @Test
    fun only_a_success_status_counts_as_sent() = runBlocking<Unit> {
        var status = 201
        val cloud = SupabaseCloud(FakeAuth(), FakeServer { status to if (status == 200) "[]" else "" })
        val marker = SimpleMarker("m", MarkerType.TRASH, TEST_POINT)
        assertEquals(PushResult.SENT, cloud.pushMarker(marker, ME))
        for (refused in listOf(400, 403, 409)) {
            status = refused
            assertEquals(PushResult.REFUSED, cloud.pushMarker(marker, ME), "HTTP $refused")
        }
        for (later in listOf(401, 408, 429, 500, 503)) {
            status = later
            assertFailsWith<CloudBusy>("HTTP $later") { cloud.pushMarker(marker, ME) }
            assertFailsWith<CloudBusy>("HTTP $later") { cloud.pullNests() }
        }
        status = 200
        assertEquals(emptyList(), cloud.pullNests())
    }

    @Test
    fun the_waiting_message_exists_in_every_language() {
        assertEquals(6, listOf("en", "ru", "tr").map { appStrings(it) }.flatMap { listOf(it.notSentYet, it.notAccepted) }.toSet().size)
    }
}

package com.carettafriends.data

import io.ktor.client.HttpClient
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What of a photo leaves the phone. One character is one byte. */
class ShareableImageTest {
    private fun file(text: String) = ByteArray(text.length) { text[it].code.toByte() }
    private fun segment(marker: Int, body: String) = "\u00FF${marker.toChar()}\u0000${(body.length + 2).toChar()}$body"

    private val start = "\u00FF\u00D8"
    private val scan = segment(0xDA, "..") + "1\u00FF\u00002\u00FF\u00D33"
    private val end = "\u00FF\u00D9"
    private val table = segment(0xDB, "table")
    private val exif = segment(0xE1, "place")

    private fun assertShared(expected: String, original: String) =
        assertEquals(file(expected).toList(), stripImageMetadata(file(original))?.toList())

    @Test
    fun a_jpeg_keeps_what_draws_it_and_nothing_else() {
        val kept = segment(0xE0, "JFIF.") + segment(0xE2, "ICC_PROFILE.") + segment(0xEE, "Adobe.") + table
        val secret = listOf(0xE1, 0xE2, 0xE3, 0xEB, 0xED, 0xEF, 0xFE).joinToString("") { segment(it, "place") }
        // Tables between scans: a progressive picture. After its end: a motion photo's video.
        assertShared(
            expected = start + kept + scan + table + scan + end,
            original = start + exif + kept + secret + "\u00FF" + scan + exif + table + scan + end + "place",
        )
    }

    @Test
    fun a_jpeg_cut_short_is_shared_as_far_as_it_goes() = assertShared(start + scan + end, start + exif + scan + "\u00FF")

    @Test
    fun a_file_that_cannot_be_followed_is_not_passed_on() {
        listOf(
            "", start, start + end, start + "place" + scan + end, start + "\u00FF\u00E1\u00FF\u00FFplace",
            "\u0000\u0000\u0000\u0010ftypheicplace",
        ).forEach { assertNull(stripImageMetadata(file(it)), it) }
    }

    @Test
    fun another_format_is_saved_anew_or_stays_on_the_phone() {
        val heic = file("\u0000\u0000\u0000\u0010ftypheicplace")
        assertEquals(file(start + scan + end).toList(), shareableImage(heic) { file(start + exif + scan + end) }?.toList())
        assertNull(shareableImage(heic) { null })
        assertNull(shareableImage(heic) { heic })
    }

    @Test
    fun what_is_sent_is_the_clean_copy() = runBlocking<Unit> {
        val sent = mutableListOf<List<Byte>>()
        val storage = R2PhotoStorage(SignedIn, HttpClient(FakeServer { request ->
            sent += (request.body as OutgoingContent.ByteArrayContent).bytes().toList()
            201 to "{}"
        }))
        assertEquals("me/nest/photo.jpg", storage.upload("me/nest/photo.jpg", file(start + exif + scan + end)))
        // Neither a JPEG nor anything the phone can open.
        assertNull(storage.upload("me/nest/other.jpg", file("place")))
        assertEquals(listOf(file(start + scan + end).toList()), sent)
    }

    private object SignedIn : AuthBackend {
        override suspend fun ensureSession(): AuthSession? = null
        override fun currentUserId() = "me"
        override suspend fun accessToken() = "token"
        override fun currentEmail(): String? = null
        override suspend fun linkEmail(email: String, password: String) = AuthOutcome(false)
        override suspend fun signInEmail(email: String, password: String) = AuthOutcome(false)
        override suspend fun deleteAccount() = AuthOutcome(false)
        override fun clearSession() = Unit
    }
}

package com.carettafriends.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okio.FileSystem
import okio.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The uid owns every nest on the server: whatever goes wrong on the way, it is not swapped for a new one. */
class AuthSessionTest {
    private val dir: Path = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "caretta-auth-${newUuid()}")
        .also { FileSystem.SYSTEM.createDirectories(it) }
    private val store = FileStore(FileSystem.SYSTEM) { dir }
    private val asked = mutableListOf<String>()

    /** What the server answers to a refresh; null is no connection. */
    private var refresh: Pair<Int, String>? = null

    @AfterTest
    fun discard() = FileSystem.SYSTEM.deleteRecursively(dir)

    /** A phone whose stored access token expired long ago. */
    private fun phone(anonymous: Boolean = true, installed: Boolean = true): SupabaseAuth {
        if (installed) {
            val old = AuthSession("old", "refresh-1", 1, "uid-1", anonymous, if (anonymous) null else "a@example.com")
            store.writeText("caretta_auth.json", testJson.encodeToString(old))
        }
        return SupabaseAuth(store, FakeServer { request ->
            val path = request.url.encodedPath
            asked += path.substringAfterLast('/')
            delay(20)
            if (path.endsWith("/signup")) 200 to session("uid-new", "refresh-new", anonymous = true)
            else refresh ?: error("no connection")
        })
    }

    private fun session(uid: String, token: String, anonymous: Boolean) =
        """{"access_token":"access-$token","refresh_token":"$token","expires_in":3600,
            "user":{"id":"$uid","is_anonymous":$anonymous}}"""

    @Test
    fun a_refresh_that_fails_for_now_keeps_the_identity() = runBlocking<Unit> {
        val auth = phone()
        listOf(
            null,
            503 to "",
            429 to """{"code":429,"error_code":"over_request_rate_limit","msg":"Too many requests"}""",
            400 to "<html>hotel wi-fi</html>",
            200 to "{}",
        ).forEach { answer ->
            refresh = answer
            assertNull(auth.ensureSession(), "answer $answer")
            assertNull(auth.accessToken())
            assertEquals("uid-1", auth.currentUserId(), "answer $answer replaced the identity")
        }
        assertFalse("signup" in asked)

        refresh = 200 to session("uid-1", "refresh-2", anonymous = true)
        assertEquals("access-refresh-2", auth.accessToken())
        assertEquals("uid-1", SupabaseAuth(store).currentUserId(), "the refreshed session was not stored")
    }

    @Test
    fun callers_at_the_same_moment_spend_the_refresh_token_once() = runBlocking<Unit> {
        refresh = 200 to session("uid-1", "refresh-2", anonymous = true)
        val auth = phone()
        assertEquals(setOf<String?>("access-refresh-2"), List(8) { async { auth.accessToken() } }.awaitAll().toSet())
        assertEquals(listOf("token"), asked)
    }

    private val dead = 400 to """{"code":400,"error_code":"refresh_token_not_found","msg":"Invalid Refresh Token"}"""

    @Test
    fun an_email_account_that_was_signed_out_asks_its_owner_to_sign_in() = runBlocking<Unit> {
        refresh = dead
        val auth = phone(anonymous = false)
        assertEquals("a@example.com", auth.currentEmail())
        assertNull(auth.ensureSession())
        assertNull(auth.ensureSession())
        assertEquals("uid-1", auth.currentUserId())
        assertNull(auth.currentEmail(), "the profile would go on saying it is signed in")
        assertEquals(listOf("token"), asked, "asked again with a token that will never work")
    }

    @Test
    fun a_new_identity_is_made_only_where_there_is_none_to_keep() = runBlocking<Unit> {
        assertEquals("uid-new", assertNotNull(phone(installed = false).ensureSession()).userId)
        assertEquals(listOf("signup"), asked)

        // An anonymous user the server has forgotten: nobody can ever sign in to it again.
        refresh = dead
        assertEquals("uid-new", assertNotNull(phone().ensureSession()).userId)
    }
}

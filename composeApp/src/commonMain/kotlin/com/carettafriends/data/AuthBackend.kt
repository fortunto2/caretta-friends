package com.carettafriends.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.datetime.Clock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Supabase Auth behind an interface. Auth stays Supabase permanently (even when data/storage move
 * to Cloudflare). Implemented over the GoTrue REST API via ktor — NOT supabase-kt — so it lives in
 * commonMain without the Kotlin-2.3 ABI trap that blocks the iOS Native target.
 *
 * V1: anonymous sign-in (each device gets a real auth user + stable uid = owner_id, so writes are
 * attributable and RLS-scoped from day one, with zero login friction). V2: "Sign in with Google"
 * via native per-platform OAuth upgrades the same anonymous user to a verified identity.
 */
interface AuthBackend {
    /** Ensure a session exists (anonymous sign-in on first run). Best-effort; returns null offline / if disabled. */
    suspend fun ensureSession(): AuthSession?

    /** Current user id (= owner_id for RLS + attribution), or null if never signed in. */
    fun currentUserId(): String?

    /** A fresh access token (refreshes when near expiry); null if no session / cannot refresh offline. */
    suspend fun accessToken(): String?

    /** The signed-in email, or null while still anonymous. */
    fun currentEmail(): String?

    /** Convert the current anonymous user into a permanent email account — SAME uid, so all the
     *  volunteer's nests & impact are preserved. (Confirmation email may be required by the project.) */
    suspend fun linkEmail(email: String, password: String): AuthOutcome

    /** Sign in an existing email account (returning volunteer on a new phone) — switches to their uid. */
    suspend fun signInEmail(email: String, password: String): AuthOutcome

    /**
     * Permanently delete the signed-in account — required by App Store guideline 5.1.1(v) for any
     * app that lets people create one.
     *
     * Field records (nests, markers, patrols) are NOT destroyed: the `delete_account()` SQL function
     * detaches them (owner_id → null) and takes the name and uid out of them, so the shared map keeps
     * the observation while the person behind it is erased. See
     * supabase/migrations/0012_anonymous_after_deletion.sql.
     */
    suspend fun deleteAccount(): AuthOutcome

    /** Drop the local session without touching the server (used after the account is gone). */
    fun clearSession()
}

/** Result of an auth action for the UI (ok, or a human-readable error). */
data class AuthOutcome(val ok: Boolean, val error: String? = null)

/** Persisted auth session (okio auth.json). */
@Serializable
data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,      // epoch seconds
    val userId: String,
    val isAnonymous: Boolean = true,
    val email: String? = null,
)

// GoTrue wire formats (subset).
@Serializable
private data class GoTrueSession(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_at") val expiresAt: Long = 0,
    @SerialName("expires_in") val expiresIn: Long = 3600,
    val user: GoTrueUser? = null,
)

@Serializable
private data class GoTrueUser(
    val id: String = "",
    @SerialName("is_anonymous") val isAnonymous: Boolean = false,
    val email: String? = null,
    @SerialName("new_email") val newEmail: String? = null,
)

@Serializable
private data class GoTrueError(
    val msg: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
    val message: String? = null,
)

private const val AUTH_FILE = "caretta_auth.json"
private const val REFRESH_SKEW_SEC = 60L // refresh a minute before expiry

/** GoTrue (Supabase Auth) REST implementation of [AuthBackend]. */
class SupabaseAuth : AuthBackend {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val authBase = SupabaseConfig.URL.trimEnd('/') + "/auth/v1"
    private val http = HttpClient {
        install(ContentNegotiation) { json(json) }
    }

    private var session: AuthSession? = loadSession()

    private fun loadSession(): AuthSession? =
        LocalStore.readText(AUTH_FILE)?.let { runCatching { json.decodeFromString<AuthSession>(it) }.getOrNull() }

    private fun saveSession(s: AuthSession) {
        session = s
        runCatching { LocalStore.writeText(AUTH_FILE, json.encodeToString(AuthSession.serializer(), s)) }
    }

    private fun nowSec(): Long = Clock.System.now().epochSeconds

    private fun GoTrueSession.toSession(): AuthSession? {
        val uid = user?.id?.takeIf { it.isNotBlank() } ?: return null
        if (accessToken.isBlank() || refreshToken.isBlank()) return null
        val exp = if (expiresAt > 0) expiresAt else nowSec() + expiresIn
        // Supabase returns email:"" (blank, not null) for anonymous users → treat blank as "no email".
        val mail = user.email?.takeIf { it.isNotBlank() } ?: user.newEmail?.takeIf { it.isNotBlank() }
        return AuthSession(accessToken, refreshToken, exp, uid, user.isAnonymous, mail)
    }

    private fun parseError(body: String, fallback: String = "Something went wrong"): String {
        val e = runCatching { json.decodeFromString<GoTrueError>(body) }.getOrNull()
        return (e?.msg ?: e?.errorDescription ?: e?.message ?: fallback).replaceFirstChar { it.uppercase() }
    }

    override fun currentUserId(): String? = session?.userId

    override fun currentEmail(): String? = session?.email?.takeIf { it.isNotBlank() }

    override suspend fun linkEmail(email: String, password: String): AuthOutcome {
        val s = ensureSession() ?: return AuthOutcome(false, "You're offline — try again later")
        val resp = http.put("$authBase/user") {
            header("apikey", SupabaseConfig.ANON_KEY)
            header("Authorization", "Bearer ${s.accessToken}")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("email", email); put("password", password) })
        }
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) return AuthOutcome(false, parseError(text, "Couldn't save your account"))
        // Same uid & token stay valid — just mark the session as a linked email account.
        saveSession(s.copy(isAnonymous = false, email = email))
        return AuthOutcome(true)
    }

    override suspend fun signInEmail(email: String, password: String): AuthOutcome {
        val resp = http.post("$authBase/token?grant_type=password") {
            header("apikey", SupabaseConfig.ANON_KEY)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("email", email); put("password", password) })
        }
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) return AuthOutcome(false, parseError(text, "Invalid email or password"))
        val sess = runCatching { json.decodeFromString<GoTrueSession>(text) }.getOrNull()?.toSession()
            ?: return AuthOutcome(false, "Invalid email or password")
        saveSession(sess)
        return AuthOutcome(true)
    }

    override suspend fun deleteAccount(): AuthOutcome {
        // NOT ensureSession(): that signs in a NEW anonymous user when the stored session can't be
        // refreshed, and we would delete that throwaway account, report success, and leave the
        // volunteer's real one — with their email — standing on the server.
        val s = existingSession()
            ?: return AuthOutcome(false, "Please sign in again before deleting your account")
        val resp = http.post("${SupabaseConfig.URL.trimEnd('/')}/rest/v1/rpc/delete_account") {
            header("apikey", SupabaseConfig.ANON_KEY)
            header("Authorization", "Bearer ${s.accessToken}")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { })
        }
        if (!resp.status.isSuccess()) {
            return AuthOutcome(false, parseError(resp.bodyAsText(), "Couldn't delete your account"))
        }
        clearSession()
        return AuthOutcome(true)
    }

    override fun clearSession() {
        session = null
        runCatching { LocalStore.delete(AUTH_FILE) }
    }

    /** The session we already have, refreshed if stale — never a brand-new anonymous one. */
    private suspend fun existingSession(): AuthSession? {
        val current = session ?: return null
        if (current.expiresAt - nowSec() > REFRESH_SKEW_SEC) return current
        return runCatching { refresh(current.refreshToken) }.getOrNull()
    }

    override suspend fun ensureSession(): AuthSession? {
        session?.let { if (it.expiresAt - nowSec() > REFRESH_SKEW_SEC) return it }
        // Have a session but it is (nearly) expired → try refresh; else anonymous sign-in.
        session?.let { runCatching { refresh(it.refreshToken) }.getOrNull()?.let { s -> return s } }
        return runCatching { signInAnonymously() }.getOrNull()
    }

    override suspend fun accessToken(): String? = ensureSession()?.accessToken

    private suspend fun signInAnonymously(): AuthSession? {
        val resp: GoTrueSession = http.post("$authBase/signup") {
            header("apikey", SupabaseConfig.ANON_KEY)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { }) // empty body = anonymous user (requires anonymous sign-ins enabled)
        }.body()
        return resp.toSession()?.also { saveSession(it) }
    }

    private suspend fun refresh(refreshToken: String): AuthSession? {
        val resp: GoTrueSession = http.post("$authBase/token?grant_type=refresh_token") {
            header("apikey", SupabaseConfig.ANON_KEY)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("refresh_token", refreshToken) })
        }.body()
        return resp.toSession()?.also { saveSession(it) }
    }
}

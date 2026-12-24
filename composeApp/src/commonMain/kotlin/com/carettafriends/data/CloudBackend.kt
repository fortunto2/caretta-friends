package com.carettafriends.data

import com.carettafriends.domain.Beach
import com.carettafriends.domain.Community
import com.carettafriends.domain.Nest
import com.carettafriends.domain.Patrol
import com.carettafriends.domain.SimpleMarker
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Cloud sync backend behind an interface so the DB/storage layer can be swapped later
 * (Supabase now → Cloudflare later) without touching the app. Auth stays on Supabase.
 *
 * Relational (hybrid) model: community → beach are relational parents; nest/marker/patrol are
 * aggregate roots with FOREIGN KEYS to their parents. The nest timeline (updates/excavation/temps)
 * stays in the JSONB payload (one aggregate = one document). To keep FK sync safe, parents are
 * pushed BEFORE children (see [CloudSync]) and every write can be repeated safely.
 *
 * Every call throws when the server can't be reached or can't answer now ([CloudBusy]); a normal
 * return is its answer.
 */
interface CloudBackend {
    suspend fun pushCommunity(community: Community): PushResult
    /** Beaches, markers and patrols never change once made: one the server already has is left alone. */
    suspend fun pushBeach(beach: Beach): PushResult
    suspend fun pushNest(nest: Nest, communityId: String, ownerId: String): PushResult
    suspend fun pushMarker(marker: SimpleMarker, ownerId: String): PushResult
    suspend fun pushPatrol(patrol: Patrol, ownerId: String): PushResult
    suspend fun pullBeaches(): List<Beach>
    suspend fun pullNests(): List<Nest>
    suspend fun pullMarkers(): List<SimpleMarker>
    suspend fun pullDeletedIds(table: String): Set<String>
}

/** The server's answer to a record. */
enum class PushResult {
    SENT,

    /** It will not take this record as it is: somebody else's row, or data it rejects. */
    REFUSED,
}

/** No answer worth acting on: no session, a rate limit, a server error. The same request may work later. */
class CloudBusy(message: String) : Exception(message)

/** Did the server do it? False: it refused, and asking again won't help. Throws [CloudBusy] otherwise. */
internal fun HttpResponse.accepted(): Boolean = when (status.value) {
    in 200..299 -> true
    in 300..399, 401, 408, 425, 429, in 500..599 -> throw CloudBusy("HTTP ${status.value}")
    else -> false
}

@Serializable
private data class IdRow(val id: String)

private val cloudJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
private data class CommunityRow(
    val id: String,
    val slug: String,
    val name: String,
    val tagline: String,
    @SerialName("website_url") val websiteUrl: String,
    @SerialName("whatsapp_url") val whatsappUrl: String,
    @SerialName("instagram_url") val instagramUrl: String,
    val payload: JsonElement,
)

@Serializable
private data class BeachRow(
    val id: String,
    @SerialName("community_id") val communityId: String,
    val name: String,
    val city: String,
    val lat: Double,
    val lng: Double,
    @SerialName("leader_name") val leaderName: String? = null,
    @SerialName("leader_avatar") val leaderAvatar: String = "🐢",
    val payload: JsonElement,
)

@Serializable
private data class NestRow(
    val id: String,
    val code: String,
    @SerialName("beach_id") val beachId: String,
    @SerialName("community_id") val communityId: String? = null,
    @SerialName("owner_id") val ownerId: String? = null,
    val lat: Double,
    val lng: Double,
    val species: String,
    @SerialName("is_nest") val isNest: Boolean,
    val confidence: String,
    val status: String,
    @SerialName("found_date") val foundDate: String,
    @SerialName("created_by") val createdBy: String,
    val payload: JsonElement,
)

@Serializable
private data class MarkerRow(
    val id: String,
    val type: String,
    @SerialName("beach_id") val beachId: String? = null,
    @SerialName("owner_id") val ownerId: String? = null,
    val lat: Double,
    val lng: Double,
    val note: String,
    val payload: JsonElement,
)

@Serializable
private data class PatrolRow(
    val id: String,
    @SerialName("beach_id") val beachId: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("distance_m") val distanceM: Int,
    @SerialName("by_name") val byName: String,
    val payload: JsonElement,
)

/**
 * PostgREST-over-ktor implementation of [CloudBackend]. No supabase-kt: raw REST keeps the client
 * backend-agnostic (swap [base] + headers for Cloudflare later) and avoids the supabase-kt/Kotlin
 * ABI coupling that blocks the iOS Native target. Auth (V2) stays Supabase, layered separately.
 */
class SupabaseCloud internal constructor(
    private val auth: AuthBackend,
    engine: HttpClientEngine? = null,
) : CloudBackend {
    private val base = SupabaseConfig.URL.trimEnd('/') + "/rest/v1"
    private val http = httpClient(engine) {
        install(ContentNegotiation) { json(cloudJson) }
        install(DefaultRequest) { header("apikey", SupabaseConfig.ANON_KEY) }
    }

    /** The volunteer's own token. The anon key alone may do nothing here (0003): without a session a
     *  read would come back empty and look like an answer. */
    private suspend fun bearer(): String = "Bearer ${auth.accessToken() ?: throw CloudBusy("no session")}"

    /** POST a row array. An existing row with this primary key is overwritten, or kept with [keep]. */
    private suspend inline fun <reified T> push(table: String, row: T, keep: Boolean = false): PushResult {
        val taken = http.post("$base/$table") {
            header("Authorization", bearer())
            header("Prefer", "resolution=${if (keep) "ignore" else "merge"}-duplicates,return=minimal")
            contentType(ContentType.Application.Json)
            setBody(listOf(row))
        }.accepted()
        return if (taken) PushResult.SENT else PushResult.REFUSED
    }

    private suspend inline fun <reified T> select(query: String): List<T> {
        val response = http.get("$base/$query") { header("Authorization", bearer()) }
        return if (response.accepted()) response.body() else throw CloudBusy("HTTP ${response.status.value}")
    }

    /**
     * The ids an admin has retired, so a deletion reaches the phones that already hold the record.
     *
     * Volunteers can't delete anything (0005 removed the policy), which is deliberate — but it also
     * meant an admin clearing a bogus nest only cleared it for people who hadn't synced it yet.
     * Everyone else kept it on their map forever, because the merge is a union.
     */
    override suspend fun pullDeletedIds(table: String): Set<String> =
        select<IdRow>("$table?select=id&deleted_at=not.is.null").mapTo(mutableSetOf()) { it.id }

    /** PostgREST select of live rows only (soft-deleted tombstones filtered server-side). */
    private suspend inline fun <reified T> selectLive(table: String): List<T> =
        select("$table?select=*&deleted_at=is.null")

    override suspend fun pushCommunity(community: Community): PushResult =
        push(
            "community",
            CommunityRow(
                id = community.id,
                slug = community.id,
                name = community.name,
                tagline = community.tagline,
                websiteUrl = community.websiteUrl,
                whatsappUrl = community.whatsappUrl,
                instagramUrl = community.instagramUrl,
                payload = cloudJson.encodeToJsonElement(Community.serializer(), community),
            ),
        )

    override suspend fun pushBeach(beach: Beach): PushResult =
        push(
            "beach",
            BeachRow(
                id = beach.id,
                communityId = beach.communityId,
                name = beach.name,
                city = beach.city,
                lat = beach.center.lat,
                lng = beach.center.lng,
                leaderName = beach.leaderName,
                leaderAvatar = beach.leaderAvatar,
                payload = cloudJson.encodeToJsonElement(Beach.serializer(), beach),
            ),
            keep = true,
        )

    override suspend fun pushNest(nest: Nest, communityId: String, ownerId: String): PushResult =
        push(
            "nests",
            NestRow(
                id = nest.id,
                code = nest.code,
                beachId = nest.beachId,
                communityId = communityId,
                ownerId = ownerId,
                lat = nest.point.lat,
                lng = nest.point.lng,
                species = nest.species.name,
                isNest = nest.isNest,
                confidence = nest.confidence.name,
                status = nest.status.name,
                foundDate = nest.foundDate.toString(),
                createdBy = nest.foundBy,
                payload = cloudJson.encodeToJsonElement(Nest.serializer(), nest),
            ),
        )

    override suspend fun pushMarker(marker: SimpleMarker, ownerId: String): PushResult =
        push(
            "markers",
            MarkerRow(
                id = marker.id,
                type = marker.type.name,
                beachId = marker.beachId,
                ownerId = ownerId,
                lat = marker.point.lat,
                lng = marker.point.lng,
                note = marker.note,
                payload = cloudJson.encodeToJsonElement(SimpleMarker.serializer(), marker),
            ),
            keep = true,
        )

    override suspend fun pushPatrol(patrol: Patrol, ownerId: String): PushResult =
        push(
            "patrols",
            PatrolRow(
                id = patrol.id,
                beachId = patrol.beachId,
                ownerId = ownerId,
                distanceM = patrol.distanceMeters,
                byName = patrol.by,
                payload = cloudJson.encodeToJsonElement(Patrol.serializer(), patrol),
            ),
            keep = true,
        )

    override suspend fun pullBeaches(): List<Beach> =
        selectLive<BeachRow>("beach")
            .mapNotNull { runCatching { cloudJson.decodeFromJsonElement(Beach.serializer(), it.payload) }.getOrNull() }

    /** The row's `owner_id` is the authoritative "who logged this" — it's set server-side from the
     *  JWT and exists for every nest ever synced, including the ones recorded before the client
     *  started stamping [Nest.foundByUserId]. Lift it onto the aggregate so "my nests" works on
     *  historic data instead of guessing from display names. */
    override suspend fun pullNests(): List<Nest> =
        selectLive<NestRow>("nests").mapNotNull { row ->
            runCatching { cloudJson.decodeFromJsonElement(Nest.serializer(), row.payload) }.getOrNull()
                ?.let { it.copy(foundByUserId = row.ownerId ?: it.foundByUserId) }
        }

    override suspend fun pullMarkers(): List<SimpleMarker> =
        selectLive<MarkerRow>("markers")
            .mapNotNull { runCatching { cloudJson.decodeFromJsonElement(SimpleMarker.serializer(), it.payload) }.getOrNull() }
}

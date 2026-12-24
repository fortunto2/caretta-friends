package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Beach
import com.carettafriends.domain.Community
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.LocationSource
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.Patrol
import com.carettafriends.domain.Profile
import com.carettafriends.domain.ProtectionLevel
import com.carettafriends.domain.SimpleMarker
import com.carettafriends.domain.Visibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path

/** The name every install in the stores already uses: changing it would lose their records. */
internal const val INSTALLED_STATE_FILE = "caretta_state_v2.json"

internal val testJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** A synthetic spot, far from any real beach. */
internal val TEST_POINT = GeoPoint(1.234567, 2.345678)

/** One phone: a private directory and a repository with no network behind it. */
internal class TestPhone(val cloud: FakeCloud = FakeCloud(), uid: String? = "test-user", renewed: String? = uid) {
    val auth = FakeAuth(uid, renewed)
    val dir: Path = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "caretta-${newUuid()}")
        .also { FileSystem.SYSTEM.createDirectories(it) }
    val disk = FaultyFileSystem(FileSystem.SYSTEM)
    private val store = FileStore(disk) { dir }

    fun install(state: AppState) = FileSystem.SYSTEM.write(dir / INSTALLED_STATE_FILE) {
        writeUtf8(testJson.encodeToString(state))
    }

    /** Open the app and let its start-up sync run as far as the network. */
    suspend fun launch(): CarettaRepository {
        val repo = CarettaRepository(
            store = store,
            auth = auth,
            cloud = cloud,
            photos = NoPhotos,
            airQuality = null,
            track = { _, _ -> },
        )
        cloud.reached.await()
        return repo
    }

    /** What the next launch would load. Retried: a save running right now may be between renames. */
    suspend fun stateOnDisk(): AppState? {
        repeat(50) {
            store.readText(INSTALLED_STATE_FILE)
                ?.let { runCatching { testJson.decodeFromString<AppState>(it) }.getOrNull() }
                ?.let { return it }
            delay(10)
        }
        return null
    }

    fun files(): Map<String, String> = FileSystem.SYSTEM.list(dir)
        .associate { it.name to runCatching { FileSystem.SYSTEM.read(it) { readUtf8() } }.getOrDefault("") }

    /** Best effort: the repository has no off switch and may be saving into the directory right now. */
    fun discard() {
        runCatching { FileSystem.SYSTEM.deleteRecursively(dir) }
    }
}

/** A state whose beaches and shoreline are fresh, so start-up has no reason to ask OpenStreetMap. */
internal fun installedState(nests: List<Nest> = emptyList()): AppState = AppState(
    community = seedCommunity(),
    beaches = listOf(
        Beach("osm-1", seedCommunity().id, "Test Beach", "Test", TEST_POINT, polygon = listOf(TEST_POINT)),
    ),
    nests = nests,
    markers = emptyList(),
    patrols = emptyList(),
    facts = emptyList(),
    guide = emptyList(),
    badges = emptyList(),
    profile = Profile(displayName = "Tester", nameSet = true, languageExplicit = true),
    beachesSyncedAt = kotlinx.datetime.Clock.System.now().toEpochMilliseconds(),
    shoreline = listOf(listOf(TEST_POINT)),
)

/** A false crawl, so nothing asks the weather service about it. */
internal fun crawl(id: String, code: String): Nest = Nest(
    id = id, code = code, beachId = "osm-1", point = TEST_POINT, isNest = false,
    foundDate = today(), status = NestStatus.FALSE_CRAWL, foundByUserId = "someone-else",
)

internal suspend fun CarettaRepository.recordCrawl(): String? = addNest(
    point = TEST_POINT,
    beachId = "osm-1",
    isNest = false,
    exposure = null,
    protection = ProtectionLevel.NONE,
    clutchSizeEst = null,
    hasPhoto = false,
    locationSource = LocationSource.NONE,
    visibility = Visibility.PUBLIC,
)

internal suspend fun eventually(what: String, check: suspend () -> Boolean) = try {
    withTimeout(30_000) { while (!check()) delay(10) }
} catch (e: kotlinx.coroutines.TimeoutCancellationException) {
    throw AssertionError("never happened: $what")
}

/** Remembers what was pushed; pulls wait until [online] is completed. A pushed nest whose id is in
 *  [free] has no owner on the server yet, so it becomes ours and is sent back. */
internal class FakeCloud(
    private val remoteNests: List<Nest> = emptyList(),
    private val free: Set<String> = emptySet(),
    private val gone: Set<String> = emptySet(),
) : CloudBackend {
    private val claimed = MutableStateFlow(emptyList<Nest>())
    val online = CompletableDeferred<Unit>()
    val reached = CompletableDeferred<Unit>()
    val pushedNests = CompletableDeferred<Nest>()

    override suspend fun pushCommunity(community: Community) = Unit
    override suspend fun pushBeach(beach: Beach) = Unit
    override suspend fun pushNest(nest: Nest, communityId: String, ownerId: String?) {
        pushedNests.complete(nest)
        if (nest.id in free) claimed.update { it + nest.copy(foundByUserId = ownerId) }
    }
    override suspend fun pushMarker(marker: SimpleMarker, ownerId: String?) = Unit
    override suspend fun pushPatrol(patrol: Patrol, ownerId: String?) = Unit
    override suspend fun pullBeaches(): List<Beach> {
        reached.complete(Unit)
        online.await()
        return emptyList()
    }
    override suspend fun pullNests(): List<Nest> = remoteNests + claimed.value
    override suspend fun pullMarkers(): List<SimpleMarker> = emptyList()
    override suspend fun pullDeletedIds(table: String): Set<String> = gone
}

/** Signed in as [uid]; [renewed] is who we are once a session has been asked for. */
internal class FakeAuth(var uid: String?, private val renewed: String?) : AuthBackend {
    private var asked = false
    override suspend fun ensureSession(): AuthSession? {
        if (!asked) uid = renewed
        asked = true
        return null
    }
    override fun currentUserId(): String? = uid
    override suspend fun accessToken(): String? = null
    override fun currentEmail(): String? = null
    override suspend fun linkEmail(email: String, password: String) = AuthOutcome(false)
    override suspend fun signInEmail(email: String, password: String) = AuthOutcome(false)
    override suspend fun deleteAccount() = AuthOutcome(true)
    override fun clearSession() = Unit
}

private object NoPhotos : PhotoStorage {
    override suspend fun upload(path: String, bytes: ByteArray): String? = null
    override suspend fun download(path: String): ByteArray? = null
}

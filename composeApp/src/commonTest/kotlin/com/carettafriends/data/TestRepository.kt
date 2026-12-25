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
import com.carettafriends.domain.ProtectedArea
import com.carettafriends.domain.ProtectionLevel
import com.carettafriends.domain.SimpleMarker
import com.carettafriends.domain.Visibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import kotlin.concurrent.Volatile

/** The name every install in the stores already uses: changing it would lose their records. */
internal const val INSTALLED_STATE_FILE = "caretta_state_v2.json"

internal val testJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** A synthetic spot, far from any real beach. */
internal val TEST_POINT = GeoPoint(1.234567, 2.345678)

/** One phone: a private directory and a repository with no network behind it. */
internal class TestPhone(val cloud: FakeCloud = FakeCloud(), uid: String? = ME, renewed: String? = uid) {
    val auth = FakeAuth(uid, renewed)
    val dir: Path = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "caretta-${newUuid()}")
        .also { FileSystem.SYSTEM.createDirectories(it) }
    val disk = FaultyFileSystem(FileSystem.SYSTEM)
    private val store = FileStore(disk) { dir }

    fun install(state: AppState) = FileSystem.SYSTEM.write(dir / INSTALLED_STATE_FILE) {
        writeUtf8(testJson.encodeToString(state))
    }

    /** Open the app and let its start-up sync run as far as the network. By default it doesn't get
     *  round to trying again within a test. */
    suspend fun launch(
        cloud: FakeCloud = this.cloud,
        networkRetryMs: Long = 3_600_000,
        photos: PhotoStorage = NoPhotos,
        map: ShoreMap = NoMap,
    ): CarettaRepository {
        val repo = CarettaRepository(
            store = store,
            auth = auth,
            cloud = cloud,
            photos = photos,
            airQuality = null,
            beachDiscovery = map,
            networkRetryMs = networkRetryMs,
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

/** The uid the phone under test is signed in with. */
internal const val ME = "test-user"

/** A false crawl, so nothing asks the weather service about it. */
internal fun crawl(id: String, code: String, owner: String? = "someone-else"): Nest = Nest(
    id = id, code = code, beachId = "osm-1", point = TEST_POINT, isNest = false,
    foundDate = today(), status = NestStatus.FALSE_CRAWL, foundByUserId = owner,
)

internal suspend fun CarettaRepository.recordCrawl(
    photo: Path? = null,
    foundDate: LocalDate? = today(),
    point: GeoPoint = TEST_POINT,
    locationSource: LocationSource = LocationSource.NONE,
    onShore: Boolean = true,
): String? = addNest(
    point = point,
    beachId = "osm-1",
    isNest = false,
    exposure = null,
    protection = ProtectionLevel.NONE,
    clutchSizeEst = null,
    hasPhoto = photo != null,
    photoPath = photo?.toString(),
    locationSource = locationSource,
    visibility = Visibility.PUBLIC,
    foundDate = foundDate,
    onShore = onShore,
)

internal suspend fun eventually(what: String, check: suspend () -> Boolean) = try {
    withTimeout(30_000) { while (!check()) delay(10) }
} catch (e: kotlinx.coroutines.TimeoutCancellationException) {
    throw AssertionError("never happened: $what")
}

/** The server: keeps the nests it was given, each write a new revision, and remembers every write. A
 *  row takes changes from its owner only, and like the real one it doesn't say that this was the reason.
 *  Pulls wait until [online] is completed. [closed] are nests it has and doesn't show us, [gone] the
 *  ones an admin retired. */
internal class FakeCloud(
    private val remoteNests: List<Nest> = emptyList(),
    private val closed: Set<String> = emptySet(),
    private val gone: Set<String> = emptySet(),
) : CloudBackend {
    /** Nests written to it, on top of [remoteNests]. */
    val nests = MutableStateFlow<Map<String, ServerNest>>(emptyMap())

    /** Write without asking, as another phone does, or a version up to 1.0.7. */
    fun put(nest: Nest) = nests.update { all ->
        all + (nest.id to ServerNest(nest, nest.foundByUserId, "r" + ((all[nest.id]?.revision?.drop(1)?.toInt() ?: 0) + 1)))
    }

    val online = CompletableDeferred<Unit>()
    val reached = CompletableDeferred<Unit>()
    val pushedNests = CompletableDeferred<Nest>()

    /** Every nest that arrived, in order, and the id of every write that was tried. */
    val nestPushes = MutableStateFlow<List<Nest>>(emptyList())
    val tried = MutableStateFlow<List<String>>(emptyList())

    /** What becomes of a write. A throw is no connection. */
    @Volatile
    var answer: (id: String) -> PushResult = { PushResult.SENT }

    private fun write(id: String): PushResult {
        tried.update { it + id }
        return answer(id)
    }

    override suspend fun pushCommunity(community: Community) = PushResult.SENT
    override suspend fun pushBeach(beach: Beach) = write(beach.id)
    override suspend fun pullNest(id: String): ServerNest? =
        nests.value[id] ?: remoteNests.firstOrNull { it.id == id }?.let { ServerNest(it, it.foundByUserId, "r0") }

    override suspend fun pushNest(nest: Nest, communityId: String, ownerId: String, revision: String?): PushResult {
        val result = write(nest.id)
        if (result != PushResult.SENT) return result
        val there = pullNest(nest.id)
        if (nest.id in closed) return PushResult.STALE
        if (there?.revision != revision || there != null && there.ownerId != ownerId) return PushResult.STALE
        put(nest)
        nestPushes.update { it + nest }
        pushedNests.complete(nest)
        return result
    }
    override suspend fun pushMarker(marker: SimpleMarker, ownerId: String) = write(marker.id)
    override suspend fun pushPatrol(patrol: Patrol, ownerId: String) = write(patrol.id)
    override suspend fun pullBeaches(): List<Beach> {
        reached.complete(Unit)
        online.await()
        return emptyList()
    }
    /** Pulls end in a server error. */
    @Volatile
    var failing = false
    val pulls = MutableStateFlow(0)

    override suspend fun pullNests(): List<Nest> {
        pulls.update { it + 1 }
        if (failing) throw CloudBusy("HTTP 503")
        return remoteNests.filter { it.id !in nests.value } + nests.value.values.map { it.nest }
    }
    override suspend fun pullMarkers(): List<SimpleMarker> = emptyList()
    override suspend fun pullDeletedIds(table: String): Set<String> = gone
}

/** Signed in as [uid]; [renewed] is who we are once a session has been asked for. */
internal class FakeAuth(var uid: String? = ME, private val renewed: String? = uid) : AuthBackend {
    private var asked = false
    override suspend fun ensureSession(): AuthSession? {
        if (!asked) uid = renewed
        asked = true
        return uid?.let { AuthSession("access", "refresh", Long.MAX_VALUE, it) }
    }
    override fun currentUserId(): String? = uid
    override suspend fun accessToken(): String = "access"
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

/** OpenStreetMap out of reach, as on a beach without a signal. */
private object NoMap : ShoreMap {
    override suspend fun nearby(lat: Double, lng: Double, radiusM: Int, communityId: String, areas: List<ProtectedArea>): List<Beach> =
        error("no connection")
    override suspend fun coastlineNear(lat: Double, lng: Double, radiusM: Int): List<List<GeoPoint>> = error("no connection")
}

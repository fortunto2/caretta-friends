package com.carettafriends.data

import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.coarse
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Median PM2.5 / PM10 (µg/m³) for an area, plus how many sensors contributed. */
data class AirSample(val pm25: Double, val pm10: Double, val sensors: Int)

/** The user's Air Signal comfort read: merged PM2.5 (sensors + model fallback) + a 0–100 index +
 *  extra environmental signals (waves / fire / UV / wind / temp) for the tap-to-expand panel. */
data class ComfortSample(val pm25: Double?, val comfort: Int, val signals: List<com.carettafriends.domain.AirSignal>)

/**
 * Pulls open citizen air-quality data from **Sensor.Community** (the same free source the user's Air
 * Signal / airq project uses — Gazipaşa is sensor 77955). No API key. Supplementary layer: returns
 * null where no sensors exist nearby, so it never blocks the app.
 *
 * It is asked about where the volunteer stands, which may be beside a nest, so only the [coarse] place is sent.
 *
 * P2 / SDS_P2 = PM2.5, P1 / SDS_P1 = PM10. Values ≤0 or >500 are dropped; we take the median.
 */
class AirQualityService(
    private val http: HttpClient = HttpClient {
        install(HttpTimeout) {
            requestTimeoutMillis = 20_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 15_000
        }
    },
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The user's deployed Air Signal comfort index (merged sensors + model, 0–100) for a point.
     *  Primary source — more robust than raw sensors (falls back to a model when sensors are offline). */
    suspend fun comfort(lat: Double, lng: Double): ComfortSample? = runCatching {
        val cell = coarse(GeoPoint(lat, lng))
        val url = "https://air.miralinka.com/api/comfort?lat=${cell.lat}&lon=${cell.lng}"
        val body = http.get(url) { header("User-Agent", "caretta-app/1.0") }.bodyAsText()
        val resp = json.decodeFromString<ComfortResp>(body)
        val total = resp.total ?: return@runCatching null
        val sc = resp.scores
        val pm = sc?.air?.value
            ?.substringAfter("PM2.5:", "")?.trim()
            ?.takeWhile { it.isDigit() || it == '.' }?.toDoubleOrNull()
        val signals = buildList {
            sc?.temperature?.value?.let { add(com.carettafriends.domain.AirSignal("🌡️", "Temperature", it)) }
            sc?.sea?.value?.let { add(com.carettafriends.domain.AirSignal("🌊", "Sea", it)) }
            sc?.wind?.value?.let { add(com.carettafriends.domain.AirSignal("💨", "Wind", it)) }
            sc?.uv?.value?.let { add(com.carettafriends.domain.AirSignal("☀️", "UV", it)) }
            sc?.fire?.value?.let { add(com.carettafriends.domain.AirSignal("🔥", "Fire", it)) }
        }
        ComfortSample(pm25 = pm, comfort = total, signals = signals)
    }.getOrNull()

    /** Nearest sensors within [radiusKm] of (lat,lng), aggregated to a median reading. */
    suspend fun near(lat: Double, lng: Double, radiusKm: Int = 15): AirSample? = runCatching {
        val cell = coarse(GeoPoint(lat, lng))
        val url = "https://data.sensor.community/airrohr/v1/filter/area=${cell.lat},${cell.lng},$radiusKm"
        val body = http.get(url) { header("User-Agent", "caretta-app/1.0") }.bodyAsText()
        val rows = json.decodeFromString<List<ScRow>>(body)
        val pm25 = mutableListOf<Double>()
        val pm10 = mutableListOf<Double>()
        val sensorIds = mutableSetOf<Long>()
        for (r in rows) {
            var got = false
            for (v in r.sensordatavalues) {
                val x = v.value.toDoubleOrNull() ?: continue
                if (x <= 0.0 || x > 500.0) continue
                when (v.value_type) {
                    "P2", "SDS_P2" -> { pm25.add(x); got = true }
                    "P1", "SDS_P1" -> { pm10.add(x); got = true }
                }
            }
            if (got) r.sensor?.id?.let { sensorIds.add(it) }
        }
        if (pm25.isEmpty() && pm10.isEmpty()) return@runCatching null
        AirSample(pm25 = median(pm25), pm10 = median(pm10), sensors = sensorIds.size)
    }.getOrNull()

    private fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return 0.0
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }
}

@Serializable
private data class ScRow(
    val sensor: ScSensor? = null,
    val sensordatavalues: List<ScValue> = emptyList(),
)

@Serializable
private data class ScSensor(val id: Long = 0)

@Serializable
private data class ScValue(val value_type: String = "", val value: String = "")

@Serializable
private data class ComfortResp(val total: Int? = null, val scores: ComfortScores? = null)

@Serializable
private data class ComfortScores(
    val air: ComfortMetric? = null,
    val temperature: ComfortMetric? = null,
    val wind: ComfortMetric? = null,
    val uv: ComfortMetric? = null,
    val sea: ComfortMetric? = null,
    val fire: ComfortMetric? = null,
)

@Serializable
private data class ComfortMetric(val score: Int? = null, val value: String = "")

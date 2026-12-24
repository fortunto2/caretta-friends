package com.carettafriends.data

import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI

/** The other end of the wire: [answer] gives a status and a JSON body, or throws to be unreachable. */
internal class FakeServer(
    private val answer: suspend (HttpRequestData) -> Pair<Int, String>,
) : HttpClientEngineBase("fake") {
    override val config = HttpClientEngineConfig()

    @OptIn(InternalAPI::class)
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val (status, body) = answer(data)
        return HttpResponseData(
            HttpStatusCode.fromValue(status),
            GMTDate(),
            headersOf(HttpHeaders.ContentType, "application/json"),
            HttpProtocolVersion.HTTP_1_1,
            ByteReadChannel(body),
            callContext(),
        )
    }
}

internal val HttpRequestData.text: String get() = (body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

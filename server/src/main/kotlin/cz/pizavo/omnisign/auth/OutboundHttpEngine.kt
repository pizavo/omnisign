package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.data.repository.OutboundHttpClient
import cz.pizavo.omnisign.data.repository.OutboundHttpRequest
import io.ktor.client.call.UnsupportedContentTypeException
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.engine.mergeHeaders
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headers
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/**
 * The Ktor client engine that sends the requests to the identity providers with an [OutboundHttpClient], and so
 * through the server's outbound proxy by the same rules as every other online request.
 *
 * Ktor's own engines do not share those rules. CIO, which this one stands in for, knows no login of a proxy, and none
 * of them withholds a login the proxy has refused or says in an error that it was the proxy that failed.
 *
 * It keeps to the timeouts of the [HttpTimeout][io.ktor.client.plugins.HttpTimeout] plugin. When the time for the
 * whole request runs out while the proxy still has to answer, the request fails with the
 * [OutboundProxyException][cz.pizavo.omnisign.data.repository.OutboundProxyException] that says so, rather than with
 * Ktor's exception, which names the provider's URL.
 *
 * Bodies are held in memory, both ways: the server sends its providers short forms and gets short JSON documents.
 *
 * @param client Sends the requests.
 */
@OptIn(InternalAPI::class)
class OutboundHttpEngine(private val client: OutboundHttpClient) : HttpClientEngineBase("omnisign-outbound") {

    override val config = HttpClientEngineConfig()

    override val supportedCapabilities = setOf(HttpTimeoutCapability)

    /**
     * Where the calls block a thread each. They have threads of their own, so that calls held up by a slow provider
     * cannot keep Ktor from running the timeouts that end them.
     */
    private val calls = Dispatchers.IO.limitedParallelism(MAX_CALLS)

    /**
     * Send the request and wait for the whole answer. The call runs outside this coroutine: a name lookup cannot be
     * ended, and a cancelled request must not wait for one.
     */
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val sentAt = GMTDate()
        val call = client.newCall(data.toOutboundRequest())
        val exchange = async(calls) { call.execute() }
        val answer = try {
            exchange.await()
        } catch (e: CancellationException) {
            val proxyFailure = call.cancel()
            throw if (proxyFailure != null && e.meansTimeout()) proxyFailure else e
        }
        return HttpResponseData(
            statusCode = HttpStatusCode(answer.status, answer.reason),
            requestTime = sentAt,
            headers = headers { answer.headers.forEach { (name, value) -> append(name, value) } },
            version = HttpProtocolVersion.HTTP_1_1,
            body = ByteReadChannel(answer.body),
            callContext = callContext(),
        )
    }

    /** Whether the time for the whole request has run out, rather than the caller having gone away. */
    private fun CancellationException.meansTimeout(): Boolean =
        generateSequence<Throwable>(this) { it.cause }.any { it is HttpRequestTimeoutException }

    /**
     * This request as the [OutboundHttpClient] takes it, without the username and password its URL may hold, which
     * the client would refuse and no engine of Ktor sends either.
     */
    private fun HttpRequestData.toOutboundRequest(): OutboundHttpRequest {
        val timeouts = getCapabilityOrNull(HttpTimeoutCapability)
        return OutboundHttpRequest(
            method = method.value,
            url = URLBuilder(url).apply {
                user = null
                password = null
            }.buildString(),
            headers = buildList {
                mergeHeaders(headers, body) { name, value ->
                    if (name != HttpHeaders.ContentLength) add(name to value)
                }
            },
            body = body.bytes(),
            connectTimeoutMillis = timeouts?.connectTimeoutMillis.toTimeout(),
            responseTimeoutMillis = timeouts?.socketTimeoutMillis.toTimeout(),
        )
    }

    /** This time limit of Ktor's as an [OutboundHttpRequest] has it, or the longest there is without one. */
    private fun Long?.toTimeout(): Int = (this ?: Long.MAX_VALUE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /**
     * What this body holds, or `null` for none.
     *
     * @throws UnsupportedContentTypeException For a body that is written piece by piece.
     */
    private fun OutgoingContent.bytes(): ByteArray? = when (this) {
        is OutgoingContent.NoContent -> null
        is OutgoingContent.ByteArrayContent -> bytes()
        is OutgoingContent.ContentWrapper -> delegate().bytes()
        else -> throw UnsupportedContentTypeException(this)
    }

    companion object {
        /** The most calls that run at once; any further ones wait, for as long as their own time allows. */
        private const val MAX_CALLS = 100
    }
}

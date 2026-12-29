package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that no request of a data loader leaves a thread behind. DSS starts up to two of them for each loader, to
 * end a request that takes longer than two minutes, and never ends them. A verifier has loaders of its own for each
 * operation, so a server would collect them until it runs out of memory.
 */
class DataLoaderThreadTest : FunSpec({

	val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
		createContext("/") { exchange ->
			exchange.sendResponseHeaders(200, ANSWER.length.toLong())
			exchange.responseBody.use { it.write(ANSWER.encodeToByteArray()) }
		}
		start()
	}
	afterSpec { server.stop(0) }
	val url = "http://$LOOPBACK:${server.address.port}/a"

	mapOf<String, () -> ByteArray>(
		"a download" to { ProxyAuthDataLoader().get(url) },
		"a CRL" to { RevocationDataLoader(TIMEOUT_MILLIS).get(url) },
		"an OCSP request" to {
			RevocationDataLoader(TIMEOUT_MILLIS, ProxyAuthDataLoader.OCSP_REQUEST).post(url, byteArrayOf(1))
		},
		"a timestamp" to { TimestampDataLoader(ProxyLoginGuard()).post(url, byteArrayOf(1)) },
		"an issuer's certificate" to { AiaDataLoader(TIMEOUT_MILLIS, allowPrivateAddresses = true).get(url) },
		"a request of the sign-in" to {
			val request = OutboundHttpRequest(
				"GET", url, connectTimeoutMillis = TIMEOUT_MILLIS, responseTimeoutMillis = TIMEOUT_MILLIS,
			)
			OutboundHttpClient(null, ProxyLoginGuard()).newCall(request).execute().body
		},
	).forEach { (name, request) ->
		test("$name leaves no thread behind") {
			val group = ThreadGroup(name)
			val answer = CompletableFuture<ByteArray>()

			Thread(group) {
				runCatching(request).fold(answer::complete, answer::completeExceptionally)
			}.start()

			answer.join().decodeToString() shouldBe ANSWER
			eventually(10.seconds) {
				val left = arrayOfNulls<Thread>(group.activeCount() + 1).also { group.enumerate(it) }
				withClue(name) { left.filterNotNull().map { it.name }.shouldBeEmpty() }
			}
		}
	}
})

/** The address the server listens on. */
private const val LOOPBACK = "127.0.0.1"

/** Longer than any answer here takes. */
private const val TIMEOUT_MILLIS = 5_000

/** What the server answers with. */
private const val ANSWER = "ok"

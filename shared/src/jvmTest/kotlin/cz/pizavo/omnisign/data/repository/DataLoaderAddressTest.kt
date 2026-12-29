package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.InetSocketAddress

/**
 * Verifies which addresses the data loaders take. An `http` address works however its scheme is written and with
 * blanks around it, for a download as for a request that is posted. Beyond `http` and `https`, only the loader of
 * the revocation data reads anything, whichever way DSS itself decides about an address. That LDAP and FTP reach
 * their servers is up to [RevocationDataLoaderTest], and which address a trusted list may have to
 * [TrustedSourceRegistryTest].
 *
 * Every address is one of a server on the loopback interface or of a file of the spec's own.
 */
class DataLoaderAddressTest : FunSpec({

	val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
		createContext("/") { exchange ->
			val answer = exchange.requestURI.toString().encodeToByteArray()
			exchange.sendResponseHeaders(200, answer.size.toLong())
			exchange.responseBody.use { it.write(answer) }
		}
		start()
	}
	afterSpec { server.stop(0) }
	val host = "$LOOPBACK:${server.address.port}"
	val file = tempfile().apply { writeText("a file") }
	val fileUrl = file.toURI().toString()

	/** What each loader makes of an address. */
	val loaders: Map<String, (String) -> ByteArray> = mapOf(
		"the plain loader" to { url -> ProxyAuthDataLoader().get(url) },
		"the revocation loader" to { url -> RevocationDataLoader(TIMEOUT_MILLIS).get(url) },
		"the OCSP loader" to { url ->
			RevocationDataLoader(TIMEOUT_MILLIS, ProxyAuthDataLoader.OCSP_REQUEST).post(url, byteArrayOf(1))
		},
		"the timestamp loader" to { url -> TimestampDataLoader(ProxyLoginGuard()).post(url, byteArrayOf(1)) },
		"the issuer loader" to { url -> AiaDataLoader(TIMEOUT_MILLIS, allowPrivateAddresses = true).get(url) },
		"the loader of the sign-in" to { url ->
			val request = OutboundHttpRequest(
				"GET", url, connectTimeoutMillis = TIMEOUT_MILLIS, responseTimeoutMillis = TIMEOUT_MILLIS,
			)
			OutboundHttpClient(null, ProxyLoginGuard()).newCall(request).execute().body
		},
	)

	loaders.forEach { (name, load) ->
		test("$name takes an http address whose scheme has capital letters") {
			listOf("HTTP", "Http").forEach { scheme ->
				withClue(scheme) { load("$scheme://$host/Some.CRL?Key=A").decodeToString() shouldBe "/Some.CRL?Key=A" }
			}
		}
	}

	listOf("the plain loader", "the revocation loader", "the OCSP loader", "the timestamp loader").forEach { name ->
		test("$name takes an http address with blanks around it") {
			listOf(" http://$host/a", "http://$host/a ", "\thttp://$host/a\r\n", " HTTP://$host/a ").forEach { url ->
				withClue("'$url'") { loaders.getValue(name)(url).decodeToString() shouldBe "/a" }
			}
		}
	}

	test("the plain loader reads nothing but http and https") {
		listOf(fileUrl, "ftp://$host/a", "ldap://$host/a", "gopher://$host/a", "//$host/a").forEach { url ->
			withClue(url) {
				shouldThrow<DSSExternalResourceException> { ProxyAuthDataLoader().get(url) }
					.message shouldContain "is not supported"
			}
		}
	}

	test("the loaders of issuers and of the sign-in read no file") {
		listOf("the issuer loader", "the loader of the sign-in").forEach { name ->
			withClue(name) { shouldThrowAny { loaders.getValue(name)(fileUrl) }.toString() shouldNotContain "a file" }
		}
	}

	test("the revocation loader reads a file") {
		loaders.getValue("the revocation loader")(fileUrl).decodeToString() shouldBe "a file"
	}
})

/** The address the server listens on. */
private const val LOOPBACK = "127.0.0.1"

/** Longer than any answer here takes. */
private const val TIMEOUT_MILLIS = 5_000

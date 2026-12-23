package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.DSSException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64

/**
 * Verifies that [DssServiceFactory] logs in to a timestamp server and to a proxy with the exact text of the password,
 * whether it is the one the process was given or the one the credential store keeps, an empty one and one with letters
 * outside ASCII among them.
 *
 * The timestamp server is an HTTP server on the loopback interface, which asks for a login, records the one it gets
 * and refuses it. The proxy's password is read from the settings DSS is given, and the credential store is a mock.
 */
class DssServiceFactoryPasswordTest : FunSpec({

	val passwords = listOf("s3cret", "", " padded ", "Řeřicha €")

	val logins = CopyOnWriteArrayList<String?>()
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/tsa") { exchange ->
			logins += exchange.requestHeaders.getFirst("Authorization")
			exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"TSA\"")
			exchange.sendResponseHeaders(401, -1)
			exchange.close()
		}
		start()
	}
	afterSpec { server.stop(0) }

	/** The logins sent for one timestamp from [config], the first request's `null` left out, as it carries none. */
	fun loginsSentBy(config: TimestampServerConfig, store: CredentialStore): List<String?> {
		logins.clear()
		shouldThrow<DSSException> {
			DssServiceFactory(store).buildTspSource(config).getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
		}
		return logins.drop(1)
	}

	/** The `Authorization` header that sends the username `alice` and [password]. */
	fun basicLogin(password: String) = "Basic ${Base64.encode("alice:$password".encodeToByteArray())}"

	test("the timestamp server gets the exact password, saved or given to the process") {
		val saved = TimestampServerConfig(
			url = "http://127.0.0.1:${server.address.port}/tsa", username = "alice", credentialKey = "tsa-key",
		)
		for (password in passwords) {
			val store = mockk<CredentialStore> {
				every { getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, "tsa-key") } returns password.sensitive()
			}

			withClue(password) {
				loginsSentBy(saved, store) shouldBe listOf(basicLogin(password))
				loginsSentBy(saved.copy(runtimePassword = password.sensitive()), store) shouldBe
					listOf(basicLogin(password))
			}
			verify(exactly = 1) { store.getPassword(any(), any()) }
		}
	}

	test("the proxy gets the exact password, saved or given to the process, an empty one told from none") {
		val key = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice")
		val saved = HttpProxyConfig(host = "proxy.example", port = 3128, username = "alice", credentialKey = key)
		for (password in passwords) {
			val store = mockk<CredentialStore> {
				every { getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, key) } returns password.sensitive()
			}
			val factory = DssServiceFactory(store)

			withClue(password) {
				val withSaved = factory.configureProxy(saved)?.httpProperties
				withSaved?.user shouldBe "alice"
				withSaved?.password?.concatToString() shouldBe password

				val given = saved.copy(runtimePassword = password.sensitive())
				factory.configureProxy(given)?.httpProperties?.password?.concatToString() shouldBe password
			}
			verify(exactly = 1) { store.getPassword(any(), any()) }
		}

		val empty = mockk<CredentialStore> {
			every { getPassword(any(), any()) } returns null
			every { isPersistent } returns true
		}
		DssServiceFactory(empty).configureProxy(saved)?.httpProperties?.user.shouldBeNull()
	}
})

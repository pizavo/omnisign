package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.DSSException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64

/**
 * Verifies that [DssServiceFactory] never sends a stored timestamp server password to a server it was not stored
 * for, whatever key the configuration names it by: it does not even look such a key up, the request carries no
 * login, and one warning says so, without the password. A password stored for the server itself is still sent when
 * the configuration's path or username changed since, and so is one whose key names no server.
 *
 * The timestamp server is an HTTP server on the loopback interface, which asks for a login, records the one it gets
 * and refuses it. The credential store is a mock that has a password for every key it is asked for.
 */
class ForeignTimestampPasswordTest : FunSpec({

	val logins = CopyOnWriteArrayList<String?>()
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			logins += exchange.requestHeaders.getFirst("Authorization")
			exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"TSA\"")
			exchange.sendResponseHeaders(401, -1)
			exchange.close()
		}
		start()
	}
	val port = server.address.port
	val url = "http://127.0.0.1:$port/tsa"
	afterSpec { server.stop(0) }

	/** A credential store that has the password `s3cret` for every key. */
	fun storeWithEveryPassword(): CredentialStore = mockk {
		every { isPersistent } returns true
		every { getPassword(any(), any()) } returns Sensitive("s3cret")
	}

	/** The `Authorization` header of each request for one timestamp from [config], `null` where it has none. */
	fun loginsSentBy(config: TimestampServerConfig, factory: DssServiceFactory): List<String?> {
		logins.clear()
		shouldThrow<DSSException> {
			factory.buildTspSource(config).getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
		}
		return logins.toList()
	}

	/** Run [block] and return the warnings [DssServiceFactory] logged meanwhile. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(DssServiceFactory::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	/** The timestamp server at [url] that [username] logs in to with the password stored under [key]. */
	fun tsa(key: String, username: String = "alice") =
		TimestampServerConfig(url = url, username = username, credentialKey = key)

	test("a key that names another server is never looked up, and the request carries no login") {
		mapOf(
			"another host" to "alice@http://tsa.example:$port/tsa",
			"another port" to "alice@http://127.0.0.1/tsa",
			"https for http" to "alice@https://127.0.0.1:$port/tsa",
			"an e-mail address as the username" to "alice@corp.example@https://tsa.example/tsr",
			"this server in the path of the other's URL" to "alice@https://tsa.example/x@$url",
			"this server in the query of the other's URL" to "alice@https://tsa.example/tsr?next=$url",
			"this server as the user of the other's URL" to "alice@http://127.0.0.1:$port@tsa.example/tsr",
			"another server in the path of this one's URL" to "alice@$url@https://tsa.example/tsr",
			"another server's URL and no username" to "https://tsa.example/tsr",
			"a URL that cannot be read" to "alice@https://tsa_1.example/tsr",
			"a URL after a space" to "alice@ https://tsa.example/tsr",
			"a NUL, which ends the key for the keychain of Windows" to "alice\u0000@$url",
		).forEach { (difference, key) ->
			withClue(difference) {
				val store = storeWithEveryPassword()

				loginsSentBy(tsa(key), DssServiceFactory(store)) shouldBe listOf(null)

				verify(exactly = 0) { store.getPassword(any(), any()) }
			}
		}
	}

	test("a key that names another server is not taken for one of the old form when it is the username too") {
		val store = storeWithEveryPassword()
		val key = "alice@https://tsa.example/tsr"

		loginsSentBy(tsa(key, username = key), DssServiceFactory(store)) shouldBe listOf(null)

		verify(exactly = 0) { store.getPassword(any(), any()) }
	}

	test("a password stored for this server is sent, whatever the path and the username were when it was stored") {
		listOf(
			"alice@$url",
			"alice@http://127.0.0.1:$port/moved?a=b",
			"alice@HTTP://user@127.0.0.1:$port",
			"bob@$url",
			"alice@corp.example@$url",
			"alice@$url?next=https://tsa.example/",
			"alice",
			"alice@corp.example",
			"CORP\\alice",
		).forEach { key ->
			withClue(key) {
				val store = storeWithEveryPassword()

				loginsSentBy(tsa(key), DssServiceFactory(store)) shouldBe
					listOf(null, "Basic ${Base64.encode("alice:s3cret".encodeToByteArray())}")

				verify(exactly = 1) { store.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key) }
			}
		}
	}

	test("one warning for each key and server says that the password is another server's, without naming it") {
		val factory = DssServiceFactory(storeWithEveryPassword())
		val foreign = tsa("alice@https://tsa.example/tsr")

		val first = warningsLoggedDuring { factory.buildTspSource(foreign) }
		val again = warningsLoggedDuring { factory.buildTspSource(foreign) }
		val others = warningsLoggedDuring {
			factory.buildTspSource(foreign.copy(url = "https://other.example/tsa"))
			factory.buildTspSource(foreign.copy(credentialKey = "bob@https://tsa.example/tsr"))
		}

		first.single() shouldContain "$url belongs to another server"
		first.single() shouldContain "'alice'"
		first.single() shouldNotContain "tsa.example"
		first.single() shouldNotContain "s3cret"
		again.shouldBeEmpty()
		others shouldHaveSize 2
	}

	test("each warning about a password shows the server's URL without the credentials in it") {
		val secretUrl = "https://user:secret@host/path?key=token#x"
		val empty = mockk<CredentialStore> {
			every { isPersistent } returns true
			every { getPassword(any(), any()) } returns null
		}
		val factory = DssServiceFactory(empty)
		val server = TimestampServerConfig(url = secretUrl, username = "alice\nWARN")

		val foreign = warningsLoggedDuring {
			factory.buildTspSource(server.copy(credentialKey = "alice@https://tsa.example/tsr"))
		}
		val missing = warningsLoggedDuring { factory.buildTspSource(server.copy(credentialKey = "alice@$secretUrl")) }
		val plain = warningsLoggedDuring { factory.buildTspSource(tsa("alice@$url")) }

		foreign.single() shouldContain "for the timestamp server https://...@host/path?... belongs to another server"
		foreign.single() shouldContain "the password of 'alice\\u000aWARN' for this server"
		missing.single() shouldContain "password is saved for 'alice@https://...@host/path?...' in the credential store"
		plain.single() shouldContain "password is saved for 'alice@$url' in the credential store"
		(foreign + missing).forEach { warning ->
			listOf("secret", "token", "#x").forEach { warning shouldNotContain it }
		}
	}

	test("nothing is looked up nor warned of for a timestamp server without a username, which gets no login") {
		val store = storeWithEveryPassword()
		val factory = DssServiceFactory(store)

		val warnings = warningsLoggedDuring {
			factory.buildTspSource(tsa("alice@https://tsa.example/tsr").copy(username = null))
			factory.buildTspSource(tsa("alice@$url").copy(username = null))
		}

		warnings.shouldBeEmpty()
		verify(exactly = 0) { store.getPassword(any(), any()) }
	}

	test("a password given to the process is sent, whatever key the configuration names, without a warning") {
		val store = storeWithEveryPassword()
		val given = tsa("alice@https://tsa.example/tsr").copy(runtimePassword = Sensitive("given"))

		val warnings = warningsLoggedDuring {
			loginsSentBy(given, DssServiceFactory(store)) shouldBe
				listOf(null, "Basic ${Base64.encode("alice:given".encodeToByteArray())}")
		}

		warnings.shouldBeEmpty()
		verify(exactly = 0) { store.getPassword(any(), any()) }
	}
})

package cz.pizavo.omnisign

import cz.pizavo.omnisign.api.routes.HEALTH_PATH
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.plugins.configureHttpsRedirect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.EngineSSLConnectorConfig
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * Verifies the connector [tlsConnector] adds, through real handshakes with a Netty server on
 * 127.0.0.1: a client that offers a version in [TlsConfig.enabledProtocols] connects with it, and one
 * that offers only another version is refused with a `protocol_version` alert, so the list, not the
 * JVM's defaults, decides which versions the server accepts. Without a server, it also checks that
 * the connector takes the host, port, key alias and both passwords it is given.
 *
 * For direct TLS, [directTlsConnectors] adds a plain HTTP connector on `listen.port` beside it, both on
 * `listen.host`. A server with both redirects a plain request to the same URL on the TLS port, answers
 * the health check over plain HTTP, and serves the request over TLS. A key alias the key store lacks, or a
 * password that does not open the key, is refused while the connectors are added, before the server starts.
 *
 * The server presents the certificate of the end-to-end signer key store, which the client trusts
 * through the test CA that issued it.
 */
class TlsConnectorTest : FunSpec({

	val alias = "key"
	val password = "test1234"
	val keyStore = KeyStore.getInstance("PKCS12").apply {
		TlsConnectorTest::class.java.getResourceAsStream("/e2e/signer.test.p12").use {
			load(it, password.toCharArray())
		}
	}
	val client: SSLContext = SSLContext.getInstance("TLS").apply {
		val anchors = KeyStore.getInstance("PKCS12").apply {
			load(null, null)
			setCertificateEntry("ca", keyStore.getCertificateChain(alias).last())
		}
		val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
		init(null, trust.trustManagers, null)
	}
	val defaults = TlsConfig(keystorePath = "signer.test.p12", keyAlias = alias, port = 0)

	/**
	 * Run [block] with the port of a Netty server whose one connector is the one [tlsConnector] adds
	 * for [tls], and stop the server afterwards.
	 */
	fun withTlsServer(tls: TlsConfig, block: (Int) -> Unit) {
		val server = embeddedServer(
			Netty,
			environment = applicationEnvironment { },
			configure = { tlsConnector(tls, "127.0.0.1", keyStore, Sensitive(password), Sensitive(password)) },
		) { }
		server.start(wait = false)
		try {
			block(runBlocking { server.engine.resolvedConnectors().single().port })
		} finally {
			server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
		}
	}

	/**
	 * Run [block] with the plain and TLS ports of a Netty server whose connectors are the ones
	 * [directTlsConnectors] adds, serving the health check and `/document` behind
	 * [configureHttpsRedirect], and stop the server afterwards.
	 */
	fun withDirectTlsServer(block: (plainPort: Int, tlsPort: Int) -> Unit) {
		val (plainPort, tlsPort) = ServerSocket(0).use { plain ->
			ServerSocket(0).use { secure -> plain.localPort to secure.localPort }
		}
		val listen = ListenConfig(host = "127.0.0.1", port = plainPort)
		val tls = defaults.copy(port = tlsPort)
		val server = embeddedServer(
			Netty,
			environment = applicationEnvironment { },
			configure = { directTlsConnectors(listen, tls, keyStore, Sensitive(password), Sensitive(password)) },
		) {
			configureHttpsRedirect(ServerConfig(listen = listen, tls = tls))
			routing {
				get(HEALTH_PATH) { call.respondText("healthy") }
				get("/document") { call.respondText("served") }
			}
		}
		server.start(wait = false)
		try {
			block(plainPort, tlsPort)
		} finally {
			server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
		}
	}

	/**
	 * Send `GET` [path] as HTTP/1.1 over [socket], and return the status line and the header lines of the
	 * response, each header's name in lower case.
	 */
	fun exchange(socket: Socket, path: String): List<String> = socket.use {
		it.soTimeout = 10_000
		it.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
		val head = it.getInputStream().bufferedReader().readLines().takeWhile { line -> line.isNotEmpty() }
		listOf(head.first()) + head.drop(1).map { line ->
			line.substringBefore(':').lowercase() + ':' + line.substringAfter(':')
		}
	}

	/**
	 * Complete a handshake with the server on [port] from a client that offers only [protocol], and
	 * return the version the two agreed on.
	 */
	fun handshake(port: Int, protocol: String): String =
		(client.socketFactory.createSocket("127.0.0.1", port) as SSLSocket).use { socket ->
			socket.soTimeout = 10_000
			socket.enabledProtocols = arrayOf(protocol)
			socket.startHandshake()
			socket.session.protocol
		}

	test("the connector takes the host, port, key alias and both passwords it is given") {
		val configuration = ApplicationEngine.Configuration().apply {
			tlsConnector(
				defaults.copy(keyAlias = "seal", port = 18_555, enabledProtocols = listOf("TLSv1.3")),
				"192.0.2.7",
				keyStore,
				Sensitive("store-password"),
				Sensitive("key-password"),
			)
		}
		val connector = configuration.connectors.single().shouldBeInstanceOf<EngineSSLConnectorConfig>()
		connector.type shouldBe ConnectorType.HTTPS
		connector.host shouldBe "192.0.2.7"
		connector.port shouldBe 18_555
		connector.keyStore shouldBeSameInstanceAs keyStore
		connector.keyAlias shouldBe "seal"
		connector.keyStorePassword().concatToString() shouldBe "store-password"
		connector.privateKeyPassword().concatToString() shouldBe "key-password"
		connector.enabledProtocols shouldBe listOf("TLSv1.3")
	}

	test("by default the connector accepts a client that offers only TLS 1.3 and one that offers only TLS 1.2") {
		withTlsServer(defaults) { port ->
			handshake(port, "TLSv1.3") shouldBe "TLSv1.3"
			handshake(port, "TLSv1.2") shouldBe "TLSv1.2"
		}
	}

	test("a connector limited to TLS 1.3 refuses a client that offers only TLS 1.2") {
		withTlsServer(defaults.copy(enabledProtocols = listOf("TLSv1.3"))) { port ->
			handshake(port, "TLSv1.3") shouldBe "TLSv1.3"
			shouldThrow<SSLHandshakeException> { handshake(port, "TLSv1.2") }.message shouldContain "protocol_version"
		}
	}

	test("a connector limited to TLS 1.2 refuses a client that offers only TLS 1.3") {
		withTlsServer(defaults.copy(enabledProtocols = listOf("TLSv1.2"))) { port ->
			handshake(port, "TLSv1.2") shouldBe "TLSv1.2"
			shouldThrow<SSLHandshakeException> { handshake(port, "TLSv1.3") }.message shouldContain "protocol_version"
		}
	}

	test("direct TLS adds the TLS connector and a plain HTTP one on listen.port, both bound to listen.host") {
		val configuration = ApplicationEngine.Configuration().apply {
			directTlsConnectors(
				ListenConfig(host = "192.0.2.7", port = 18_081),
				defaults.copy(port = 18_444),
				keyStore,
				Sensitive(password),
				Sensitive(password),
			)
		}
		val (secure, plain) = configuration.connectors.partition { it is EngineSSLConnectorConfig }
		secure.single().host shouldBe "192.0.2.7"
		secure.single().port shouldBe 18_444
		plain.single().type shouldBe ConnectorType.HTTP
		plain.single().host shouldBe "192.0.2.7"
		plain.single().port shouldBe 18_081
	}

	test("direct TLS refuses a tls.keyAlias the key store has no private key under, and names the ones it has") {
		val withCertificate = KeyStore.getInstance("PKCS12").apply {
			load(null, null)
			val key = keyStore.getKey(alias, password.toCharArray())
			setKeyEntry(alias, key, password.toCharArray(), keyStore.getCertificateChain(alias))
			setCertificateEntry("ca", keyStore.getCertificateChain(alias).last())
		}
		listOf("omnisign", "ca").forEach { missing ->
			shouldThrow<IllegalArgumentException> {
				ApplicationEngine.Configuration().directTlsConnectors(
					ListenConfig(host = "127.0.0.1"),
					defaults.copy(keyAlias = missing),
					withCertificate,
					Sensitive(password),
					Sensitive(password),
				)
			}.message shouldBe "tls.keyAlias '$missing' names no private key in tls.keystorePath 'signer.test.p12'. " +
				"The keystore holds these: key."
		}
	}

	test("direct TLS refuses a password that does not open the key, and names the variable that holds it") {
		shouldThrow<IllegalArgumentException> {
			ApplicationEngine.Configuration().directTlsConnectors(
				ListenConfig(host = "127.0.0.1"),
				defaults,
				keyStore,
				Sensitive(password),
				Sensitive("another-password"),
			)
		}.message shouldContain "OMNISIGN_TLS_PRIVATE_KEY_PASSWORD"
	}

	test("the settings of direct TLS are refused before the application module runs") {
		var moduleRan = false

		shouldThrow<IllegalArgumentException> {
			embeddedServer(
				Netty,
				environment = applicationEnvironment { },
				configure = {
					directTlsConnectors(
						ListenConfig(host = "127.0.0.1", port = 0),
						defaults.copy(keyAlias = "omnisign"),
						keyStore,
						Sensitive(password),
						Sensitive(password),
					)
				},
			) { moduleRan = true }.start(wait = false)
		}

		moduleRan shouldBe false
	}

	test("direct TLS redirects plain HTTP on listen.port to the TLS port, except the health check") {
		withDirectTlsServer { plainPort, tlsPort ->
			val redirect = exchange(Socket("127.0.0.1", plainPort), "/document?page=2")
			redirect.first() shouldBe "HTTP/1.1 301 Moved Permanently"
			redirect shouldContain "location: https://127.0.0.1:$tlsPort/document?page=2"
			exchange(Socket("127.0.0.1", plainPort), HEALTH_PATH).first() shouldBe "HTTP/1.1 200 OK"
			val secure = client.socketFactory.createSocket("127.0.0.1", tlsPort)
			exchange(secure, "/document").first() shouldBe "HTTP/1.1 200 OK"
		}
	}
})

package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.directTlsConnectors
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.ktor.server.application.Application
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import kotlinx.coroutines.withTimeout
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SSLContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Run [application] on Netty behind the connectors the server opens for direct TLS ([directTlsConnectors]), on free
 * ports of 127.0.0.1, and run [block] with the port of the TLS one, for [timeout] at most. Stop the server afterwards.
 *
 * The server shows the certificate of the end-to-end signer key store.
 *
 * @param configure Changes the engine's configuration further.
 */
suspend fun withTlsTestServer(
	application: Application.() -> Unit,
	configure: NettyApplicationEngine.Configuration.() -> Unit = {},
	timeout: Duration = 60.seconds,
	block: suspend (tlsPort: Int) -> Unit,
) {
	val password = "test1234".sensitive()
	val tls = TlsConfig(keystorePath = "signer.test.p12", keyAlias = "key", port = 0)
	val keyStore = KeyStore.getInstance("PKCS12").apply {
		Http2TestClient::class.java.getResourceAsStream("/e2e/signer.test.p12").use {
			load(it, password.value.toCharArray())
		}
	}
	val server = embeddedServer(
		Netty,
		environment = applicationEnvironment { },
		configure = {
			directTlsConnectors(ListenConfig(host = "127.0.0.1", port = 0), tls, keyStore, password, password)
			configure()
		},
		module = application,
	)
	server.start(wait = false)
	try {
		withTimeout(timeout) {
			block(server.engine.resolvedConnectors().first { it.type == ConnectorType.HTTPS }.port)
		}
	} finally {
		server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
	}
}

/** A TLS connection to [port] of 127.0.0.1, whatever certificate it shows, over which a spec speaks HTTP/1.1 itself. */
fun tlsSocket(port: Int, timeout: Duration = 30.seconds): Socket =
	SSLContext.getInstance("TLS")
		.apply { init(null, InsecureTrustManagerFactory.INSTANCE.trustManagers, null) }
		.socketFactory
		.createSocket("127.0.0.1", port)
		.apply { soTimeout = timeout.inWholeMilliseconds.toInt() }

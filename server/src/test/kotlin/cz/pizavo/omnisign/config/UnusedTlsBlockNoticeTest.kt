package cz.pizavo.omnisign.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.server.testing.*
import org.slf4j.LoggerFactory

/**
 * Unit tests for [unusedTlsBlockNotice], and a check that a server behind a reverse proxy starts with a `tls`
 * block though no TLS password is set, and logs that the block is unused.
 *
 * The keystore the block names does not exist here, so a server that opened it would not start.
 */
class UnusedTlsBlockNoticeTest : FunSpec({

	val behindProxy = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")),
		tls = TlsConfig(keystorePath = "/nonexistent/tls.p12"),
		cors = CorsConfig(allowedOrigins = listOf("*")),
	)

	test("says that a tls block is unused behind a proxy") {
		unusedTlsBlockNotice(behindProxy) shouldBe "The tls: block of server.yml is unused: with proxy.enabled: true " +
			"the proxy terminates TLS, so the server opens no TLS connector and reads neither the keystore nor its " +
			"passwords."
	}

	test("names tls.hsts as the part that still counts when it is set") {
		val withHsts = behindProxy.copy(tls = behindProxy.tls?.copy(hsts = HstsConfig()))

		unusedTlsBlockNotice(withHsts) shouldBe "The tls: block of server.yml is unused, except for tls.hsts, whose " +
			"header still goes on every response: with proxy.enabled: true the proxy terminates TLS, so the server " +
			"opens no TLS connector and reads neither the keystore nor its passwords."
	}

	test("says nothing without a tls block, or while the server terminates TLS itself") {
		unusedTlsBlockNotice(behindProxy.copy(tls = null)).shouldBeNull()
		unusedTlsBlockNotice(behindProxy.copy(proxy = null)).shouldBeNull()
		unusedTlsBlockNotice(behindProxy.copy(proxy = ProxyConfig(enabled = false))).shouldBeNull()
	}

	test("a server behind a proxy starts with a tls block and no TLS password, and logs once that it is unused") {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val omnisignLogger = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
		omnisignLogger.addAppender(appender)
		try {
			testApplication {
				application { module(behindProxy, ServerSecrets.resolveFromEnv(behindProxy, environment = { null })) }
				startApplication()
			}
		} finally {
			omnisignLogger.detachAppender(appender)
		}

		val notices = appender.list.filter { "tls: block of server.yml is unused" in it.formattedMessage }
		notices shouldHaveSize 1
		notices.single().level shouldBe Level.INFO
	}
})

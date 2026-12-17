package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.ProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.TlsConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies the base URL [resolveExternalUrl] builds the OAuth2 redirect URIs on: the one
 * `OMNISIGN_EXTERNAL_URL` names, or else one made of the listen host and the port and scheme the
 * server answers on, in which a host that binds every address, in any spelling, stands for
 * `localhost`, and an IPv6 literal is put in brackets, with the `%` before a zone ID written `%25`.
 */
class ExternalUrlTest : FunSpec({

	/** No environment variable is set. */
	val noEnvironment: (String) -> String? = { null }

	/** The base URL of a server that listens on [host] at port 18080, without TLS or a proxy. */
	fun plainUrlFor(host: String) =
		resolveExternalUrl(ServerConfig(listen = ListenConfig(host = host, port = 18080)), noEnvironment)

	listOf(
		"127.0.0.1" to "http://127.0.0.1:18080",
		"localhost" to "http://localhost:18080",
		"sign.example.org" to "http://sign.example.org:18080",
		"0.0.0.0" to "http://localhost:18080",
		"::" to "http://localhost:18080",
		"0:0:0:0:0:0:0:0" to "http://localhost:18080",
		"::1" to "http://[::1]:18080",
		"2001:db8::7" to "http://[2001:db8::7]:18080",
		"[::1]" to "http://[::1]:18080",
		"::0" to "http://localhost:18080",
		"0::0" to "http://localhost:18080",
		"[::]" to "http://localhost:18080",
		"[0:0:0:0:0:0:0:0]" to "http://localhost:18080",
		"::ffff:0.0.0.0" to "http://localhost:18080",
		"fe80::1%7" to "http://[fe80::1%257]:18080",
		"[fe80::1%7]" to "http://[fe80::1%257]:18080",
		"fe80::1%eth0" to "http://[fe80::1%25eth0]:18080",
	).forEach { (host, url) ->
		test("the listen host '$host' gives $url") {
			plainUrlFor(host) shouldBe url
		}
	}

	test("with direct TLS, the URL names HTTPS and the TLS port") {
		val config = ServerConfig(
			listen = ListenConfig(host = "::1", port = 18080),
			tls = TlsConfig(keystorePath = "server.p12", port = 18443),
		)

		resolveExternalUrl(config, noEnvironment) shouldBe "https://[::1]:18443"
	}

	test("behind a proxy, the URL names plain HTTP and the listen port, though a tls block is set") {
		val config = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1", port = 18080),
			tls = TlsConfig(keystorePath = "server.p12", port = 18443),
			proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")),
		)

		resolveExternalUrl(config, noEnvironment) shouldBe "http://127.0.0.1:18080"
	}

	test("OMNISIGN_EXTERNAL_URL is taken as it is, without its trailing slashes") {
		val environment = mapOf("OMNISIGN_EXTERNAL_URL" to "https://sign.example.org/omnisign//")

		resolveExternalUrl(ServerConfig(listen = ListenConfig(host = "::")), environment::get) shouldBe
			"https://sign.example.org/omnisign"
	}

	test("a blank OMNISIGN_EXTERNAL_URL counts as none") {
		val environment = mapOf("OMNISIGN_EXTERNAL_URL" to "  ")

		resolveExternalUrl(ServerConfig(listen = ListenConfig(host = "::1", port = 18080)), environment::get) shouldBe
			"http://[::1]:18080"
	}
})

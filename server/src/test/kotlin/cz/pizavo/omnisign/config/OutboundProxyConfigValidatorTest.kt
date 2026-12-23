package cz.pizavo.omnisign.config

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith

/**
 * Unit tests for [validateOutboundProxyConfig].
 *
 * No `outboundProxy` block, and a proxy with a host name or an IP address, a port from 1 to 65535,
 * a username and bypass entries the proxy settings take are accepted. A host with a scheme or a
 * port, a port outside that range, a blank username and a bypass entry that is not a host name,
 * `*.` and a domain, or `*` each fail startup with a message that names the key.
 */
class OutboundProxyConfigValidatorTest : FunSpec({

	val proxy = OutboundProxyConfig(
		host = "proxy.example",
		port = 3128,
		username = "alice",
		bypassHosts = listOf("localhost", "*.intra.example", "*", "10.0.0.1"),
	)

	test("accepts no outboundProxy block and a proxy the proxy settings take") {
		shouldNotThrowAny {
			validateOutboundProxyConfig(null)
			validateOutboundProxyConfig(proxy)
			validateOutboundProxyConfig(proxy.copy(host = "10.0.0.2", port = 1, username = null))
			validateOutboundProxyConfig(proxy.copy(port = 65_535, bypassHosts = emptyList()))
		}
	}

	test("refuses a host with a scheme, a port or a space") {
		listOf("http://proxy.example", "proxy.example:3128", "proxy example", "").forEach { host ->
			withClue(host) {
				shouldThrow<IllegalArgumentException> { validateOutboundProxyConfig(proxy.copy(host = host)) }
					.message shouldBe "outboundProxy.host '$host' is not a host name or an IP address. Write the " +
					"proxy's host alone, without a scheme such as http:// and without the port, which goes in " +
					"outboundProxy.port."
			}
		}
	}

	test("refuses a port outside 1 to 65535") {
		listOf(0, 65_536, -1).forEach { port ->
			withClue(port) {
				shouldThrow<IllegalArgumentException> { validateOutboundProxyConfig(proxy.copy(port = port)) }
					.message shouldBe "outboundProxy.port is $port. Set it to the proxy's port, from 1 to 65535."
			}
		}
	}

	test("refuses a blank username") {
		shouldThrow<IllegalArgumentException> { validateOutboundProxyConfig(proxy.copy(username = " ")) }
			.message shouldStartWith "outboundProxy.username is blank."
	}

	test("refuses the first bypass entry that is not a host name, *. and a domain, or *") {
		shouldThrow<IllegalArgumentException> {
			validateOutboundProxyConfig(proxy.copy(bypassHosts = listOf("localhost", "http://bad", "worse/")))
		}.message shouldBe "outboundProxy.bypassHosts holds 'http://bad', which is not a host name, *. and a " +
			"domain, or *. List the hosts reached without the proxy, such as localhost or *.intra.example.com."
	}
})

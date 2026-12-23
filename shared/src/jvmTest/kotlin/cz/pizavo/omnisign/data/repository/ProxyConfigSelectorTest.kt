package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/**
 * Verifies that [ProxyConfigSelector] names the proxy a DSS [ProxyConfig] sets for a URL as DSS's own
 * route planner takes it: the proxy of the URL's scheme, and none for a host the proxy excludes or a
 * URL it has no proxy for.
 */
class ProxyConfigSelectorTest : FunSpec({

	/** The proxy settings at [host] and [port], excluding [excluded]. */
	fun properties(host: String, port: Int, excluded: List<String> = emptyList()) = ProxyProperties().apply {
		this.host = host
		this.port = port
		excludedHosts = excluded
	}

	/** The proxy [selector] names for [url]. */
	fun selected(selector: ProxyConfigSelector, url: String): Proxy = selector.select(URI(url)).single()

	/** The proxy at [host] and [port] as the selector names it. */
	fun proxyAt(host: String, port: Int) = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))

	test("a URL goes through the proxy of its scheme") {
		val selector = ProxyConfigSelector(
			ProxyConfig().apply {
				httpProperties = properties("plain.example", 3128)
				httpsProperties = properties("secure.example", 8443)
			},
		)

		selected(selector, "http://ocsp.example/check") shouldBe proxyAt("plain.example", 3128)
		selected(selector, "HTTPS://tl.example/list.xml") shouldBe proxyAt("secure.example", 8443)
	}

	test("a URL whose scheme has no proxy, or that is neither http nor https, goes directly") {
		val selector = ProxyConfigSelector(ProxyConfig().apply { httpProperties = properties("plain.example", 3128) })

		selected(selector, "https://tl.example/list.xml") shouldBe Proxy.NO_PROXY
		selected(selector, "ftp://files.example/ca.cer") shouldBe Proxy.NO_PROXY
		selected(selector, "mailto:someone@example.com") shouldBe Proxy.NO_PROXY
	}

	test("a host the proxy excludes goes directly, by its name, its domain or every host, in any case") {
		val excluding = { entries: List<String> ->
			ProxyConfigSelector(ProxyConfig().apply { httpProperties = properties("proxy.example", 3128, entries) })
		}

		mapOf(
			listOf("ocsp.example") to "http://OCSP.example/check",
			listOf("*.Internal.example") to "http://ca.internal.example/ca.crl",
			listOf("*") to "http://anything.example/",
			listOf("other.example", "ca.example") to "http://ca.example/ca.crl",
		).forEach { (entries, url) ->
			withClue("$entries, $url") { selected(excluding(entries), url) shouldBe Proxy.NO_PROXY }
		}
	}

	test("a host the proxy does not exclude goes through it") {
		val selector = ProxyConfigSelector(
			ProxyConfig().apply {
				httpProperties = properties("proxy.example", 3128, listOf("*.internal.example", "ca.example"))
			},
		)

		listOf(
			"http://internal.example/ca.crl",
			"http://evilinternal.example/ca.crl",
			"http://ca.example.org/ca.crl",
			"http://sub.ca.example/ca.crl",
		).forEach { url ->
			withClue(url) { selected(selector, url) shouldBe proxyAt("proxy.example", 3128) }
		}
	}
})

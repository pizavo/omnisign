package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.HttpHost
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * Verifies the routes [PublicTargetRoutePlanner] plans for an issuer download that may not reach
 * internal addresses: through a proxy only to a target whose addresses are all public and whose host
 * is written so that the proxy reads it alike, with the proxy's own address resolved and left
 * unfiltered, and directly without judging the target, which the connection manager's resolver does
 * then.
 *
 * Host names are resolved by [FakeResolver], which knows only the names it is given and IP
 * literals, so nothing asks DNS.
 */
class PublicTargetRoutePlannerTest : FunSpec({

	val resolver = FakeResolver(
		mapOf(
			"issuer.example" to listOf("8.8.8.8"),
			"ca-1.issuer.example" to listOf("8.8.8.8"),
			"3com.issuer.example" to listOf("8.8.8.8"),
			"0x7f.issuer.example" to listOf("8.8.8.8", "2606:4700::1111"),
			"internal.example" to listOf("10.0.0.5"),
			"public-first.example" to listOf("8.8.8.8", "10.0.0.5"),
			"internal-first.example" to listOf("10.0.0.5", "8.8.8.8"),
			"empty.example" to emptyList(),
			"proxy.example" to listOf("10.1.1.1"),
		),
	)
	val anyPublic = FakeResolver(emptyMap(), anyOther = "8.8.8.8")

	/** Plan the route of a download from [url] with the proxies [selector] names. */
	fun route(url: String, selector: ProxySelector) =
		PublicTargetRoutePlanner(selector, resolver)
			.determineRoute(HttpHost.create(URI(url)), HttpClientContext.create())

	/** Plan the route of a download from [host], written as a redirect can, with the proxies [selector] names. */
	fun routeToHost(host: String, selector: ProxySelector, dns: DnsResolver) =
		PublicTargetRoutePlanner(selector, dns).determineRoute(HttpHost("http", host, 80), HttpClientContext.create())

	test("a download through a proxy to a target with a public address goes to the proxy at its resolved address") {
		val planned = route("http://issuer.example/ca.cer", SingleProxy("proxy.example", 3128))

		val proxy = planned.proxyHost.shouldNotBeNull()
		proxy.hostName shouldBe "proxy.example"
		proxy.port shouldBe 3128
		proxy.address shouldBe InetAddress.getByName("10.1.1.1")
		planned.targetHost.hostName shouldBe "issuer.example"
	}

	test("a proxy given by its address keeps that address") {
		val planned = route("http://issuer.example/ca.cer", SingleProxy("127.0.0.1", 8080))

		planned.proxyHost.shouldNotBeNull().address shouldBe InetAddress.getByName("127.0.0.1")
	}

	test("a download through a proxy to a name with an internal address is refused, whatever other addresses it has") {
		for (name in listOf("internal.example", "public-first.example", "internal-first.example")) {
			val error = shouldThrow<UnknownHostException> {
				route("http://$name/ca.cer", SingleProxy("proxy.example", 3128))
			}

			error.message shouldContain "$name has an internal address"
		}
	}

	test("a download through a proxy to a name that resolves to nothing is refused") {
		shouldThrow<UnknownHostException> {
			route("http://empty.example/ca.cer", SingleProxy("proxy.example", 3128))
		}.message shouldContain "empty.example has no address"
	}

	test("a download through a proxy to an internal address given as such is refused") {
		for (host in listOf("10.0.0.5", "127.0.0.1", "169.254.169.254", "[::1]", "[::ffff:10.0.0.5]", "[fd00::1]")) {
			withClue(host) {
				shouldThrow<UnknownHostException> {
					route("http://$host:8080/ca.cer", SingleProxy("proxy.example", 3128))
				}.message shouldContain "internal address"
			}
		}
	}

	test("a download through a proxy to a public address or name in its usual form is let through") {
		listOf(
			"8.8.8.8", "9.10.99.100", "8.199.249.250", "[2606:4700::1111]", "[::ffff:8.8.8.8]", "issuer.example",
			"ISSUER.example", "issuer.example.", "ca-1.issuer.example", "3com.issuer.example", "0x7f.issuer.example",
		).forEach { host ->
			withClue(host) {
				route("http://$host/ca.cer", SingleProxy("proxy.example", 3128)).proxyHost.shouldNotBeNull()
			}
		}
	}

	test("a download through a proxy is refused before a lookup when its host could be read as another address") {
		listOf(
			"012.0.0.1", "0177.0.0.1", "8.8.8.010", "00.0.0.0", "0x7f.0.0.1", "0X7F000001", "127.0.0.0x1", "0x", "127.1",
			"10.0.5", "2130706433", "017700000001", "127.0.0.1.", "8.8.8.8.", "1.2.3.4.5", "256.8.8.8", "8.8.8.299",
			"0x7f.1.", "::ffff:012.0.0.1", "[::ffff:012.0.0.1]", "::ffff:127.1", "2606:4700::1111%25eth0",
			"%31%30.0.0.5", "10.0.0.1%2eissuer.example", "10.0.0.1#.issuer.example", "10.0.0.1@issuer.example",
			"\u0661\u0660.0.0.1", "127。0。0。1",
		).forEach { host ->
			withClue(host) {
				shouldThrow<UnknownHostException> { routeToHost(host, SingleProxy("proxy.example", 3128), anyPublic) }
					.message shouldContain "not written in the usual form"
			}
		}
	}

	test("a download that goes directly is planned however its host is written, as the connection judges its address") {
		routeToHost("012.0.0.1", DirectOnly(), anyPublic).proxyHost.shouldBeNull()
	}

	test("a download the selector sends directly is planned without a proxy and without judging its target") {
		val planned = route("http://unknown.example/ca.cer", DirectOnly())

		planned.proxyHost.shouldBeNull()
		planned.targetHost.hostName shouldBe "unknown.example"
	}

	test("with the proxy the configuration sets, a target is judged and a host it is bypassed for goes directly") {
		val configured = ProxyConfigSelector(
			ProxyConfig().apply {
				httpProperties = ProxyProperties().apply {
					host = "proxy.example"
					port = 3128
					excludedHosts = listOf("*.corp.example")
				}
			},
		)

		route("http://issuer.example/ca.cer", configured).proxyHost.shouldNotBeNull().hostName shouldBe "proxy.example"
		shouldThrow<UnknownHostException> { route("http://internal.example/ca.cer", configured) }
		route("http://ca.corp.example/ca.cer", configured).proxyHost.shouldBeNull()
	}

	test("a proxy whose host cannot be resolved fails the download") {
		shouldThrow<UnknownHostException> {
			route("http://issuer.example/ca.cer", SingleProxy("nowhere.example", 3128))
		}
	}
}) {

	/** A [ProxySelector] that names the proxy at [host] and [port] for every URL. */
	class SingleProxy(private val host: String, private val port: Int) : ProxySelector() {

		/** The proxy, for any [uri]. */
		override fun select(uri: URI?): List<Proxy> =
			listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port)))

		/** Ignored: nothing connects. */
		override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
	}

	/** A [ProxySelector] that sends every URL directly. */
	private class DirectOnly : ProxySelector() {

		/** No proxy, for any [uri]. */
		override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)

		/** Ignored: nothing connects. */
		override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
	}

	/**
	 * A [DnsResolver] that resolves the names in [addresses], in any case and with or without a dot at
	 * the end, to their addresses and an IP literal to itself, without asking DNS. Any other host gets
	 * [anyOther], or fails without one.
	 */
	private class FakeResolver(
		private val addresses: Map<String, List<String>>,
		private val anyOther: String? = null,
	) : DnsResolver {

		/** The addresses of [host], from [addresses], as [anyOther], or as a literal. */
		override fun resolve(host: String): Array<InetAddress> {
			val named = addresses[host.lowercase().removeSuffix(".")] ?: anyOther?.let(::listOf)
			return named?.map(InetAddress::ofLiteral)?.toTypedArray()
				?: arrayOf(
					try {
						InetAddress.ofLiteral(host.removeSurrounding("[", "]"))
					} catch (_: IllegalArgumentException) {
						throw UnknownHostException(host)
					},
				)
		}

		/** [host] itself. */
		override fun resolveCanonicalHostname(host: String): String = host
	}
}

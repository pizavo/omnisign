package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.data.repository.ProxyLogin
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * Verifies that the CLI follows the proxy environment variables ([followProxyEnvironment]) as curl, git and pip do,
 * after the JVM's own proxy properties, and what it reads in them ([readEnvironmentProxySettings]): the proxy of each
 * scheme, the lower-case variable before the upper-case one, credentials with their percent-encoding undone, and the
 * hosts of `no_proxy`. A variable or an entry the CLI cannot use is left out with a warning, which never shows a
 * password.
 *
 * The environment, the JVM's properties and the place the selector is installed in are fakes: no spec reads the
 * machine's own variables or changes the JVM's default selector.
 */
class ProxyEnvironmentTest : FunSpec({

	val warnings = mutableListOf<String>()
	val installed = mutableListOf<ProxySelector>()

	beforeTest {
		warnings.clear()
		installed.clear()
	}

	/** The settings read from [variables]; each warning goes to [warnings]. */
	fun settings(vararg variables: Pair<String, String>): EnvironmentProxySettings =
		readEnvironmentProxySettings(mapOf(*variables), warnings::add)

	/** Where requests find their proxy with [environment] and the JVM's [properties]. */
	fun follow(environment: Map<String, String>, properties: Map<String, String> = emptyMap()): ProxyFallback =
		followProxyEnvironment(environment, properties::get, installed::add, warnings::add)

	/** The proxy [variables] name for [url], as `host:port`, or `null` when it is reached directly. */
	fun proxyFor(url: String, vararg variables: Pair<String, String>): String? =
		settings(*variables).proxyFor(URI(url))?.let { "${it.host}:${it.port}" }

	test("a variable that names a proxy makes the JVM ask a selector that reads the environment") {
		listOf("http_proxy", "HTTP_PROXY", "https_proxy", "HTTPS_PROXY").forEach { variable ->
			withClue(variable) {
				installed.clear()

				val fallback = follow(mapOf(variable to "http://proxy.example:3128"))

				val selector = fallback.shouldBeInstanceOf<ProxyFallback.Environment>().selector
				installed.single() shouldBeSameInstanceAs selector
				val scheme = variable.lowercase().removeSuffix("_proxy")
				selector.select(URI("$scheme://tsa.example")) shouldContainExactly
					listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example", 3128)))
			}
		}
	}

	test("without such a variable the JVM's selector stays") {
		follow(emptyMap()) shouldBe ProxyFallback.None
		follow(mapOf("http_proxy" to " ", "HTTPS_PROXY" to "", "no_proxy" to "*")) shouldBe ProxyFallback.None

		installed.shouldBeEmpty()
	}

	test("the JVM's own proxy properties come before the variables") {
		val environment = mapOf("https_proxy" to "http://proxy.example:3128")

		listOf(
			"http.proxyHost" to "jvm-proxy.example",
			"https.proxyHost" to "jvm-proxy.example",
			"socksProxyHost" to "jvm-proxy.example",
			"java.net.useSystemProxies" to "true",
		).forEach { property ->
			withClue(property) { follow(environment, mapOf(property)) shouldBe ProxyFallback.JvmProperties }
		}
		installed.shouldBeEmpty()

		follow(environment, mapOf("java.net.useSystemProxies" to "false", "http.proxyHost" to ""))
			.shouldBeInstanceOf<ProxyFallback.Environment>()
	}

	test("the variables are read, and warned about, only when the selector is first asked, and once") {
		val selector = follow(mapOf("https_proxy" to "socks5://proxy.example:1080", "http_proxy" to "proxy.example"))
			.shouldBeInstanceOf<ProxyFallback.Environment>().selector
		warnings.shouldBeEmpty()

		selector.select(URI("https://tsa.example")) shouldContainExactly listOf(Proxy.NO_PROXY)
		selector.select(URI("https://tsa.example")) shouldContainExactly listOf(Proxy.NO_PROXY)

		warnings shouldHaveSize 1
	}

	test("each scheme has a proxy of its own, and any other scheme none") {
		val both = arrayOf("http_proxy" to "http://plain.example:1", "https_proxy" to "http://tls.example:2")

		proxyFor("http://ocsp.example/x", *both) shouldBe "plain.example:1"
		proxyFor("HTTPS://tsa.example/x", *both) shouldBe "tls.example:2"
		proxyFor("socket://tsa.example:443", *both).shouldBeNull()
		proxyFor("http:///x", *both) shouldBe "plain.example:1"
		proxyFor("https://tsa.example", "http_proxy" to "http://plain.example:1").shouldBeNull()
		proxyFor("http://ocsp.example", "https_proxy" to "http://tls.example:2").shouldBeNull()
	}

	test("the lower-case variable comes before the upper-case one, unless it is empty or cannot be used") {
		val upper = "HTTPS_PROXY" to "http://upper.example:3128"

		proxyFor("https://tsa.example", "https_proxy" to "http://lower.example:3128", upper) shouldBe
			"lower.example:3128"
		proxyFor("https://tsa.example", "https_proxy" to " ", upper) shouldBe "upper.example:3128"
		warnings.shouldBeEmpty()
		proxyFor("https://tsa.example", "https_proxy" to "socks5h://lower.example:1080", upper) shouldBe
			"upper.example:3128"
		warnings.single() shouldContain "https_proxy"
		settings("NO_PROXY" to "upper.example").bypassVariable shouldBe "NO_PROXY"
		settings("no_proxy" to "lower.example", "NO_PROXY" to "upper.example").bypass.map { it.first } shouldBe
			listOf("lower.example")
	}

	test("a proxy may leave out http:// and the port 80, and may be an IPv6 address or have an underscore") {
		listOf(
			"proxy.example:3128" to "proxy.example:3128",
			"HTTP://proxy.example/" to "proxy.example:80",
			" proxy.example " to "proxy.example:80",
			"http://[fd00::1]:3128" to "fd00::1:3128",
			"squid_proxy:3128" to "squid_proxy:3128",
		).forEach { (value, expected) ->
			withClue(value) { proxyFor("http://ocsp.example", "http_proxy" to value) shouldBe expected }
		}
		warnings.shouldBeEmpty()
	}

	test("the credentials of the URL are percent-decoded and kept from any text") {
		val settings = settings(
			"http_proxy" to "http://CORP%5Calice:p%40ss%3Aw%C3%B6rd+1@proxy.example:3128",
			"https_proxy" to "http://CORP%5Calice:p%40ss%3Aw%C3%B6rd+1@proxy.example:3128",
		)

		settings.logins() shouldContainExactly
			listOf(ProxyLogin("proxy.example", 3128, "CORP\\alice", Sensitive("p@ss:w\u00F6rd+1")))
		settings.toString() shouldNotContain "p@ss"
		settings.http.shouldNotBeNull().describe() shouldBe "CORP\\alice@proxy.example:3128 (from http_proxy)"
	}

	test("a username may come without a password, and without a username there is no login") {
		settings("http_proxy" to "http://alice@proxy.example").logins() shouldContainExactly
			listOf(ProxyLogin("proxy.example", 80, "alice", Sensitive("")))
		settings("http_proxy" to "http://:secret@proxy.example").logins().shouldBeEmpty()
		settings("http_proxy" to "http://proxy.example").logins().shouldBeEmpty()
	}

	test("the selector knows the logins of the proxies it names") {
		val variables = mapOf("https_proxy" to "http://alice:secret@proxy.example:3128")

		EnvironmentProxySelector(variables, warnings::add).proxyLogins() shouldContainExactly
			listOf(ProxyLogin("proxy.example", 3128, "alice", Sensitive("secret")))
	}

	test("a proxy that is not an http:// one is left out, and the warning names its scheme and no password") {
		listOf("socks5", "socks4a", "https").forEach { scheme ->
			withClue(scheme) {
				warnings.clear()

				val variable = "HTTPS_PROXY" to "$scheme://alice:secret@proxy.example:1080"
				proxyFor("https://tsa.example", variable).shouldBeNull()

				warnings.single() shouldContain "HTTPS_PROXY"
				warnings.single() shouldContain "$scheme://"
				warnings.single() shouldNotContain "secret"
			}
		}
	}

	test("a value that is no proxy URL is left out, and the warning shows none of it") {
		listOf(
			"http://alice:secret%@proxy.example:3128",
			"http://alice:secret @proxy.example:3128",
			"http://alice:12#secret@proxy.example:3128",
			"http://alice:12/secret@proxy.example:3128",
			"http://alice:12?secret@proxy.example:3128",
			"http://alice:secret@proxy.example:0",
			"http://alice:secret@",
			"http://",
		).forEach { value ->
			withClue(value) {
				warnings.clear()

				proxyFor("http://ocsp.example", "http_proxy" to value).shouldBeNull()

				warnings.single() shouldContain "http_proxy"
				warnings.single() shouldNotContain "secret"
				warnings.single() shouldNotContain "alice"
			}
		}
	}

	test("in a CGI script HTTP_PROXY is left out, as whoever sends the request can set it") {
		val cgi = "REQUEST_METHOD" to "GET"
		val header = "HTTP_PROXY" to "http://attacker.example:3128"

		proxyFor("http://ocsp.example", header, cgi).shouldBeNull()
		warnings.single() shouldContain "HTTP_PROXY"
		proxyFor("http://ocsp.example", header, cgi, "http_proxy" to "http://proxy.example:3128") shouldBe
			"proxy.example:3128"
		proxyFor("https://tsa.example", cgi, "HTTPS_PROXY" to "http://proxy.example:3128") shouldBe "proxy.example:3128"
	}

	test("a host no_proxy lists is reached directly, on the port of its URL or of its scheme") {
		val proxies = arrayOf("http_proxy" to "http://proxy.example:3128", "https_proxy" to "http://proxy.example:3128")

		/** Whether [url] is reached directly when `no_proxy` is [list]. */
		fun direct(url: String, list: String) = proxyFor(url, *proxies, "no_proxy" to list) == null

		direct("http://OCSP.corp.example./ocsp", " localhost ,, corp.example ") shouldBe true
		direct("http://ocsp.example/ocsp", "localhost,corp.example") shouldBe false
		direct("http://tsa_server:8080/tsa", "tsa_server:8080") shouldBe true
		direct("https://tsa.example", "tsa.example:443") shouldBe true
		direct("http://tsa.example", "tsa.example:80") shouldBe true
		direct("https://tsa.example", "tsa.example:80") shouldBe false
		direct("https://[fd00::1]:8443/tsa", "fd00::/8") shouldBe true
		direct("http://10.1.2.3", "10.0.0.0/8") shouldBe true
		direct("https://tsa.example", "*") shouldBe true
		warnings.shouldBeEmpty()
	}

	test("an entry of no_proxy that cannot be read is left out with a warning, and the others stay") {
		val settings = settings("no_proxy" to "corp.example, 10.0.0.0/99 ,[::1]:443")

		settings.bypass.map { it.first } shouldContainExactly listOf("corp.example", "[::1]:443")
		warnings.single() shouldContain "'10.0.0.0/99' of no_proxy"
	}
})

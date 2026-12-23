package cz.pizavo.omnisign.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.net.URI

/**
 * Verifies how [UrlAuthority] splits the part of a URL that names its server: a host with an underscore, for which
 * [URI.getHost] gives `null`, an IPv6 address without its brackets, the credentials up to the last `@`, and a port only
 * where one is written. Anything else is no authority, a port no server can listen on included.
 */
class UrlAuthorityTest : FunSpec({

	test("the host is read with a port or without, also when its name has an underscore") {
		URI("http://squid_proxy:3128").host.shouldBeNull()

		UrlAuthority.of(URI("http://squid_proxy:3128")) shouldBe UrlAuthority("squid_proxy", 3128, null)
		UrlAuthority.of(URI("http://Proxy.example/path")) shouldBe UrlAuthority("Proxy.example", null, null)
		UrlAuthority.of(URI("http://10.1.2.3:")) shouldBe UrlAuthority("10.1.2.3", null, null)
	}

	test("an IPv6 address loses its brackets") {
		UrlAuthority.parse("[fd00::1]:3128") shouldBe UrlAuthority("fd00::1", 3128, null)
		UrlAuthority.parse("[::1]") shouldBe UrlAuthority("::1", null, null)
	}

	test("the credentials end at the last @ and stay as written") {
		UrlAuthority.parse("alice:p%40ss@proxy:3128") shouldBe UrlAuthority("proxy", 3128, "alice:p%40ss")
		UrlAuthority.parse("alice:p@ss@[::1]:3128") shouldBe UrlAuthority("::1", 3128, "alice:p@ss")
	}

	test("a port is one from 1 to 65535") {
		UrlAuthority.parse("proxy:1")?.port shouldBe 1
		UrlAuthority.parse("proxy:65535")?.port shouldBe 65535
		UrlAuthority.parse("proxy:0").shouldBeNull()
		UrlAuthority.parse("proxy:65536").shouldBeNull()
		UrlAuthority.parse("proxy:99999999999").shouldBeNull()
	}

	test("text that names no host is no authority") {
		val texts = listOf("", ":3128", "alice@", "alice@:3128", "fd00::1", "[::1", "[::1]x", "[proxy]", "proxy:port")
		texts.forEach { text ->
			withClue(text) { UrlAuthority.parse(text).shouldBeNull() }
		}
		UrlAuthority.of(URI("file:///etc/hosts")).shouldBeNull()
	}
})

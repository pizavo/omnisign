package cz.pizavo.omnisign.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.net.InetAddress

/**
 * Verifies how [NoProxyRule] reads an entry of `no_proxy` and which hosts it lets go without the
 * proxy: `*` every host; a name that host and every name in its domain, whether it starts with a dot,
 * with `*.` or with neither; an IP address that address alone, however either is written; and a CIDR
 * range every address in it, but never a name, which is not looked up. A name or an address with a
 * port applies to that port only. An entry that writes none of these is read as none, so that it can
 * be left out with a warning.
 */
class NoProxyRuleTest : FunSpec({

	/** Whether the rule [entry] writes lets a request to [host] on [port] go without the proxy. */
	fun bypasses(entry: String, host: String, port: Int = 80): Boolean =
		NoProxyRule.parse(entry).shouldNotBeNull().matches(host, NoProxyRule.ipLiteral(host), port)

	test("an asterisk alone matches every host") {
		NoProxyRule.parse("*") shouldBe NoProxyRule.Everything
		bypasses("*", "anything.example") shouldBe true
		bypasses("*", "10.1.2.3") shouldBe true
	}

	test("a name matches itself and every name in its domain, with a leading dot, with *. or with neither") {
		listOf("Corp.Example", ".corp.example", "*.corp.example", "corp.example.").forEach { entry ->
			withClue(entry) { NoProxyRule.parse(entry) shouldBe NoProxyRule.Domain("corp.example") }
		}

		bypasses("corp.example", "corp.example") shouldBe true
		bypasses("corp.example", "ocsp.ca.corp.example") shouldBe true
		bypasses("corp.example", "notcorp.example") shouldBe false
		bypasses("corp.example", "corp.example.org") shouldBe false
		bypasses("localhost", "127.0.0.1") shouldBe false
		bypasses("tsa_server", "tsa_server") shouldBe true
	}

	test("a name with a port matches only requests on that port") {
		NoProxyRule.parse("tsa.example:8080") shouldBe NoProxyRule.Domain("tsa.example", 8080)

		bypasses("tsa.example:8080", "tsa.example", port = 8080) shouldBe true
		bypasses("tsa.example:8080", "tsa.example", port = 80) shouldBe false
		bypasses("tsa.example", "tsa.example", port = 8080) shouldBe true
	}

	test("an IP address matches that address alone, IPv6 in brackets or without, with a port or without") {
		NoProxyRule.parse("10.1.2.3") shouldBe NoProxyRule.Address(InetAddress.ofLiteral("10.1.2.3"))
		NoProxyRule.parse("10.1.2.3:8080") shouldBe NoProxyRule.Address(InetAddress.ofLiteral("10.1.2.3"), 8080)
		NoProxyRule.parse("::1") shouldBe NoProxyRule.Address(InetAddress.ofLiteral("::1"))
		NoProxyRule.parse("[::1]") shouldBe NoProxyRule.Address(InetAddress.ofLiteral("::1"))
		NoProxyRule.parse("[FD00::1]:443") shouldBe NoProxyRule.Address(InetAddress.ofLiteral("fd00::1"), 443)

		bypasses("10.1.2.3", "10.1.2.3") shouldBe true
		bypasses("10.1.2.3", "10.1.2.4") shouldBe false
		bypasses("2.3", "10.1.2.3") shouldBe false
		bypasses(".3", "10.1.2.3") shouldBe false
		bypasses("::1", "0:0:0:0:0:0:0:1") shouldBe true
		bypasses("[fd00::1]:443", "fd00::1", port = 443) shouldBe true
		bypasses("[fd00::1]:443", "fd00::1", port = 80) shouldBe false
		bypasses("10.1.2.3", "ten.example") shouldBe false
	}

	test("a CIDR range matches every address in it and nothing else, and never a name") {
		NoProxyRule.parse("10.0.0.0/8") shouldBe NoProxyRule.Range(InetAddress.ofLiteral("10.0.0.0"), 8)

		bypasses("10.0.0.0/8", "10.200.1.2") shouldBe true
		bypasses("10.0.0.0/8", "11.0.0.1") shouldBe false
		bypasses("192.168.4.0/22", "192.168.7.255") shouldBe true
		bypasses("192.168.4.0/22", "192.168.8.0") shouldBe false
		bypasses("192.168.4.0/22", "192.168.3.255") shouldBe false
		bypasses("10.1.2.3/32", "10.1.2.3") shouldBe true
		bypasses("10.1.2.3/32", "10.1.2.2") shouldBe false
		bypasses("0.0.0.0/0", "203.0.113.9") shouldBe true
		bypasses("fd00::/8", "fd12:3456::1") shouldBe true
		bypasses("[fd00::]/8", "fe80::1") shouldBe false
		bypasses("fd00::1/128", "fd00::1") shouldBe true
		bypasses("0.0.0.0/0", "fd00::1") shouldBe false
		bypasses("::/0", "10.1.2.3") shouldBe false
		bypasses("10.0.0.0/8", "ten.example") shouldBe false
	}

	test("an entry that writes no rule is read as none") {
		listOf(
			"exa mple.com",
			"corp*.example",
			"*corp.example",
			"corp..example",
			".",
			"alice@corp.example",
			"http://corp.example",
			"host:0",
			"host:65536",
			"host:port",
			"[::1",
			"[::1]x",
			"[corp.example]",
			"fd00::zz",
			"10.0.0.0/33",
			"fd00::/129",
			"10.0.0.0/",
			"10.0.0.0/-1",
			"corp.example/8",
		).forEach { entry ->
			withClue(entry) { NoProxyRule.parse(entry).shouldBeNull() }
		}
	}

	test("a name is no IP literal, and is not looked up") {
		NoProxyRule.ipLiteral("localhost").shouldBeNull()
		NoProxyRule.ipLiteral("192.0.2.1") shouldBe InetAddress.ofLiteral("192.0.2.1")
	}
})

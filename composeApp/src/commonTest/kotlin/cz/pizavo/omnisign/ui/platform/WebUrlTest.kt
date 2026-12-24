package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty

/**
 * Checks which URLs [isWebUrl] lets a link open. The spec runs on the JVM and in the browser, whose regular
 * expressions differ, and on both only absolute `http` and `https` URLs in printable ASCII, without user
 * information, pass, whose port exists and whose host is no malformed IPv4 address.
 */
class WebUrlTest : FunSpec({

	test("accepts http and https URLs with a host, and with a port, a path, a query or a fragment") {
		listOf(
			"https://github.com/pizavo/omnisign",
			"http://git.example.internal:3000/omnisign",
			"HTTPS://Example.ORG",
			"https://192.0.2.7/",
			"https://www.npmjs.com/package/@scope/name",
			"https://example.org/search?q=a%20b&lang=cs#results",
		).filterNot { isWebUrl(it) }.shouldBeEmpty()
	}

	test("refuses URLs of any other scheme") {
		listOf(
			"javascript:alert(document.domain)",
			"JavaScript:alert(1)",
			"data:text/html,<script>alert(1)</script>",
			"file:///C:/Windows/win.ini",
			"ms-msdt:/id PCWDiagnostic",
			"ftp://example.org/",
			"httpx://example.org/",
		).filter { isWebUrl(it) }.shouldBeEmpty()
	}

	test("refuses URLs that are not absolute or name no host") {
		listOf(
			"",
			"example.org",
			"//example.org/",
			"/relative/path",
			"https:example.org",
			"https:/example.org",
			"https://",
			"https:///path",
			"https://:443/",
		).filter { isWebUrl(it) }.shouldBeEmpty()
	}

	test("refuses a URL that puts user information before its host") {
		listOf(
			"https://github.com@attacker.example/",
			"https://user:password@example.org/",
			"https://github.com\\@attacker.example/",
		).filter { isWebUrl(it) }.shouldBeEmpty()
	}

	test("accepts the ports up to the highest one, and refuses those above it") {
		listOf("0", "80", "443", "00443", "8080", "60000", "65535")
			.filterNot { isWebUrl("https://example.org:$it/") }.shouldBeEmpty()
		listOf("65536", "65540", "65600", "66000", "70000", "99999", "100000")
			.filter { isWebUrl("https://example.org:$it/") }.shouldBeEmpty()
	}

	test("accepts an IPv4 address of four decimal numbers up to 255") {
		listOf("0.0.0.0", "1.22.99.100", "199.200.249.250", "254.255.255.255", "127.0.0.1:8443")
			.filterNot { isWebUrl("http://$it/") }.shouldBeEmpty()
	}

	test("refuses a host that ends in a number and is no IPv4 address in that form") {
		listOf(
			"256.1.1.1",
			"1.256.1.1",
			"1.1.1.256",
			"1.1.1.260",
			"1.1.1.300",
			"1.1.1.1000",
			"1.1.1",
			"127.1",
			"2130706433",
			"1.1.1.1.1",
			"1..1.1",
			"192.168.010.1",
			"0x7f.0.0.1",
			"127.0.0.0x1",
			"0x7F000001",
			"192.0.2.7.",
			"example.1",
			"example.1.",
			"example.0x1F",
			"example.0x",
		).filter { host -> isWebUrl("https://$host/") || isWebUrl("https://$host:443") }.shouldBeEmpty()
	}

	test("accepts a host name with numbers in it that ends in none") {
		listOf("256.example.org", "1.2.3.4.example", "example.org.", "0x7f.example", "example.0xg", "example.1a", "3-1")
			.filterNot { isWebUrl("https://$it/") }.shouldBeEmpty()
	}

	test("refuses white space, control characters and characters outside ASCII") {
		listOf(
			" https://example.org/",
			"https://example.org/ ",
			"https://exa\tmple.org/",
			"https://example.org/a b",
			"https://example.org/\n",
			"https://example.org/\u0000",
			"https://example.org/\u007F",
			"https://example.org/\u202Etxt.exe",
			"https://p\u0159\u00EDklad.cz/",
			"http\u017F://example.org/",
		).filter { isWebUrl(it) }.shouldBeEmpty()
	}
})

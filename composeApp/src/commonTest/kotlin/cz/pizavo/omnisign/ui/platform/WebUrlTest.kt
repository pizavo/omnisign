package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty

/**
 * Checks which URLs [isWebUrl] lets a link open. The spec runs on the JVM and in the browser, whose regular
 * expressions differ, and on both only absolute `http` and `https` URLs in printable ASCII, without user
 * information, pass.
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

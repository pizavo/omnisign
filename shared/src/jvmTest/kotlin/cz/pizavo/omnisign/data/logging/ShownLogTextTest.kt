package cz.pizavo.omnisign.data.logging

import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Verifies that [shownLogText] shortens every URL in a line of the log, however the line sets it off, leaves
 * the rest of the line and any line without a URL alone, and takes no longer than its length asks for.
 */
class ShownLogTextTest : FunSpec({

	/** Check that each line of [lines] is written as the text beside it, and that text as itself. */
	fun shouldWrite(vararg lines: Pair<String, String>) {
		lines.forEach { (line, expected) ->
			withClue(line) {
				shownLogText(line) shouldBe expected
				shownLogText(expected) shouldBe expected
			}
		}
	}

	/** What [shownLogText] makes of [line], or a failure when it takes more than 20 seconds. */
	fun writtenInTime(line: String): String =
		CompletableFuture.supplyAsync { shownLogText(line) }.get(20, TimeUnit.SECONDS)

	test("a line without a URL that may hold a credential is written as it is") {
		listOf(
			"",
			"Signed {} of {} documents, 50 % [done] (see user@example.org?)",
			"200 OK | GET /auth/redirect/google?returnTo=%2Fhome&state=*** | id=1",
			"C:\\Users\\user@example.org\\omnisign\\cache\\list?.xml",
			"a :// b, ://, and 1://",
			"Loading https://tl.example.org/list.xml.",
			"Loaded [https://a.example/x.xml, https://b.example/y.xml] in {} ms, told admin@example.org",
			"Is it 'http://tl.example.org:8080'? See (https://tl.example.org/@lists/list.xml).",
			"ex-0001 executing GET /lists/list.xml",
			"The request is executing",
			"snake___case and http__two",
		).forEach { line -> withClue(line) { shownLogText(line) shouldBe line } }
	}

	test("a URL loses its user information and its query, and what sets it off stays") {
		shouldWrite(
			"https://user:secret@tl.example.org/list.xml?key=1" to "https://...@tl.example.org/list.xml?...",
			"Processing a GET call to URL [https://tl.example.org/list.xml?key=1]..." to
				"Processing a GET call to URL [https://tl.example.org/list.xml?...]...",
			"Cannot obtain data using 'https://user:secret@tl.example.org/list.xml' : timed out" to
				"Cannot obtain data using 'https://...@tl.example.org/list.xml' : timed out",
			"List(url=https://tl.example.org/list.xml?key=1, name=a)" to
				"List(url=https://tl.example.org/list.xml?..., name=a)",
			"Get it from https://user:secret@tl.example.org." to "Get it from https://...@tl.example.org.",
			"\"ftp://user:secret@tl.example.org/list.xml\";" to "\"ftp://...@tl.example.org/list.xml\";",
			"(see <HTTPS://user:secret@tl.example.org:8443/list.xml>), {}" to
				"(see <HTTPS://...@tl.example.org:8443/list.xml>), {}",
			"{s}->[https://user:secret@[2001:db8::1]:443]" to "{s}->[https://...@[2001:db8::1]:443]",
			"timeout has expired [url=https://idp.example.org/userinfo?token=1, timeout=10000 ms]" to
				"timeout has expired [url=https://idp.example.org/userinfo?..., timeout=10000 ms]",
		)
	}

	test("what stands where a scheme should stays, and what follows it is shortened") {
		shouldWrite(
			"://user:secret@tl.example.org/list.xml?key=1" to "://...@tl.example.org/list.xml?...",
			"1://user:secret@tl.example.org" to "1://...@tl.example.org",
			"a+b://user:secret@tl.example.org" to "a+b://...@tl.example.org",
			"jar:https://user:secret@tl.example.org/a.jar!/b" to "jar:https://...@tl.example.org/a.jar!/b",
		)
	}

	test("every URL of a text is shortened, and the text between them stays, line breaks included") {
		shouldWrite(
			"[https://a:b@a.example/x, https://b.example/y?k=1] or http://c.example/z#t\n\tat a.B(C.kt:1)\r\n" to
				"[https://...@a.example/x, https://b.example/y?...] or http://c.example/z#...\n\tat a.B(C.kt:1)\r\n",
			"Caused by: java.io.IOException: https://a.example/x?k=1\nCaused by: https://a:b@a.example/x" to
				"Caused by: java.io.IOException: https://a.example/x?...\nCaused by: https://...@a.example/x",
		)
	}

	test("a mark inside a URL does not end it, so no part of a password or a key is written") {
		shouldWrite(
			"[https://user:pa]ss'w,o)rd\">@tl.example.org/list.xml]: failed" to
				"[https://...@tl.example.org/list.xml]: failed",
			"'https://tl.example.org/list.xml?key=a'b]c,d', failed" to
				"'https://tl.example.org/list.xml?...', failed",
			"https://a.example/x?k=1,https://user:secret@b.example/y done" to "https://a.example/x?... done",
			"Redirected to https://a.example/cb?to=https://user:secret@b.example/y" to
				"Redirected to https://a.example/cb?...",
		)
	}

	test("a user name or a password with white space in it is left out too") {
		shouldWrite(
			"Illegal character in authority at index 8: https://my user:secret@tl.example.org/list.xml" to
				"Illegal character in authority at index 8: https://...@tl.example.org/list.xml",
			"GET [https://user:my secret pass@tl.example.org/list.xml?key=1]..." to
				"GET [https://...@tl.example.org/list.xml?...]...",
			"https://user:s@cret pass@tl.example.org" to "https://...@tl.example.org",
			"https://my user:secret@tl.example.org did not answer" to "https://...@tl.example.org did not answer",
		)
	}

	test("an address behind a URL that is complete is not taken for a part of it") {
		listOf(
			"[https://tl.example.org] asked user@example.org",
			"https://tl.example.org, then user@example.org",
			"https://tl.example.org/ for user@example.org",
			"https://tl.example.org\nuser@example.org",
			"https://tl.example.org\ruser@example.org",
			"https://tl.example.org is up / user@example.org",
			"https://tl.example.org is up? Ask user@example.org",
			"https://tl.example.org is up #1 user@example.org",
			"https:// and user@example.org",
		).forEach { line -> withClue(line) { shownLogText(line) shouldBe line } }
	}

	test("the name DSS gives the cached copy of a list keeps only the scheme of its URL") {
		val url = "https://user:sec%2Fret@tl.example.org/list.xml?key=access"
		val name = DSSUtils.getNormalizedString(url)
		name shouldBe "https___user_sec_ret_tl_example_org_list_xml_key_access"

		shouldWrite(
			"Cached file: C:\\cache\\tl/$name" to "Cached file: C:\\cache\\tl/https___...",
			"java.nio.file.NoSuchFileException: /var/cache/$name (denied)" to
				"java.nio.file.NoSuchFileException: /var/cache/https___... (denied)",
			"HTTP___a, ldap___b, ldaps___c, ftp___d, ftps___e" to
				"HTTP___..., ldap___..., ldaps___..., ftp___..., ftps___...",
		)
	}

	test("the target HttpClient writes for a request loses its query") {
		shouldWrite(
			"ex-0001 executing GET /list.xml?key=1" to "ex-0001 executing GET /list.xml?...",
			"ex-0001 executing POST /ocsp#key done" to "ex-0001 executing POST /ocsp#... done",
			"ex-0001 executing GET http://user:secret@a.example/x?k=1" to
				"ex-0001 executing GET http://...@a.example/x?...",
		)
	}

	test("a line of megabytes is written in the time its length asks for") {
		val size = 4_000_000
		val base64 = "QUJD+/ab".repeat(size / 8)
		writtenInTime(base64) shouldBe base64
		writtenInTime("$base64://user:secret@tl.example.org/?k=1").endsWith("://...@tl.example.org/?...") shouldBe true
		writtenInTime("https://a.example/x?$base64") shouldBe "https://a.example/x?..."
		writtenInTime("https://${base64.replace("/", "")}@a.example/x") shouldBe "https://...@a.example/x"

		listOf(
			"a://b ",
			"a://b c ",
			"://",
			"a://",
			"a://b]]]",
			"https___ ",
			"http___",
			"_",
			" executing GET /a",
			" executing ",
		).forEach { part ->
			val line = part.repeat(size / part.length)
			val expected = if (part == "http___") "http___...".length else line.length
			withClue(part) { writtenInTime(line).length shouldBe expected }
		}
		writtenInTime("a://b?c ".repeat(size / 8)) shouldBe "a://b?... ".repeat(size / 8)
		writtenInTime("https://a" + " b".repeat(size / 2)) shouldBe "https://a" + " b".repeat(size / 2)
		writtenInTime("https://a" + "]".repeat(size)) shouldBe "https://a" + "]".repeat(size)
	}
})

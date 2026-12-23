package cz.pizavo.omnisign.domain.model.text

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [shownUrl] leaves out the user information and the query of a URL and marks each
 * place, shows a URL that has neither as it is written, and shows less rather than more where it
 * cannot tell where the user information ends.
 */
class ShownUrlTest : FunSpec({

	/** Check that each URL of [shown] is shown as the text beside it, and that text as itself. */
	fun shouldShow(vararg shown: Pair<String, String>) {
		shown.forEach { (url, expected) ->
			withClue(url) {
				shownUrl(url) shouldBe expected
				shownUrl(expected) shouldBe expected
			}
		}
	}

	test("a URL without user information and without a query is shown as it is written") {
		listOf(
			"https://tl.example.org/lists/list.xml",
			"HTTPS://TL.Example.org/List.xml",
			"http://tl.example.org:8080",
			"http://tl.example.org:/list.xml",
			"https://[2001:db8::1]:8443/list.xml",
			"https://[fe80::1%25eth0]/list.xml",
			"https://tl.example.org/list%40home/a%3Ab.xml",
			"https://tl.example.org/@lists/list.xml",
			"https://[2001:db8::1]:8443/lists/@2026/@home/list.xml",
			"https://tl.example.org/cache/https://other.example.org/list.xml",
			"https://tl.example.org/list.xml?",
			"https://tl.example.org/list.xml#",
			"https://@tl.example.org/list.xml",
			"https://příklad.example/seznam.xml",
			"ldap://tl.example.org/cn=list,o=example",
			"tl.example.org/list.xml",
			"a trusted list",
			"",
		).forEach { url -> withClue(url) { shownUrl(url) shouldBe url } }
	}

	test("the user information is left out, whatever the scheme and the host") {
		shouldShow(
			"https://user:secret@tl.example.org/list.xml" to "https://...@tl.example.org/list.xml",
			"HTTPS://user:secret@TL.example.org:8443/list.xml" to "HTTPS://...@TL.example.org:8443/list.xml",
			"ftp://user:secret@tl.example.org" to "ftp://...@tl.example.org",
			"https://secret@tl.example.org/list.xml" to "https://...@tl.example.org/list.xml",
			"https://user:@tl.example.org/list.xml" to "https://...@tl.example.org/list.xml",
			"https://:secret@tl.example.org/list.xml" to "https://...@tl.example.org/list.xml",
			"https://user:sec%2Fr%40et@tl.example.org/list.xml" to "https://...@tl.example.org/list.xml",
			"https://user:secret@[2001:db8::1]:8443/list.xml" to "https://...@[2001:db8::1]:8443/list.xml",
			" https://user:secret@tl.example.org/list.xml" to " https://...@tl.example.org/list.xml",
		)
	}

	test("an unescaped @ in a password does not end the user information") {
		shouldShow("https://user:sec@ret@tl.example.org/list.xml" to "https://...@tl.example.org/list.xml")
	}

	test("the query and the fragment are left out from the first of them on") {
		shouldShow(
			"https://tl.example.org/list.xml?token=secret" to "https://tl.example.org/list.xml?...",
			"https://tl.example.org?token=secret" to "https://tl.example.org?...",
			"https://tl.example.org/list.xml#secret" to "https://tl.example.org/list.xml#...",
			"https://tl.example.org/list.xml?country=CZ#secret" to "https://tl.example.org/list.xml?...",
			"https://tl.example.org/list.xml#part?secret" to "https://tl.example.org/list.xml#...",
			"https://tl.example.org/list.xml?mail=user@example.org" to "https://tl.example.org/list.xml?...",
			"https://tl.example.org/@lists/list.xml?mail=user@example.org" to
				"https://tl.example.org/@lists/list.xml?...",
			"https://tl.example.org/?mail=user@example.org" to "https://tl.example.org/?...",
			"https://@tl.example.org?token=secret" to "https://@tl.example.org?...",
			"https://tl.example.org/l.xml?from=https://user:secret@example.org" to "https://tl.example.org/l.xml?...",
			"https://user:secret@tl.example.org/list.xml?token=secret" to "https://...@tl.example.org/list.xml?...",
			"tl.example.org/list.xml?token=secret" to "tl.example.org/list.xml?...",
		)
	}

	test("only the scheme is shown when it cannot be told where the user information ends") {
		shouldShow(
			"https://user:sec/ret@tl.example.org/list.xml" to "https://...",
			"https://user:sec?ret@tl.example.org/list.xml" to "https://...",
			"https://user:sec#ret@tl.example.org/list.xml" to "https://...",
			"https://user:s@ec/ret@tl.example.org/list.xml" to "https://...",
			"https://user:s@ec?ret@tl.example.org/list.xml" to "https://...",
			"https:///user:secret@tl.example.org/list.xml" to "https://...",
			"https://user:secret@" to "https://...",
			"https://user:secret@tl example.org/list.xml" to "https://...",
			"https://user:secret@tl.example.org:port/list.xml" to "https://...",
			"https://tl.example.org/cache/https://user:secret@example.org/list.xml" to "https://...",
			"https://tl.example.org/cache/https://user:sec?ret@example.org/list.xml" to "https://...",
		)
	}

	test("an @ after the host leaves only the scheme, unless it starts a part of the path") {
		shouldShow(
			"https://AAAA/ZZZZ==@example.org/l.xml" to "https://...",
			"https://@AAAA/ZZZZ==@example.org/l.xml" to "https://...",
			"https://user:/ZZZZ@example.org" to "https://...",
			"https://us/er:SECRET@example.org" to "https://...",
			"https://user:12/34@example.org" to "https://...",
			"https://user:12?34@example.org" to "https://...",
			"https://user:12#34@example.org" to "https://...",
			"https://SECRET?@example.org" to "https://...",
			"https://us/@er:SECRET@example.org" to "https://...",
			"https://[2001:db8::1]/SECRET@example.org/l.xml" to "https://...",
			"https://user:secret@tl.example.org/@lists/list.xml" to "https://...",
			"https://tl.example.org/lists@2026/list.xml" to "https://...",
			"https://tl.example.org:8443/a:b@c.xml" to "https://...",
		)
	}

	test("a text that holds an @ but does not start like a URL is not shown") {
		shouldShow(
			"user:secret@tl.example.org/list.xml" to "...",
			"https:/user:secret@tl.example.org/list.xml" to "...",
			"//user:secret@tl.example.org/list.xml" to "...",
			"https%3A%2F%2Fuser:secret@tl.example.org" to "...",
			"user:secret@tl.example.org/list.xml?from=https://example.org" to "...",
		)
	}
})

package cz.pizavo.omnisign.domain.model.text

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [shownCredentialKey] shows whose password a key names and for which server, without the
 * credentials the server's URL may hold, and that a key without such a URL is shown as it is.
 */
class ShownCredentialKeyTest : FunSpec({

	test("a key without credentials in it is shown as it is") {
		listOf(
			"alice@https://tsa.example.org/tsr",
			"alice@corp.example.org@https://tsa.example.org:8443/tsr",
			"CORP\\alice@http://[2001:db8::1]/tsr",
			"alice@proxy.example.org:3128",
			"alice@corp.example.org@proxy.example.org:3128",
			"@https://tsa.example.org/tsr",
			"https://tsa.example.org/tsr",
			"alice@",
			"alice",
			"token:0042:slot 1",
			"",
		).forEach { key -> withClue(key) { shownCredentialKey(key) shouldBe key } }
	}

	test("the URL in a key is shown without its credentials, and the username before it stays") {
		mapOf(
			"alice@https://user:secret@host/path?key=token#x" to "alice@https://...@host/path?...",
			"alice@corp.example.org@https://user:secret@host/path" to "alice@corp.example.org@https://...@host/path",
			"alice@http://host/path?key=token" to "alice@http://host/path?...",
			"alice@https://host/path#token" to "alice@https://host/path#...",
			"alice@https://us/er:secret@host/path" to "alice@https://...",
			"https://user:secret@host/path" to "https://...@host/path",
		).forEach { (key, shown) -> withClue(key) { shownCredentialKey(key) shouldBe shown } }
	}

	test("a key whose address has no scheme shows neither its query nor what may be a password before its host") {
		mapOf(
			"alice@tsa.example.org/tsr?key=token#x" to "alice@tsa.example.org/tsr?...",
			"alice@user:secret@tsa.example.org/tsr" to "...",
			"user:secret@tsa.example.org" to "...",
		).forEach { (key, shown) -> withClue(key) { shownCredentialKey(key) shouldBe shown } }
	}
})

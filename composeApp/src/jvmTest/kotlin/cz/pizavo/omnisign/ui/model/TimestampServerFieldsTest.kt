package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies what [TimestampServerFields.putOnto] makes of the timeout and the hash algorithm of a request, which the
 * CLI may have changed while the form was open: a change of the server's login, or of its URL, does not undo that,
 * while a server that takes the place of another one comes with what the form shows.
 */
class TimestampServerFieldsTest : FunSpec({

	/** The fields of a form that shows the server at [url], for the user `alice`. */
	fun at(url: String) = TimestampServerFields(
		enabled = true,
		url = url,
		username = "alice",
		password = Sensitive(""),
		loaded = TimestampServerConfig(url = url, username = "alice"),
		timeout = "30000",
		hashAlgorithm = HashAlgorithm.SHA512,
	)

	val none = TimestampServerFields(
		enabled = false,
		url = "",
		username = "",
		password = Sensitive(""),
		loaded = null,
		timeout = "30000",
		hashAlgorithm = HashAlgorithm.SHA512,
	)
	val loaded = at("https://tsa.example.com")

	/** These fields once the CLI has given the server another timeout and another hash algorithm. */
	fun TimestampServerFields.tuned() = copy(timeout = "7000", hashAlgorithm = HashAlgorithm.SHA256)

	val serverChanges = mapOf<String, (TimestampServerFields) -> TimestampServerFields>(
		"the password" to { it.copy(password = Sensitive("secret")) },
		"the username" to { it.copy(username = "bob") },
		"the URL" to { it.copy(url = "https://tsa.example.net") },
		"whether there is a server" to { it.copy(enabled = false) },
	)

	test("a change of the server keeps the timeout and the hash algorithm the CLI gave that server meanwhile") {
		for ((name, change) in serverChanges) {
			withClue(name) {
				change(loaded).putOnto(loaded.tuned(), loaded) shouldBe change(loaded).tuned()
				change(loaded).putOnto(loaded, loaded) shouldBe change(loaded)
			}
		}
	}

	test("of the timeout and the hash algorithm, the one the user changed beside the server is saved as in the form") {
		for ((name, change) in serverChanges) {
			withClue(name) {
				change(loaded).copy(timeout = "9000").putOnto(loaded.tuned(), loaded) shouldBe
					change(loaded).copy(timeout = "9000", hashAlgorithm = HashAlgorithm.SHA256)
				change(loaded).copy(hashAlgorithm = HashAlgorithm.SHA384).putOnto(loaded.tuned(), loaded) shouldBe
					change(loaded).copy(timeout = "7000", hashAlgorithm = HashAlgorithm.SHA384)
			}
		}
	}

	test("a server the CLI chose too keeps what the CLI gave it, whatever blanks are around its URL") {
		val chosen = at("https://tsa.example.org")
		val form = loaded.copy(url = " https://tsa.example.org ")

		form.putOnto(chosen.tuned(), loaded) shouldBe form.tuned()
		chosen.putOnto(chosen.tuned(), none) shouldBe chosen.tuned()
	}

	test("a server that takes the place of one the form does not know, or of none, comes with what the form shows") {
		val other = at("https://tsa.example.org").tuned()

		for ((name, change) in serverChanges) {
			withClue(name) {
				change(loaded).putOnto(other, loaded) shouldBe change(loaded)
				change(loaded).putOnto(none.tuned(), loaded) shouldBe change(loaded)
				change(loaded).putOnto(loaded.tuned().copy(enabled = false), loaded) shouldBe change(loaded)
			}
		}
		loaded.putOnto(other, none) shouldBe loaded
	}

	test("a server the user left alone is saved as it is stored, with what the user changed beside it") {
		val other = at("https://tsa.example.org").tuned()

		loaded.putOnto(other, loaded) shouldBe other
		loaded.copy(timeout = "9000").putOnto(other, loaded) shouldBe other.copy(timeout = "9000")
		loaded.copy(hashAlgorithm = HashAlgorithm.SHA384).putOnto(other, loaded) shouldBe
			other.copy(hashAlgorithm = HashAlgorithm.SHA384)
		loaded.putOnto(none, loaded) shouldBe none
	}
})

package cz.pizavo.omnisign.cli

import arrow.core.right
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/**
 * Verifies how the CLI stores a timestamp server password and when it warns that a save left one behind.
 *
 * [storeTimestampPassword] stores a password under the key of its server and username, and refuses one while no
 * server URL is set, storing nothing. [warnIfTimestampPasswordLeftBehind] tells the user that a save stopped using
 * the password stored earlier only when one was stored and the saved configuration names no key for it because it
 * points at another server, or at a server for the first time, since a password stored for one server is never
 * sent to another, or because the password it named belonged to another server all along.
 */
class TimestampPasswordStorageTest : FunSpec({

	val stored = TimestampServerConfig(
		url = "https://tsa.example.com/tsr",
		username = "tsa-user",
		credentialKey = "tsa-user@https://tsa.example.com/tsr",
	)
	val elsewhere = stored.copy(url = "https://other.example.com", credentialKey = null)

	/** What [warnIfTimestampPasswordLeftBehind] prints on standard error for a save from [before] to [after]. */
	fun warning(before: TimestampServerConfig?, after: TimestampServerConfig?): String =
		object : CliktCommand(name = "probe") {
			override fun run() = warnIfTimestampPasswordLeftBehind(before, after)
		}.test(emptyList()).stderr

	/** Run [storeTimestampPassword] for the password `pw` of `tsa-user` at [url] in [store], as a command does. */
	fun store(store: CredentialStore, url: String): CliktCommandTestResult =
		object : CliktCommand(name = "probe") {
			override fun run() {
				echo(storeTimestampPassword(store, url, "tsa-user", "pw".sensitive()))
			}
		}.test(emptyList())

	test("stores a password under the key of its server and username") {
		val credentialStore = mockk<CredentialStore> { every { setPassword(any(), any(), any()) } returns Unit.right() }

		val result = store(credentialStore, "https://tsa.example.com/tsr")

		result.statusCode shouldBe 0
		result.stdout.trim() shouldBe "tsa-user@https://tsa.example.com/tsr"
		verify {
			credentialStore.setPassword(
				TimestampServerConfig.CREDENTIAL_SERVICE, result.stdout.trim(), "pw".sensitive()
			)
		}
	}

	test("refuses a password while no timestamp server URL is set, and stores nothing") {
		val credentialStore = mockk<CredentialStore>()

		listOf("", "  ").forEach { url ->
			val result = store(credentialStore, url)

			result.statusCode shouldBe 1
			result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
			result.stderr shouldContain "--timestamp-url"
		}
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("warns that the stored password is left behind when the saved configuration points at another server") {
		warning(stored, elsewhere) shouldContain
			"stored for https://tsa.example.com/tsr is not sent to https://other.example.com, which is another server"
	}

	test("warns that a password stored while no URL was set is left behind, without naming an empty URL") {
		val text = warning(stored.copy(url = "", credentialKey = "tsa-user@"), elsewhere)

		text shouldContain "stored while no server URL was set is not sent to https://other.example.com."
		text shouldNotContain "stored for "
		text shouldNotContain "another server"
	}

	test("says that the configuration no longer names the password of another server, whatever server it is at now") {
		val foreign = stored.copy(credentialKey = "tsa-user@https://other.example.com/tsr")

		listOf(stored.copy(credentialKey = null), elsewhere).forEach { after ->
			val text = warning(foreign, after)

			text shouldContain "the configuration named belonged to another server"
			text shouldContain "it no longer names it and none is sent to ${after.url}."
			text shouldContain "--timestamp-password"
			text shouldNotContain "stored for "
		}
		warning(foreign, foreign) shouldBe ""
	}

	test("shows neither server's URL with the credentials it holds") {
		val before = TimestampServerConfig(
			url = "https://user:secret@host/path?key=token#x",
			username = "tsa-user",
			credentialKey = "tsa-user@https://user:secret@host/path?key=token#x",
		)
		val after = before.copy(url = "https://user:secret@other.example.com/path?key=token#x", credentialKey = null)

		val moved = warning(before, after)
		val foreign = warning(stored.copy(credentialKey = "tsa-user@https://third.example.com"), after)

		moved shouldContain "stored for https://...@host/path?... is not sent to https://...@other.example.com/path?..."
		foreign shouldContain "none is sent to https://...@other.example.com/path?...."
		listOf("secret", "token", "user:", "#x").forEach { (moved + foreign) shouldNotContain it }
	}

	test("says nothing when the saved configuration stays on the server, names a key or has no timestamp server") {
		listOf(
			stored.copy(url = "HTTPS://TSA.example.com:443/other", credentialKey = null),
			elsewhere.copy(credentialKey = "tsa-user@https://other.example.com"),
			null,
		).forEach { after ->
			warning(stored, after) shouldBe ""
		}
	}

	test("says nothing when no password was stored before the save") {
		listOf(stored.copy(credentialKey = null), null).forEach { before ->
			warning(before, elsewhere) shouldBe ""
		}
	}
})

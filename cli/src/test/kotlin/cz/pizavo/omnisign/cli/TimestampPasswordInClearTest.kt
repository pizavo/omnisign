package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/**
 * Verifies that the CLI's warning about a timestamp server password sent in clear text names the server without
 * the credentials its URL may hold and, for an imported configuration, the entries that set the server, since two
 * of them may differ in the credentials alone.
 */
class TimestampPasswordInClearTest : FunSpec({

	val secretUrl = "http://user:secret@host/path?key=token#x"

	/** What [warnIfTimestampPasswordInClear] prints to stderr for an import of [global] and [profiles]. */
	fun importWarnings(
		global: TimestampServerConfig?,
		profiles: Map<String, TimestampServerConfig?> = emptyMap(),
	): List<String> = object : CliktCommand(name = "probe") {
		override fun run() = warnIfTimestampPasswordInClear(global, profiles)
	}.test(emptyList()).stderr.lines().filter { it.isNotBlank() }

	test("the warning for one server shows its URL without the credentials in it, and a plain URL as it is") {
		val warning = timestampPasswordInClearWarning(" $secretUrl", "alice").shouldNotBeNull()

		warning shouldContain "The timestamp server http://...@host/path?... is reached over plain http, so the " +
			"password of 'alice' goes over the network"
		listOf("secret", "token", "user:", "#x").forEach { warning shouldNotContain it }
		timestampPasswordInClearWarning("http://host/path", "alice").shouldNotBeNull() shouldContain
			"The timestamp server http://host/path is reached over plain http"
	}

	test("no server, no username and an https URL give no warning") {
		timestampPasswordInClearWarning(null, "alice").shouldBeNull()
		timestampPasswordInClearWarning("http://host/path", null).shouldBeNull()
		timestampPasswordInClearWarning("https://user:secret@host/path", "alice").shouldBeNull()
		importWarnings(null, mapOf("unset" to null)) shouldBe emptyList()
	}

	test("the warnings after an import name each entry that sets a server, but none of its credentials") {
		val server = TimestampServerConfig(url = secretUrl, username = "alice")

		val warnings = importWarnings(
			server,
			mapOf(
				"same" to server,
				"unset" to null,
				"other\nkey" to server.copy(url = secretUrl.replace("token", "token2")),
			),
		)

		warnings.size shouldBe 2
		warnings[0] shouldContain "http://...@host/path?... (set in the global configuration, profile 'same') is reached"
		warnings[1] shouldContain "http://...@host/path?... (set in profile 'other\\u000akey') is reached"
		warnings.forEach { warning ->
			listOf("secret", "token", "user:", "#x").forEach { warning shouldNotContain it }
		}
	}
})

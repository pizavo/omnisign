package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Verifies when [warnIfTimestampPasswordLeftBehind] tells the user that a save stopped using the timestamp server
 * password stored earlier: only when one was stored and the saved configuration names no key for it because it points
 * at another server, since a password stored for one server is never sent to another.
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

	test("warns that the stored password is left behind when the saved configuration points at another server") {
		warning(stored, elsewhere) shouldContain
			"stored for https://tsa.example.com/tsr is not sent to https://other.example.com, which is another server"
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

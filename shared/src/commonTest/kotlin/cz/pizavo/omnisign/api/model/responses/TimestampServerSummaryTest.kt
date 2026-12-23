package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [toSummary] tells a client that a timestamp server has credentials only when it has some to send: a
 * password in memory, or a credential key that belongs to the server, not one that names another; and that it shows
 * the client none of those written into the server's URL.
 */
class TimestampServerSummaryTest : FunSpec({

	val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "alice")

	test("a server with a password in memory or a key of its own has credentials") {
		tsa.copy(runtimePassword = "pw".sensitive()).toSummary().hasCredentials shouldBe true
		tsa.copy(credentialKey = "alice@https://tsa.example.com/tsr").toSummary().hasCredentials shouldBe true
	}

	test("a server with no key, or with the key of another server's password, has none") {
		tsa.toSummary().hasCredentials shouldBe false
		tsa.copy(credentialKey = "alice@https://other.example.com/tsr").toSummary().hasCredentials shouldBe false
	}

	test("a client sees the server's URL without its user information and its query, and any other as it is") {
		tsa.copy(url = "https://bob:secret@tsa.example.com/tsr?key=secret").toSummary().url shouldBe
			"https://...@tsa.example.com/tsr?..."
		tsa.toSummary().url shouldBe tsa.url
	}
})

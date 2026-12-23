package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

/**
 * Unit tests for [ProxyEditState]: how the proxy fields of the settings dialog read the configured
 * proxy, which field a save refuses, the proxy a save writes and the credential key it names, and
 * what the form holds once a save has stored its password.
 */
class ProxyEditStateTest : FunSpec({

	val storedKey = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice")
	val configured = HttpProxyConfig(
		host = "proxy.example",
		port = 3128,
		username = "alice",
		credentialKey = storedKey,
		bypassHosts = listOf("localhost", "*.intra.example"),
	)
	val loaded = ProxyEditState.from(configured, hasStoredPassword = true)

	test("a configuration without a proxy shows the section off and its fields empty") {
		ProxyEditState.from(null) shouldBe ProxyEditState()
		ProxyEditState.from(null).enabled shouldBe false
	}

	test("the fields show the configured proxy, its bypass list separated by commas") {
		loaded.enabled shouldBe true
		loaded.host shouldBe "proxy.example"
		loaded.port shouldBe "3128"
		loaded.username shouldBe "alice"
		loaded.bypassHosts shouldBe "localhost, *.intra.example"
		loaded shouldBe ProxyEditState(
			enabled = true,
			host = "proxy.example",
			port = "3128",
			username = "alice",
			hasStoredPassword = true,
			loaded = configured,
			bypassHosts = "localhost, *.intra.example",
		)
	}

	test("toString hides the proxy's password") {
		loaded.copy(password = Sensitive("s3cret")).toString() shouldNotContain "s3cret"
	}

	test("a save with the section off writes no proxy and refuses none of its fields") {
		val off = loaded.copy(enabled = false, host = "http://proxy", port = "0")

		off.saved.shouldBeNull()
		off.fieldError.shouldBeNull()
		off.storesPassword shouldBe false
	}

	test("the bypass list is split at commas and white space") {
		loaded.copy(bypassHosts = " a.example,b.example  c.example\t,, d.example ").bypassEntries shouldBe
			listOf("a.example", "b.example", "c.example", "d.example")
	}

	test("a save without a new password keeps the stored one's key while host, port and username stay") {
		loaded.copy(host = " PROXY.example ", bypassHosts = "*").saved shouldBe
			configured.copy(host = "PROXY.example", bypassHosts = listOf("*"))
		loaded.keepsStoredPassword shouldBe true
		loaded.leavesStoredPasswordBehind shouldBe false
	}

	test("a save without a new password names no key once the host, port or username changes") {
		mapOf(
			"host" to loaded.copy(host = "other.example"),
			"port" to loaded.copy(port = "8080"),
			"username" to loaded.copy(username = "bob"),
		).forEach { (changed, form) ->
			withClue(changed) {
				form.saved?.credentialKey.shouldBeNull()
				form.keepsStoredPassword shouldBe false
				form.leavesStoredPasswordBehind shouldBe true
			}
		}
	}

	test("a new password is stored under the key of the username, host and port the form names") {
		val form = loaded.copy(port = "8080", username = " bob ", password = Sensitive("s3cret"))

		form.storesPassword shouldBe true
		form.newPasswordKey shouldBe HttpProxyConfig.credentialKeyFor("proxy.example", 8080, "bob")
		form.saved?.credentialKey shouldBe form.newPasswordKey
		form.saved?.username shouldBe "bob"
	}

	test("without a username a save names no key and stores no password") {
		val form = loaded.copy(username = "  ", password = Sensitive("s3cret"))

		form.saved?.username.shouldBeNull()
		form.saved?.credentialKey.shouldBeNull()
		form.storesPassword shouldBe false
		form.keepsStoredPassword shouldBe false
		form.leavesStoredPasswordBehind shouldBe false
	}

	test("without a stored password the form neither keeps nor leaves one behind") {
		val form = loaded.copy(hasStoredPassword = false)

		form.keepsStoredPassword shouldBe false
		form.leavesStoredPasswordBehind shouldBe false
		form.copy(port = "8080").leavesStoredPasswordBehind shouldBe false
	}

	test("a save refuses a host that is not a host name or an IP address") {
		listOf("", " ", "http://proxy.example", "proxy.example:3128", "proxy example").forEach { host ->
			withClue(host) { loaded.copy(host = host).fieldError shouldBe SettingsError.ProxyHostInvalid }
		}
		loaded.copy(host = "10.0.0.1").fieldError.shouldBeNull()
	}

	test("a save refuses a port outside 1 to 65535") {
		listOf("", "0", "65536", "port").forEach { port ->
			withClue(port) { loaded.copy(port = port).fieldError shouldBe SettingsError.ProxyPortInvalid }
		}
		loaded.copy(port = "1").fieldError.shouldBeNull()
		loaded.copy(port = "65535").fieldError.shouldBeNull()
	}

	test("a save refuses the first bypass entry that is not a host name, *. and a domain, or *") {
		loaded.copy(bypassHosts = "*.ok.example, http://bad, worse/").fieldError shouldBe
			SettingsError.ProxyBypassInvalid("http://bad")
		loaded.copy(bypassHosts = "*, *.ok.example, 192.168.0.1").fieldError.shouldBeNull()
	}

	test("a save refuses a password entered without a username, and takes neither alone") {
		loaded.copy(username = "", password = Sensitive("s3cret")).fieldError shouldBe
			SettingsError.ProxyPasswordNeedsUsername
		loaded.copy(password = Sensitive("s3cret")).fieldError.shouldBeNull()
		loaded.copy(username = "").fieldError.shouldBeNull()
	}

	test("once a save stores the password, the form forgets it and names the proxy it wrote") {
		val written = loaded.copy(port = "8080", password = Sensitive("s3cret"))

		val after = written.savedAs(written, passwordKept = true)

		after.password shouldBe Sensitive("")
		after.hasStoredPassword shouldBe true
		after.loaded shouldBe written.saved
		after.keepsStoredPassword shouldBe true
	}

	test("a password changed while the save ran stays in the form, as does one the store did not keep") {
		val written = loaded.copy(password = Sensitive("s3cret"))

		written.copy(password = Sensitive("changed")).savedAs(written, passwordKept = true).password shouldBe
			Sensitive("changed")
		written.copy(username = "bob").savedAs(written, passwordKept = true).password shouldBe Sensitive("s3cret")
		val notKept = written.savedAs(written, passwordKept = false)
		notKept.password shouldBe Sensitive("s3cret")
		notKept.hasStoredPassword shouldBe false
	}

	test("a save without a new password keeps the stored one only while it stays on its proxy") {
		loaded.savedAs(loaded, passwordKept = false).hasStoredPassword shouldBe true
		val moved = loaded.copy(port = "8080")
		moved.savedAs(moved, passwordKept = false).hasStoredPassword shouldBe false
	}
})

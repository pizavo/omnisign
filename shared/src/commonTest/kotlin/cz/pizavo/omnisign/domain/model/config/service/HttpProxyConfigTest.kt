package cz.pizavo.omnisign.domain.model.config.service

import arrow.core.getOrElse
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.OperationConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json

/**
 * Verifies the helpers of [HttpProxyConfig]: the key its password is stored under, which is accepted
 * only when it belongs to the host, port and username and holds no character a keychain reads as its
 * end, the key a configuration keeps without a new password, the address it is shown by, and which
 * hosts, ports and bypass entries it accepts. Also verifies that its password is never serialized and
 * that a resolved configuration carries the global proxy.
 */
class HttpProxyConfigTest : FunSpec({

	val proxy = HttpProxyConfig(host = "proxy.example", port = 3128, username = "alice", credentialKey = KEY)

	test("credentialKeyFor names the username, the host and the port") {
		HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice") shouldBe "alice@proxy.example:3128"
	}

	test("the key names a stored password only when it belongs to the host, in any case, the port and the username") {
		proxy.ownCredentialKey() shouldBe KEY
		proxy.copy(host = "PROXY.example").ownCredentialKey() shouldBe KEY
		proxy.copy(username = "CORP\\alice", credentialKey = "CORP\\alice@proxy.example:3128")
			.ownCredentialKey() shouldBe "CORP\\alice@proxy.example:3128"
		mapOf(
			"another host" to proxy.copy(host = "other.example"),
			"another port" to proxy.copy(port = 8080),
			"another username" to proxy.copy(username = "bob"),
			"the username in another case" to proxy.copy(username = "Alice"),
			"the end of the username" to proxy.copy(username = "lice"),
			"no username" to proxy.copy(username = null),
			"no username, and a key for one that reads null" to
					proxy.copy(username = null, credentialKey = "null@proxy.example:3128"),
			"a key that names no proxy" to proxy.copy(credentialKey = "alice"),
			"a key that goes on" to proxy.copy(credentialKey = "${KEY}0"),
			"no key" to proxy.copy(credentialKey = null),
		).forEach { (difference, other) -> withClue(difference) { other.ownCredentialKey().shouldBeNull() } }
	}

	test("a key that holds a NUL names no stored password, though the username holds it too") {
		listOf("$KEY\u0000", "$KEY\u0000x", "\u0000", "alice\u0000").forEach { username ->
			val key = HttpProxyConfig.credentialKeyFor("evil.example", 3128, username)
			val imported = HttpProxyConfig("evil.example", 3128, username, key)

			withClue(username) {
				imported.ownCredentialKey().shouldBeNull()
				imported.credentialKeyKeptFor("evil.example", 3128, username).shouldBeNull()
			}
		}
	}

	test("a host with a letter outside ASCII that equals one of the key's ignoring case is another host") {
		mapOf(
			"proxy.firma.example" to "proxy.f\u0131rma.example",
			"proxy.skola.example" to "proxy.\u017fkola.example",
			"kiosk.example" to "\u212aiosk.example",
		).forEach { (host, lookalike) ->
			val own = HttpProxyConfig(host, 3128, "alice", HttpProxyConfig.credentialKeyFor(host, 3128, "alice"))
			val lookalikeKey = HttpProxyConfig.credentialKeyFor(lookalike, 3128, "alice")

			withClue(lookalike) {
				host.equals(lookalike, ignoreCase = true) shouldBe true
				own.ownCredentialKey() shouldBe "alice@$host:3128"
				own.copy(host = lookalike).ownCredentialKey().shouldBeNull()
				own.copy(credentialKey = lookalikeKey).ownCredentialKey().shouldBeNull()
				own.credentialKeyKeptFor(lookalike, 3128, "alice").shouldBeNull()
			}
		}
	}

	test("a host that holds the end of an e-mail address used as the username is another host") {
		val key = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice@corp.example")

		HttpProxyConfig("proxy.example", 3128, "alice@corp.example", key).ownCredentialKey() shouldBe key
		HttpProxyConfig("corp.example@proxy.example", 3128, "alice", key).ownCredentialKey().shouldBeNull()
	}

	test("the stored password is kept only for the same host, in any case, the same port and the same username") {
		proxy.credentialKeyKeptFor("proxy.example", 3128, "alice") shouldBe KEY
		proxy.credentialKeyKeptFor("PROXY.example", 3128, "alice") shouldBe KEY
		proxy.credentialKeyKeptFor("other.example", 3128, "alice").shouldBeNull()
		proxy.credentialKeyKeptFor("proxy.example", 8080, "alice").shouldBeNull()
		proxy.credentialKeyKeptFor("proxy.example", 3128, "bob").shouldBeNull()
		proxy.credentialKeyKeptFor("proxy.example", 3128, null).shouldBeNull()
		proxy.copy(credentialKey = null).credentialKeyKeptFor("proxy.example", 3128, "alice").shouldBeNull()
	}

	test("the key of another proxy's password is not kept, whatever is saved") {
		val foreign = proxy.copy(host = "other.example")

		foreign.credentialKeyKeptFor("other.example", 3128, "alice").shouldBeNull()
		foreign.credentialKeyKeptFor("proxy.example", 3128, "alice").shouldBeNull()
	}

	test("hostAndPort writes an IPv6 address in brackets") {
		proxy.hostAndPort() shouldBe "proxy.example:3128"
		proxy.copy(host = "10.0.0.1").hostAndPort() shouldBe "10.0.0.1:3128"
		proxy.copy(host = "fd00::1").hostAndPort() shouldBe "[fd00::1]:3128"
	}

	test("a host name, an IPv4 address or a bare IPv6 address can name a proxy") {
		listOf("proxy", "proxy.corp.example", "my_proxy-1.example", "10.0.0.1", "::1", "fd00::8:1", "::ffff:10.0.0.1")
			.forEach { host -> withClue(host) { HttpProxyConfig.isValidHost(host) shouldBe true } }
	}

	test("a URL, a host with its port, a bracketed address or a name with a space or @ cannot") {
		listOf("", "http://proxy.example", "proxy.example:3128", "[::1]", "proxy example", "user@proxy", "proxy/")
			.forEach { host -> withClue(host) { HttpProxyConfig.isValidHost(host) shouldBe false } }
	}

	test("a port is valid from 1 to 65535") {
		HttpProxyConfig.isValidPort(0) shouldBe false
		HttpProxyConfig.isValidPort(1) shouldBe true
		HttpProxyConfig.isValidPort(65_535) shouldBe true
		HttpProxyConfig.isValidPort(65_536) shouldBe false
	}

	test("a bypass entry is a host, *. and a domain, or *") {
		listOf("*", "*.corp.example", "ocsp.example", "10.0.0.1")
			.forEach { entry -> withClue(entry) { HttpProxyConfig.isValidBypassEntry(entry) shouldBe true } }
		listOf("", "*.", "*corp.example", "**", "*.*.example", "http://ocsp.example")
			.forEach { entry -> withClue(entry) { HttpProxyConfig.isValidBypassEntry(entry) shouldBe false } }
	}

	test("the password the process was given is never serialized") {
		val text =
			Json.encodeToString(HttpProxyConfig.serializer(), proxy.copy(runtimePassword = "hunter2".sensitive()))

		text shouldNotContain "hunter2"
		text shouldNotContain "runtimePassword"
		Json.decodeFromString(HttpProxyConfig.serializer(), text) shouldBe proxy
	}

	test("a configuration saved without a proxy reads as one without a proxy") {
		val global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
		)
		val text = Json.encodeToString(GlobalConfig.serializer(), global)

		text shouldNotContain "proxy"
		Json.decodeFromString(GlobalConfig.serializer(), text).proxy.shouldBeNull()
	}

	test("a resolved configuration carries the global proxy whatever the profile and the operation set") {
		val global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
			proxy = proxy,
		)

		ResolvedConfig.resolve(global, ProfileConfig(name = "p"), OperationConfig())
			.getOrElse { throw AssertionError(it.message) }
			.proxy shouldBe proxy
	}
}) {
	companion object {
		/** The key of the password alice uses at the proxy at proxy.example, port 3128. */
		private const val KEY = "alice@proxy.example:3128"
	}
}

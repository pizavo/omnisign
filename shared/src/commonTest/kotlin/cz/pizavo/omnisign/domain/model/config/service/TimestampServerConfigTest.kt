package cz.pizavo.omnisign.domain.model.config.service

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Behavioral tests for the credential key helpers of [TimestampServerConfig]: the key a new password is stored under,
 * which names the username and the server's URL, whether two URLs point at the same server, whether the key a
 * configuration names belongs to its server, however the key is made up, and the key a configuration keeps without a
 * new password, which stays only while its URL points at the server it was stored for.
 * Also verifies which servers [TimestampServerConfig.sendsPasswordInClear] finds to receive their password in
 * clear text.
 */
class TimestampServerConfigTest : FunSpec({

	test("credentialKeyFor names the username and the server's URL") {
		TimestampServerConfig.credentialKeyFor("https://tsa.example.com/tsr", "alice") shouldBe
			"alice@https://tsa.example.com/tsr"
	}

	test("sameServer compares origins, whatever the case, the path and a default port written out") {
		val tsa = "https://tsa.example.com"

		TimestampServerConfig.sameServer("$tsa/tsr", "HTTPS://TSA.example.com:443/b?c#d") shouldBe true
		TimestampServerConfig.sameServer("http://tsa.example.com", "http://user@tsa.example.com:80/") shouldBe true
		TimestampServerConfig.sameServer(tsa, "http://tsa.example.com") shouldBe false
		TimestampServerConfig.sameServer(tsa, "$tsa:8443") shouldBe false
		TimestampServerConfig.sameServer(tsa, "https://other.example.com") shouldBe false
		TimestampServerConfig.sameServer("https://tsa.example.com@other.example.com", tsa) shouldBe false
	}

	test("sameServer matches a URL it cannot read only to the same text") {
		TimestampServerConfig.sameServer("tsa.example.com", "tsa.example.com") shouldBe true
		TimestampServerConfig.sameServer("tsa.example.com", "https://tsa.example.com") shouldBe false
		TimestampServerConfig.sameServer("tsa.example.com", "other.example.com") shouldBe false
		TimestampServerConfig.sameServer("""https://a\@tsa.example.com""", "https://tsa.example.com") shouldBe false
	}

	test("sameServer reads an origin from a scheme with no known default port only where the URL names its port") {
		TimestampServerConfig.sameServer("ftp://tsa.example.com:21/a", "FTP://TSA.example.com:21/b") shouldBe true
		TimestampServerConfig.sameServer("ftp://tsa.example.com/a", "ftp://tsa.example.com/b") shouldBe false
		TimestampServerConfig.sameServer("ftp://tsa.example.com/a", "ftp://tsa.example.com:21/a") shouldBe false
	}

	test("ownCredentialKey is the key while it names this server, whatever the path and the username") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "alice")

		listOf(
			"alice@https://tsa.example.com/tsr",
			"alice@https://tsa.example.com/moved?a=b#c",
			"alice@HTTPS://TSA.example.com:443",
			"bob@https://tsa.example.com/tsr",
			"alice@corp.example@https://tsa.example.com/tsr",
			"alice@https://login@tsa.example.com/tsr",
			"https://tsa.example.com/tsr",
		).forEach { key -> withClue(key) { tsa.copy(credentialKey = key).ownCredentialKey() shouldBe key } }
	}

	test("ownCredentialKey is the key for a server whose URL cannot be read while the key holds the same text") {
		val tsa = TimestampServerConfig(url = "https://tsa_1.example.com/tsr", username = "alice")

		tsa.copy(credentialKey = "alice@https://tsa_1.example.com/tsr").ownCredentialKey() shouldBe
			"alice@https://tsa_1.example.com/tsr"
		tsa.copy(credentialKey = "alice@https://tsa_1.example.com/other").ownCredentialKey().shouldBeNull()
	}

	test("ownCredentialKey is none when the key names another host, port or scheme") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "alice")

		listOf(
			"alice@https://other.example.com/tsr",
			"alice@https://tsa.example.com:8443/tsr",
			"alice@http://tsa.example.com/tsr",
			"alice@https://tsa.example.com.other.example/tsr",
			"alice@ https://tsa.example.com/tsr",
			"://",
		).forEach { key -> withClue(key) { tsa.copy(credentialKey = key).ownCredentialKey().shouldBeNull() } }
		tsa.ownCredentialKey().shouldBeNull()
	}

	test("no key made for one server is taken for one of another, whatever username, path or user it holds") {
		val servers = listOf("https://tsa.example.com", "https://other.example.com")
		val usernames = servers.flatMap { listOf("alice", "a@b", it, "alice@$it/tsr", "$it@", "@$it", "$it/@x") }
		val tails = servers.flatMap { listOf("", "/tsr", "/@$it", "/x@$it/tsr", "?u=a@$it", "#@$it", "@$it") }

		for ((owner, other) in listOf(servers, servers.reversed())) for (username in usernames) for (tail in tails) {
			val key = TimestampServerConfig.credentialKeyFor("$owner$tail", username)
			withClue(key) {
				TimestampServerConfig(url = "$other/tsr", username = username, credentialKey = key)
					.ownCredentialKey().shouldBeNull()
			}
		}
	}

	test("ownCredentialKey is a key that names no server, as earlier versions made them of the username alone") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "alice")

		listOf("alice", "alice@corp.example", "CORP\\alice", "alice:pw//x", "").forEach { key ->
			withClue(key) {
				TimestampServerConfig.isUsernameAlone(key) shouldBe true
				tsa.copy(credentialKey = key).ownCredentialKey() shouldBe key
			}
		}
	}

	test("a key that names a server is none of an earlier version, also when it is the username") {
		val key = "alice@https://other.example.com/tsr"

		TimestampServerConfig.isUsernameAlone(key) shouldBe false
		TimestampServerConfig(url = "https://tsa.example.com/tsr", username = key, credentialKey = key)
			.ownCredentialKey().shouldBeNull()
	}

	test("a key with a NUL, up to which the keychain of Windows reads it, belongs to no server") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "alice")

		listOf("alice\u0000", "alice\u0000@https://tsa.example.com/tsr").forEach { key ->
			TimestampServerConfig.isUsernameAlone(key) shouldBe false
			tsa.copy(credentialKey = key).ownCredentialKey().shouldBeNull()
		}
	}

	test("credentialKeyKeptFor keeps the key while the URL stays on its server, and drops it on another") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "alice", credentialKey = "k")

		tsa.credentialKeyKeptFor("https://tsa.example.com/tsr") shouldBe "k"
		tsa.credentialKeyKeptFor("https://TSA.example.com:443/other") shouldBe "k"
		tsa.credentialKeyKeptFor("https://other.example.com/tsr").shouldBeNull()
		tsa.copy(credentialKey = null).credentialKeyKeptFor("https://tsa.example.com/tsr").shouldBeNull()
	}

	test("credentialKeyKeptFor drops the key of another server, also for a URL on that server") {
		val tsa = TimestampServerConfig(
			url = "https://tsa.example.com/tsr", username = "alice", credentialKey = "alice@https://other.example.com",
		)

		tsa.credentialKeyKeptFor("https://tsa.example.com/tsr").shouldBeNull()
		tsa.credentialKeyKeptFor("https://other.example.com").shouldBeNull()
	}

	test("sendsPasswordInClear holds for a plain http URL with a username, whatever the case of the scheme") {
		TimestampServerConfig.sendsPasswordInClear("http://tsa.example.com/tsr", "alice") shouldBe true
		TimestampServerConfig.sendsPasswordInClear("  HTTP://tsa.example.com", "alice") shouldBe true
		TimestampServerConfig(url = "http://tsa.example.com", username = "alice").sendsPasswordInClear() shouldBe true
	}

	test("sendsPasswordInClear does not hold for https, for no username or for no URL") {
		TimestampServerConfig.sendsPasswordInClear("https://tsa.example.com/tsr", "alice") shouldBe false
		TimestampServerConfig.sendsPasswordInClear("http://tsa.example.com/tsr", null) shouldBe false
		TimestampServerConfig.sendsPasswordInClear("http://tsa.example.com/tsr", " ") shouldBe false
		TimestampServerConfig.sendsPasswordInClear(null, "alice") shouldBe false
		TimestampServerConfig.sendsPasswordInClear("tsa.example.com/http://", "alice") shouldBe false
		TimestampServerConfig(url = "https://tsa.example.com", username = "alice").sendsPasswordInClear() shouldBe false
	}
})

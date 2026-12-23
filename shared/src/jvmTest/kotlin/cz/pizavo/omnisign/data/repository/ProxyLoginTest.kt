package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials
import org.apache.hc.core5.http.HttpHost

/**
 * Verifies which proxy a [ProxyLogin] answers and the credentials it gives each scheme: NT
 * credentials with the domain of a `DOMAIN\user` username for `NTLM`, and the username as written
 * for every other scheme and for a `user@domain` username.
 */
@Suppress("DEPRECATION")
class ProxyLoginTest : FunSpec({

	val login = ProxyLogin("proxy.example", 3128, "CORP\\alice", Sensitive("secret"))

	test("a login answers its proxy's host in any case and port, and no other") {
		login.matches("PROXY.Example", 3128) shouldBe true
		login.matches("proxy.example", 8080) shouldBe false
		login.matches("other.example", 3128) shouldBe false
	}

	test("an internationalized host matches in its own spelling and in the xn-- one, which HttpClient decodes") {
		val spellings = listOf("proxy.bücher.example", "PROXY.BÜCHER.example", "proxy.xn--bcher-kva.example")

		spellings.map { login.copy(host = it) }.forEach { set ->
			spellings.forEach { set.matches(HttpHost("http", it, 3128).hostName, 3128) shouldBe true }
			set.matches("proxy.bucher.example", 3128) shouldBe false
			set.matches(null, 3128) shouldBe false
		}
	}

	test("a login is sent in NTLM, Digest and Basic, in that order, and one without a password in Basic alone") {
		login.schemes() shouldBe listOf("NTLM", "Digest", "Basic")
		login.copy(password = Sensitive("")).schemes() shouldBe listOf("Basic")
	}

	test("a proxy with a login gets Negotiate last, and one without a login gets it alone") {
		proxyAuthSchemes(login) shouldBe listOf("NTLM", "Digest", "Basic", "Negotiate")
		proxyAuthSchemes(login.copy(password = Sensitive(""))) shouldBe listOf("Basic", "Negotiate")
		proxyAuthSchemes(null) shouldBe listOf("Negotiate")
	}

	test("a server is answered in the schemes DSS uses, and never in Negotiate or NTLM") {
		SERVER_AUTH_SCHEMES shouldBe listOf("Bearer", "Digest", "Basic")
		ProxyAuthDataLoader().targetPreferredAuthSchemes shouldBe SERVER_AUTH_SCHEMES
	}

	test("NTLM gets the user and the domain a DOMAIN\\user username names, and the password") {
		val credentials = login.credentialsFor("NTLM")
			.shouldBeInstanceOf<org.apache.hc.client5.http.auth.NTCredentials>()

		credentials.userName shouldBe "alice"
		credentials.domain shouldBe "CORP"
		String(credentials.password) shouldBe "secret"
	}

	test("NTLM is matched in any case, as AuthScope writes a scheme in capitals") {
		login.credentialsFor("ntlm").shouldBeInstanceOf<org.apache.hc.client5.http.auth.NTCredentials>()
	}

	test("NTLM gets a user@domain username as written, with no domain, as Windows sends a principal name") {
		val credentials = login.copy(username = "alice@corp.example").credentialsFor("NTLM")
			.shouldBeInstanceOf<org.apache.hc.client5.http.auth.NTCredentials>()

		credentials.userName shouldBe "alice@corp.example"
		credentials.domain.shouldBeNull()
	}

	test("NTLM gets a username without a domain as written, with no domain") {
		val credentials = login.copy(username = "alice").credentialsFor("NTLM")
			.shouldBeInstanceOf<org.apache.hc.client5.http.auth.NTCredentials>()

		credentials.userName shouldBe "alice"
		credentials.domain.shouldBeNull()
	}

	test("Basic and Digest get the username as written and the password") {
		for (scheme in listOf("BASIC", "DIGEST", null)) {
			val credentials = login.credentialsFor(scheme).shouldBeInstanceOf<UsernamePasswordCredentials>()

			credentials.userName shouldBe "CORP\\alice"
			String(credentials.userPassword) shouldBe "secret"
		}
	}

	test("a login never shows its password") {
		login.toString().contains("secret") shouldBe false
	}
})

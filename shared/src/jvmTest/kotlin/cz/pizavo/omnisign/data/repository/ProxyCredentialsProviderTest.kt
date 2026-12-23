package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.apache.hc.client5.http.auth.AuthScope
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.HttpHost
import kotlin.time.TestTimeSource

/**
 * Verifies that a [ProxyCredentialsProvider] gives the proxy of a request its own login, in the form
 * of the scheme it asks for and only while the guard allows it, and leaves every other host to the
 * credentials DSS keeps for it.
 */
@Suppress("DEPRECATION")
class ProxyCredentialsProviderTest : FunSpec({

	val proxy = HttpHost("http", "proxy.example", 3128)
	val tsa = HttpHost("http", "tsa.example", 80)
	val tsaCredentials = UsernamePasswordCredentials("tsa-user", "tsa-secret".toCharArray())
	val foreign = UsernamePasswordCredentials("other", "other-secret".toCharArray())
	val targets = BasicCredentialsProvider().apply {
		setCredentials(AuthScope(tsa), tsaCredentials)
		setCredentials(AuthScope(proxy), foreign)
	}
	val provider = ProxyCredentialsProvider(targets)
	val login = ProxyLogin("proxy.example", 3128, "CORP\\alice", Sensitive("secret"))

	/** The context of a request through the proxy of [login], whose sending [guard] decides on. */
	fun contextOf(login: ProxyLogin, guard: ProxyLoginGuard = ProxyLoginGuard(TestTimeSource())) =
		HttpClientContext.create().apply {
			setAttribute(ProxyLoginAttempt.ATTRIBUTE, ProxyLoginAttempt(login, guard))
		}

	test("a proxy's NTLM challenge gets NT credentials from the proxy's own login") {
		val credentials = provider.getCredentials(AuthScope(proxy, null, "NTLM"), contextOf(login))
			.shouldBeInstanceOf<org.apache.hc.client5.http.auth.NTCredentials>()

		credentials.userName shouldBe "alice"
		credentials.domain shouldBe "CORP"
	}

	test("a proxy's Basic challenge gets the proxy's own login as written") {
		val credentials = provider.getCredentials(AuthScope(proxy, "proxy", "Basic"), contextOf(login))
			.shouldBeInstanceOf<UsernamePasswordCredentials>()

		credentials.userName shouldBe "CORP\\alice"
	}

	test("a proxy's challenge in a scheme its login is not sent in gets no credentials") {
		provider.getCredentials(AuthScope(proxy, null, "Negotiate"), contextOf(login)).shouldBeNull()
		provider.getCredentials(AuthScope(proxy, null, "NTLM"), contextOf(login.copy(password = Sensitive(""))))
			.shouldBeNull()
	}

	test("a proxy whose login is withheld gets no credentials, also none DSS keeps for its address") {
		val guard = ProxyLoginGuard(TestTimeSource())
		guard.admit(login)
		guard.refused(login)

		provider.getCredentials(AuthScope(proxy, "proxy", "Basic"), contextOf(login, guard)).shouldBeNull()
	}

	test("a timestamp server keeps the credentials DSS gives it") {
		provider.getCredentials(AuthScope(tsa, null, "Basic"), contextOf(login)) shouldBeSameInstanceAs tsaCredentials
		provider.getCredentials(AuthScope(tsa, null, "Basic"), null) shouldBeSameInstanceAs tsaCredentials
	}

	test("a host with neither a login nor credentials gets none") {
		provider.getCredentials(AuthScope(HttpHost("http", "elsewhere.example", 3128), null, "NTLM"), contextOf(login))
			.shouldBeNull()
	}
})

package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.util.NATIVE_GSS_PROPERTY
import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.service.http.commons.HostConnection
import eu.europa.esig.dss.service.http.commons.UserCredentials
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier
import org.apache.hc.client5.http.ssl.TrustAllStrategy
import org.ietf.jgss.GSSException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import javax.security.auth.Subject
import javax.security.auth.x500.X500Principal

/**
 * Verifies how a [ProxyAuthDataLoader] signs in. A proxy whose login is set gets it in whichever of
 * `NTLM`, `Digest` and `Basic` it offers, in that order: an NTLM handshake with the user and domain of
 * a `DOMAIN\user` username, or the username as written. `Negotiate` comes last there and alone for a
 * proxy without a login: a token for the service `HTTP@` the proxy's host, made by the operating
 * system's GSS-API or under the login of the ticket cache. A server gets neither, whether it asks
 * with a `401` or a `407`, and is reached directly, through a proxy or through a tunnel.
 *
 * Every proxy is a [FakeAuthProxy] on the loopback interface, which checks the NTLM response against
 * the password and answers each request it lets through itself, and the target is a port there that
 * nothing listens on, so nothing leaves the machine. A server is a [FakeChallengingServer] there.
 * The GSS-API ([FakeGssManager]) and the ticket cache are fakes ([ProxyKerberos]): no spec uses the
 * machine's real Windows or Kerberos login. Where no proxy is configured, the selector the loader
 * asks is a fake as well, so that the JVM's default selector is never changed.
 */
class ProxyAuthDataLoaderTest : FunSpec({

	val target = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"

	/** A [ProxyKerberos] that must never be asked for a login, as a scheme other than `Negotiate` is expected. */
	val noKerberos = ProxyKerberos(
		gssManager = { error("The GSS-API must not be asked") },
		nativeGss = false,
		ticketCacheLogin = { null },
	)

	/** A [ProxyKerberos] whose GSS-API is [gss], standing in for the operating system's own. */
	fun systemKerberos(gss: FakeGssManager) =
		ProxyKerberos(gssManager = { gss }, nativeGss = true, ticketCacheLogin = { null })

	/** DSS's settings of the proxy at [proxyHost] and [proxyPort], for http and https alike, with its login. */
	fun settings(proxyHost: String, proxyPort: Int, username: String?, password: String?) = ProxyConfig().apply {
		val properties = ProxyProperties().apply {
			host = proxyHost
			port = proxyPort
			user = username
			setPassword(password?.toCharArray())
		}
		httpProperties = properties
		httpsProperties = properties
	}

	/** A loader with [kerberos] that goes through [proxy] as the configuration sets it, logging in as [username]. */
	fun loader(
		proxy: FakeAuthProxy,
		username: String? = null,
		password: String? = null,
		kerberos: ProxyKerberos = noKerberos,
		contentType: String? = null,
	) = ProxyAuthDataLoader(contentType, kerberos).apply {
		DssServiceFactory.applyTimeout(this, TIMEOUT_MS)
		proxyConfig = settings(proxy.host, proxy.port, username, password)
	}

	/**
	 * A loader with [kerberos] that reaches [server] directly or, with [throughProxy], as the proxy the
	 * configuration sets, logging in to it as alice, and that trusts the certificate of its tunnel.
	 */
	fun serverLoader(server: FakeChallengingServer, kerberos: ProxyKerberos, throughProxy: Boolean) =
		ProxyAuthDataLoader(kerberos = kerberos, proxySelector = { ProxySelector.of(null) }).apply {
			DssServiceFactory.applyTimeout(this, TIMEOUT_MS)
			setTrustStrategy(TrustAllStrategy.INSTANCE)
			setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
			if (throughProxy) proxyConfig = settings(server.host, server.port, "alice", PASSWORD)
		}

	test("an NTLM proxy gets a type 1 message, then the type 3 message of the DOMAIN\\user login on that connection") {
		FakeAuthProxy(listOf("NTLM"), ntlmPassword = PASSWORD, body = BODY).use { proxy ->
			loader(proxy, "CORP\\alice", PASSWORD).get("$target/ca.crl") shouldBe BODY

			proxy.schemesUsed shouldContainExactly listOf("NTLM", "NTLM")
			proxy.ntlmLogins.map { it.user to it.domain } shouldContainExactly listOf("alice" to "CORP")
			proxy.requests shouldContainExactly listOf("GET $target/ca.crl HTTP/1.1")
		}
	}

	test("an NTLM login opens a tunnel on one connection, also when the proxy closed the one it asked for it on") {
		listOf(false, true).forEach { closesAfterChallenge ->
			withClue("closes after its first 407: $closesAfterChallenge") {
				FakeAuthProxy(
					listOf("NTLM"),
					ntlmPassword = PASSWORD,
					body = BODY,
					closesAfterChallenge = closesAfterChallenge,
					opensTunnels = true,
				).use { proxy ->
					val loader = loader(proxy, "CORP\\alice", PASSWORD)
						.apply { setTrustStrategy(TrustAllStrategy.INSTANCE) }

					loader.get("https://ca.test/ca.crl") shouldBe BODY

					proxy.schemesUsed shouldContainExactly listOf("NTLM", "NTLM")
					proxy.ntlmLogins shouldContainExactly
							listOf(FakeAuthProxy.NtlmLogin("alice", "CORP", connection = proxy.connectionCount))
					proxy.requests shouldContainExactly
							listOf("CONNECT ca.test:443 HTTP/1.1", "GET /ca.crl HTTP/1.1")
				}
			}
		}
	}

	test("an NTLM proxy gets a user@domain username as written, with no domain") {
		FakeAuthProxy(listOf("NTLM"), ntlmPassword = PASSWORD, body = BODY).use { proxy ->
			loader(proxy, "alice@corp.example", PASSWORD).get("$target/ca.crl") shouldBe BODY

			proxy.ntlmLogins.map { it.user to it.domain } shouldContainExactly listOf("alice@corp.example" to "")
		}
	}

	test("an NTLM proxy refuses a response made from another password, and the loader does not try again") {
		FakeAuthProxy(listOf("NTLM"), ntlmPassword = PASSWORD, body = BODY).use { proxy ->
			shouldThrowAny { loader(proxy, "CORP\\alice", "wrong").get("$target/ca.crl") }

			proxy.ntlmLogins.shouldBeEmpty()
			proxy.schemesUsed shouldContainExactly listOf("NTLM", "NTLM")
		}
	}

	test("a proxy that offers Basic and NTLM gets NTLM") {
		FakeAuthProxy(
			listOf("Basic realm=\"proxy\"", "NTLM"),
			ntlmPassword = PASSWORD,
			basicCredentials = "CORP\\alice:$PASSWORD",
			body = BODY,
		).use { proxy ->
			loader(proxy, "CORP\\alice", PASSWORD).get("$target/ca.crl") shouldBe BODY

			proxy.schemesUsed shouldContainExactly listOf("NTLM", "NTLM")
		}
	}

	test("without a configured proxy, the proxy the selector names gets the login the selector knows") {
		FakeAuthProxy(listOf("Basic realm=\"proxy\""), basicCredentials = "alice:$PASSWORD", body = BODY)
			.use { proxy ->
				val login = ProxyLogin(proxy.host, proxy.port, "alice", Sensitive(PASSWORD))
				val loader = ProxyAuthDataLoader(kerberos = noKerberos, proxySelector = { selectorOf(proxy, login) })
				DssServiceFactory.applyTimeout(loader, TIMEOUT_MS)

				loader.get("$target/ca.crl") shouldBe BODY

				proxy.schemesUsed shouldContainExactly listOf("Basic")
				proxy.requests shouldContainExactly listOf("GET $target/ca.crl HTTP/1.1")
			}
	}

	test("a proxy that offers only Basic gets the username as written") {
		FakeAuthProxy(listOf("Basic realm=\"proxy\""), basicCredentials = "CORP\\alice:$PASSWORD", body = BODY)
			.use { proxy ->
				loader(proxy, "CORP\\alice", PASSWORD).get("$target/ca.crl") shouldBe BODY

				proxy.schemesUsed shouldContainExactly listOf("Basic")
			}
	}

	test("a Negotiate proxy gets the token the system's GSS-API makes for HTTP@ its host, without a password") {
		val gss = FakeGssManager(TOKEN)
		val kerberos = ProxyKerberos(
			gssManager = { gss },
			nativeGss = true,
			ticketCacheLogin = { error("The ticket cache must not be read where the GSS-API is the system's") },
		)
		FakeAuthProxy(listOf("Negotiate"), body = BODY).use { proxy ->
			loader(proxy, kerberos = kerberos).get("$target/ca.crl") shouldBe BODY

			proxy.schemesUsed shouldContainExactly listOf("Negotiate")
			proxy.negotiateTokens.map { it.toList() } shouldContainExactly listOf(TOKEN.toList())
			gss.names shouldContainOnly listOf("HTTP@${proxy.host}")
			gss.subjects shouldContainExactly listOf(null)
		}
	}

	test("a proxy whose login is set gets it, however early it offers Negotiate, and the GSS-API is not asked") {
		mapOf(
			listOf("Negotiate", "NTLM", "Basic realm=\"proxy\"") to listOf("NTLM", "NTLM"),
			listOf("Negotiate", "Basic realm=\"proxy\"") to listOf("Basic"),
		).forEach { (offers, answered) ->
			withClue(offers) {
				val gss = FakeGssManager(TOKEN)
				FakeAuthProxy(
					offers, ntlmPassword = PASSWORD, basicCredentials = "CORP\\alice:$PASSWORD", body = BODY,
				).use { proxy ->
					loader(proxy, "CORP\\alice", PASSWORD, systemKerberos(gss)).get("$target/ca.crl") shouldBe BODY

					proxy.schemesUsed shouldContainExactly answered
					gss.names.shouldBeEmpty()
				}
			}
		}
	}

	test("a proxy whose login is set gets it in Digest before Basic") {
		FakeAuthProxy(
			listOf("Basic realm=\"proxy\"", DIGEST_OFFER), basicCredentials = "alice:$PASSWORD", body = BODY,
		).use { proxy ->
			shouldThrow<DSSExternalResourceException> { loader(proxy, "alice", PASSWORD).get("$target/ca.crl") }

			proxy.schemesUsed shouldContainExactly listOf("Digest")
		}
	}

	test("a proxy that offers Negotiate alone gets it even where its login is set") {
		FakeAuthProxy(listOf("Negotiate"), body = BODY).use { proxy ->
			loader(proxy, "CORP\\alice", PASSWORD, systemKerberos(FakeGssManager(TOKEN)))
				.get("$target/ca.crl") shouldBe BODY

			proxy.schemesUsed shouldContainExactly listOf("Negotiate")
		}
	}

	test("a proxy without a login gets Negotiate, whatever else it offers") {
		FakeAuthProxy(listOf("NTLM", DIGEST_OFFER, "Basic realm=\"proxy\"", "Negotiate"), body = BODY).use { proxy ->
			loader(proxy, kerberos = systemKerberos(FakeGssManager(TOKEN))).get("$target/ca.crl") shouldBe BODY

			proxy.schemesUsed shouldContainExactly listOf("Negotiate")
		}
	}

	test("a login without a password is sent in Basic alone, never as a failed NTLM or Digest logon") {
		mapOf(
			listOf("Negotiate", "NTLM", DIGEST_OFFER, "Basic realm=\"proxy\"") to listOf("Basic"),
			listOf("NTLM", DIGEST_OFFER) to emptyList(),
		).forEach { (offers, answered) ->
			withClue(offers) {
				FakeAuthProxy(offers, basicCredentials = "alice:", body = BODY).use { proxy ->
					val login = ProxyLogin(proxy.host, proxy.port, "alice", Sensitive(""))
					val loader = ProxyAuthDataLoader(kerberos = noKerberos, proxySelector = { selectorOf(proxy, login) })
					DssServiceFactory.applyTimeout(loader, TIMEOUT_MS)

					val answer = runCatching { loader.get("$target/ca.crl") }

					proxy.schemesUsed shouldContainExactly answered
					answer.isSuccess shouldBe answered.isNotEmpty()
				}
			}
		}
	}

	test("with the JDK's own Kerberos the token is made under the login the ticket cache holds") {
		val ticketCache = Subject().apply { principals += X500Principal("CN=alice") }
		val gss = FakeGssManager(TOKEN)
		val kerberos = ProxyKerberos(gssManager = { gss }, nativeGss = false, ticketCacheLogin = { ticketCache })
		FakeAuthProxy(listOf("Negotiate"), body = BODY).use { proxy ->
			loader(proxy, kerberos = kerberos).get("$target/ca.crl") shouldBe BODY

			gss.subjects.single() shouldBeSameInstanceAs ticketCache
		}
	}

	test("without a login in the ticket cache Negotiate is not answered, and the GSS-API is not asked") {
		FakeAuthProxy(listOf("Negotiate"), body = BODY).use { proxy ->
			shouldThrow<DSSExternalResourceException> { loader(proxy, kerberos = noKerberos).get("$target/ca.crl") }

			proxy.schemesUsed.shouldBeEmpty()
		}
	}

	test("a Negotiate token the GSS-API cannot make leaves the proxy's refusal, with or without a ticket cache") {
		val failing = FakeGssManager(TOKEN, failure = GSSException(GSSException.NO_CRED))
		val ticketCache = Subject().apply { principals += X500Principal("CN=alice") }
		listOf(
			systemKerberos(failing),
			ProxyKerberos(gssManager = { failing }, nativeGss = false, ticketCacheLogin = { ticketCache }),
		).forEach { kerberos ->
			withClue("native ${kerberos.nativeGss}") {
				FakeAuthProxy(listOf("Negotiate"), body = BODY).use { proxy ->
					shouldThrow<DSSExternalResourceException> {
						loader(proxy, kerberos = kerberos).get("$target/ca.crl")
					}

					proxy.schemesUsed.shouldBeEmpty()
				}
			}
		}
		failing.names shouldContainOnly listOf("HTTP@127.0.0.1")
	}

	test("a server gets its own login in Basic, never a Kerberos token or the proxy's login, however it is reached") {
		val offers = listOf("Negotiate", "NTLM", "Basic realm=\"tsa\"")
		val tsa = FakeChallengingServer.basic(TSA_LOGIN)
		val proxyLogin = FakeChallengingServer.basic("alice:$PASSWORD")
		for (way in listOf("directly", "through a proxy", "through a tunnel")) {
			withClue(way) {
				val gss = FakeGssManager(TOKEN)
				FakeChallengingServer(
					status = 401,
					offers = offers,
					credentials = TSA_LOGIN,
					proxyCredentials = if (way == "directly") null else "alice:$PASSWORD",
					body = BODY,
				).use { server ->
					val loader = serverLoader(server, systemKerberos(gss), throughProxy = way != "directly")
					val (scheme, host, port) = when (way) {
						"directly" -> Triple("http", server.host, server.port)
						"through a proxy" -> Triple("http", "tsa.example", 80)
						else -> Triple("https", FakeChallengingServer.TUNNEL_HOST, 443)
					}
					loader.addAuthentication(
						HostConnection(host, port),
						UserCredentials("tsa-user", "tsa-secret".toCharArray()),
					)

					loader.get("$scheme://$host:$port/tsa") shouldBe BODY

					server.requests.mapNotNull { it.authorization } shouldContainExactly listOf(tsa)
					server.requests.mapNotNull { it.proxyAuthorization }.toSet() shouldBe
							if (way == "directly") emptySet() else setOf(proxyLogin)
					if (way == "through a tunnel") {
						server.requests.filter { it.proxyAuthorization != null }.map { it.line }.toSet() shouldBe
								setOf("CONNECT ${FakeChallengingServer.TUNNEL_HOST}:443 HTTP/1.1")
					}
					gss.names.shouldBeEmpty()
				}
			}
		}
	}

	test("a server that asks for Kerberos or NTLM alone gets nothing, however it is reached") {
		for (throughProxy in listOf(false, true)) {
			withClue("through a proxy: $throughProxy") {
				val gss = FakeGssManager(TOKEN)
				FakeChallengingServer(status = 401, offers = listOf("Negotiate", "NTLM")).use { server ->
					val url = if (throughProxy) "http://tsa.example/tsa" else "http://${server.host}:${server.port}/tsa"

					shouldThrow<DSSExternalResourceException> {
						serverLoader(server, systemKerberos(gss), throughProxy).get(url)
					}

					server.requests.single().run { listOfNotNull(authorization, proxyAuthorization) }.shouldBeEmpty()
					gss.names.shouldBeEmpty()
				}
			}
		}
	}

	test("a 407 from a server that is no proxy is an ordinary failure, and is answered with nothing") {
		val offers = listOf("Negotiate", "NTLM", DIGEST_OFFER, "Basic realm=\"proxy\"")
		for (tunnelled in listOf(false, true)) {
			withClue("through a tunnel: $tunnelled") {
				val gss = FakeGssManager(TOKEN)
				FakeChallengingServer(
					status = 407,
					offers = offers,
					proxyCredentials = if (tunnelled) "alice:$PASSWORD" else null,
				).use { server ->
					val url = if (tunnelled) {
						"https://${FakeChallengingServer.TUNNEL_HOST}/tsa"
					} else {
						"http://${server.host}:${server.port}/tsa"
					}
					val loader = serverLoader(server, systemKerberos(gss), throughProxy = tunnelled)

					shouldThrow<DSSExternalResourceException> { loader.post(url, byteArrayOf(1, 2, 3)) }
						.message shouldContain "407"

					val toServer = server.requests.filterNot { it.line.startsWith("CONNECT ") }
					toServer.single().run { listOfNotNull(authorization, proxyAuthorization) }.shouldBeEmpty()
					gss.names.shouldBeEmpty()
				}
			}
		}
	}

	test("the configured proxy's login comes from DSS's settings, and only with a username and a password") {
		/** The logins a loader with [settings] hands its client when the JVM's selector is [selector]. */
		fun loginsOf(settings: ProxyConfig?, selector: ProxySelector? = null): List<ProxyLogin> {
			val probe = object : ProxyAuthDataLoader(kerberos = noKerberos) {
				/** The logins the loader hands its client, which [proxyLogins] keeps to subclasses. */
				fun logins() = proxyLogins(selector)
			}
			probe.proxyConfig = settings
			return probe.logins()
		}

		/** DSS's settings of the proxy at proxy.example that logs in as [username] with [password]. */
		fun settings(username: String?, password: String?) = settings("proxy.example", 3128, username, password)

		val login = loginsOf(settings("CORP\\alice", PASSWORD)).single()
		login.host shouldBe "proxy.example"
		login.port shouldBe 3128
		login.username shouldBe "CORP\\alice"
		login.password.value shouldBe PASSWORD
		loginsOf(settings("CORP\\alice", "")).shouldBeEmpty()
		loginsOf(settings("", PASSWORD)).shouldBeEmpty()
		loginsOf(settings(null, null)).shouldBeEmpty()
		loginsOf(null).shouldBeEmpty()

		val selected = ProxyLogin("env-proxy.example", 8080, "bob", Sensitive(PASSWORD))
		val knowing = object : ProxySelector(), ProxyLoginSource {
			override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
			override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
			override fun proxyLogins(): List<ProxyLogin> = listOf(selected)
		}
		loginsOf(null, knowing) shouldContainExactly listOf(selected)
		loginsOf(null, ProxySelector.of(null)).shouldBeEmpty()
		loginsOf(settings("CORP\\alice", PASSWORD), knowing).single().username shouldBe "CORP\\alice"
	}

	test("by default the loader asks the JVM's default selector") {
		ProxyAuthDataLoader().proxySelector().shouldNotBeNull() shouldBeSameInstanceAs ProxySelector.getDefault()
	}

	test("by default Negotiate uses the JDK's GSS-API, the operating system's own only where the JVM is told to") {
		val kerberos = ProxyKerberos()

		kerberos.gssManager().shouldNotBeNull()
		kerberos.nativeGss shouldBe (System.getProperty(NATIVE_GSS_PROPERTY) == "true")
	}

	test("an OCSP and a timestamp loader post with the content type of their request") {
		FakeAuthProxy(listOf("NTLM"), ntlmPassword = PASSWORD, body = BODY).use { proxy ->
			loader(proxy, "CORP\\alice", PASSWORD, contentType = ProxyAuthDataLoader.OCSP_REQUEST)
				.post("$target/ocsp", byteArrayOf(1, 2, 3))
			loader(proxy, "CORP\\alice", PASSWORD, contentType = ProxyAuthDataLoader.TIMESTAMP_QUERY)
				.post("$target/tsa", byteArrayOf(1, 2, 3))

			proxy.contentTypes shouldContainExactly listOf("application/ocsp-request", "application/timestamp-query")
		}
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxies answer at once. */
		private const val TIMEOUT_MS = 5_000

		/** The password the NTLM and Basic proxies take. */
		private const val PASSWORD = "proxy-secret"

		/** What the proxies answer each request with. */
		private val BODY = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01)

		/** The token the fake GSS-API makes. */
		private val TOKEN = byteArrayOf(0x60, 0x0A, 0x06, 0x06, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x02)

		/** A `Digest` challenge. */
		private const val DIGEST_OFFER = "Digest realm=\"proxy\", nonce=\"n0nce\", qop=\"auth\""

		/** The login the timestamp server takes. */
		private const val TSA_LOGIN = "tsa-user:tsa-secret"

		/** A selector that names [proxy] for every URL and knows its [login], as one built from a proxy URL does. */
		private fun selectorOf(proxy: FakeAuthProxy, login: ProxyLogin) = object : ProxySelector(), ProxyLoginSource {
			override fun select(uri: URI): List<Proxy> =
				listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host, proxy.port)))

			override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit

			override fun proxyLogins(): List<ProxyLogin> = listOf(login)
		}
	}
}

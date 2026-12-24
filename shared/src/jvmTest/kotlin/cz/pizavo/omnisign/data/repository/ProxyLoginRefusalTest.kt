package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.service.http.commons.HostConnection
import eu.europa.esig.dss.service.http.commons.UserCredentials
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.spyk
import io.mockk.verify
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier
import org.apache.hc.client5.http.ssl.TrustAllStrategy
import java.io.InterruptedIOException
import java.net.ProxySelector
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/**
 * Verifies that loaders that share a [ProxyLoginGuard] send a login no more once the proxy has refused
 * it, in whichever scheme and also as the answer to a `CONNECT`, that their requests then fail with the
 * reason, and that the login goes out again after the pause or once it is changed. A server that asks for
 * a login through the proxy, or a page of the proxy's own, does not get the proxy's.
 *
 * Every proxy and server is a fake on the loopback interface ([FakeAuthProxy], [FakeChallengingServer])
 * and answers for its targets itself, so nothing leaves the machine. The GSS-API and the ticket cache
 * are fakes as well ([ProxyKerberos]), and the time is a [TestTimeSource].
 */
class ProxyLoginRefusalTest : FunSpec({

	/** A [ProxyKerberos] without any login. */
	val noKerberos = ProxyKerberos(
		gssManager = { error("The GSS-API must not be asked") },
		nativeGss = false,
		ticketCacheLogin = { null },
	)

	/** The proxy settings that name the proxy at [host] and [port] with alice's login and [password]. */
	fun proxySettings(host: String, port: Int, password: String): ProxyConfig {
		val properties = ProxyProperties().apply {
			this.host = host
			this.port = port
			user = "alice"
			setPassword(password.toCharArray())
		}
		return ProxyConfig().apply {
			httpProperties = properties
			httpsProperties = properties
		}
	}

	/**
	 * A loader that logs in as alice with [password] to the proxy at [host] and [port] and shares [guard]. As
	 * those of revocation data do, it follows a redirect from `https` to `http`.
	 */
	fun loader(
		host: String,
		port: Int,
		guard: ProxyLoginGuard,
		password: String = PASSWORD,
		kerberos: ProxyKerberos = noKerberos,
	) = ProxyAuthDataLoader(
		kerberos = kerberos,
		proxySelector = { ProxySelector.of(null) },
		loginGuard = guard,
		followsToHttp = true,
	).apply {
		DssServiceFactory.applyTimeout(this, TIMEOUT_MS)
		setTrustStrategy(TrustAllStrategy.INSTANCE)
		setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
		proxyConfig = proxySettings(host, port, password)
	}

	/** The loader of issuer certificates that logs in as alice to the proxy at [host] and [port] and shares [guard]. */
	fun issuerLoader(host: String, port: Int, guard: ProxyLoginGuard, timeoutMillis: Int = TIMEOUT_MS) =
		AiaDataLoader(
			timeoutMillis,
			allowPrivateAddresses = true,
			proxy = proxySettings(host, port, PASSWORD),
			loginGuard = guard,
		)

	/** Expect [load] to fail with the reason that alice's login was refused, not name the password, and return it. */
	fun shouldBeRefused(load: () -> Unit): String {
		val reason = shouldThrow<DSSExternalResourceException> { load() }.message.orEmpty()
		reason shouldContain "refused the username and password of 'alice'"
		reason shouldContain "15 minutes"
		reason shouldNotContain PASSWORD
		return reason
	}

	/** Expect [load] to fail as [shouldBeRefused] does, with the hint that a server may have sent the refusal. */
	fun shouldBeDoubted(load: () -> Unit) {
		shouldBeRefused(load) shouldContain "The server the request went to can send such an answer as well"
	}

	test("a login the proxy refused is sent once, by whichever loader, over http and https alike") {
		mapOf(
			listOf(BASIC) to listOf("Basic"),
			listOf(DIGEST, BASIC) to listOf("Digest"),
			listOf("NTLM", BASIC) to listOf("NTLM", "NTLM"),
		).forEach { (offers, sent) ->
			listOf("http://tsa.example/tsa", "https://tsa.example/tsa").forEach { url ->
				withClue("$offers for $url") {
					FakeAuthProxy(offers, ntlmPassword = "new", basicCredentials = "alice:new").use { proxy ->
						val guard = ProxyLoginGuard(TestTimeSource())

						shouldBeRefused { loader(proxy.host, proxy.port, guard).get(url) }
						proxy.schemesUsed shouldContainExactly sent

						shouldBeRefused { loader(proxy.host, proxy.port, guard).post(url, byteArrayOf(1)) }
						proxy.schemesUsed shouldContainExactly sent
						proxy.requests.shouldBeEmpty()
					}
				}
			}
		}
	}

	test("after the pause the login is sent again, and one the proxy then takes keeps going out") {
		FakeAuthProxy(listOf(BASIC), basicCredentials = null, body = BODY).use { proxy ->
			val time = TestTimeSource()
			val loader = loader(proxy.host, proxy.port, ProxyLoginGuard(time))
			shouldBeRefused { loader.get(URL) }
			proxy.basicCredentials = "alice:$PASSWORD"
			time += 14.minutes
			shouldBeRefused { loader.get(URL) }
			proxy.schemesUsed.size shouldBe 1

			time += 1.minutes

			repeat(3) { loader.get(URL) shouldBe BODY }
			proxy.schemesUsed.size shouldBe 4
		}
	}

	test("a changed password is sent at once") {
		FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:new", body = BODY).use { proxy ->
			val guard = ProxyLoginGuard(TestTimeSource())
			shouldBeRefused { loader(proxy.host, proxy.port, guard).get(URL) }

			loader(proxy.host, proxy.port, guard, password = "new").get(URL) shouldBe BODY

			proxy.schemesUsed.size shouldBe 2
		}
	}

	test("requests on their way together send a wrong login once") {
		FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:new").use { proxy ->
			val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.minutes)
			val start = CountDownLatch(1)
			val pool = Executors.newFixedThreadPool(REQUESTS)
			try {
				val requests = List(REQUESTS) {
					pool.submit {
						start.await()
						shouldBeRefused { loader(proxy.host, proxy.port, guard).get(URL) }
					}
				}
				start.countDown()
				requests.forEach { it.get() }
			} finally {
				pool.shutdownNow()
			}

			proxy.schemesUsed shouldContainExactly listOf("Basic")
		}
	}

	test("while the login is withheld, the Kerberos login still answers a proxy that takes it") {
		FakeAuthProxy(listOf("Negotiate", BASIC), basicCredentials = "alice:new", body = BODY).use { proxy ->
			val gss = FakeGssManager(byteArrayOf(0x60, 0x00))
			val kerberos = ProxyKerberos(gssManager = { gss }, nativeGss = true, ticketCacheLogin = { null })
			val loader = loader(proxy.host, proxy.port, ProxyLoginGuard(TestTimeSource()), kerberos = kerberos)
			shouldBeRefused { loader.get(URL) }

			loader.get(URL) shouldBe BODY

			proxy.schemesUsed shouldContainExactly listOf("Basic", "Negotiate")
		}
	}

	test("a proxy that asks for no scheme the login is sent in has not refused it, and the 407 stays as it is") {
		FakeAuthProxy(listOf("Negotiate"), basicCredentials = "alice:$PASSWORD", body = BODY).use { negotiating ->
			val guard = ProxyLoginGuard(TestTimeSource())

			val error = shouldThrow<DSSExternalResourceException> {
				loader(negotiating.host, negotiating.port, guard).get(URL)
			}

			error.message shouldContain "407"
			guard.admit(ProxyLogin(negotiating.host, negotiating.port, "alice", Sensitive(PASSWORD))) shouldBe
					ProxyLoginAdmission.GRANTED
		}
	}

	test("a 407 from the server behind the tunnel does not pause the login the proxy took") {
		FakeChallengingServer(407, listOf(BASIC), proxyCredentials = "alice:$PASSWORD").use { server ->
			val loader = loader(server.host, server.port, ProxyLoginGuard(TestTimeSource()))

			repeat(2) {
				shouldThrow<DSSExternalResourceException> {
					loader.get("https://${FakeChallengingServer.TUNNEL_HOST}/tsa")
				}.message shouldContain "407"
			}

			server.requests.count { it.proxyAuthorization != null } shouldBe 2
		}
	}

	test("a proxy that closes the connection after its 407 gets a wrong login once, and a good one all the same") {
		listOf("http://tsa.example/tsa", "https://tsa.example/tsa").forEach { url ->
			withClue(url) {
				FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:new", closesAfterChallenge = true).use { proxy ->
					val guard = spyk(ProxyLoginGuard(TestTimeSource()))

					repeat(REQUESTS) { shouldBeRefused { loader(proxy.host, proxy.port, guard).get(url) } }

					proxy.schemesUsed shouldContainExactly listOf("Basic")
					verify(exactly = 0) { guard.undecided(any()) }
				}
				FakeAuthProxy(
					listOf(BASIC),
					basicCredentials = "alice:$PASSWORD",
					body = BODY,
					closesAfterChallenge = true,
				).use { proxy ->
					val guard = spyk(ProxyLoginGuard(TestTimeSource()))

					val answer = runCatching { loader(proxy.host, proxy.port, guard).get(url) }

					proxy.requests.size shouldBe 1
					if (url == URL) answer.getOrThrow() shouldBe BODY
					verify(exactly = 1) { guard.admit(any(), any(), any()) }
					verify(exactly = 1) { guard.accepted(any()) }
				}
			}
		}
	}

	test("a proxy that takes the login for one tunnel and refuses it for the next has refused it") {
		mapOf("the tunnel broke" to false, "the server closed it" to true).forEach { (why, answersInTunnel) ->
			withClue(why) {
				FakeChallengingServer(
					status = 401,
					offers = listOf(BASIC),
					credentials = "tsa:pin",
					proxyCredentials = "alice:$PASSWORD",
					body = BODY,
					proxyLoginsTaken = 1,
					answersInTunnel = answersInTunnel,
				).use { server ->
					val loader = loader(server.host, server.port, ProxyLoginGuard(TestTimeSource())).apply {
						addAuthentication(
							HostConnection(FakeChallengingServer.TUNNEL_HOST, 443),
							UserCredentials("tsa", "pin".toCharArray()),
						)
					}

					repeat(2) { shouldBeRefused { loader.get("https://${FakeChallengingServer.TUNNEL_HOST}/tsa") } }

					server.requests.count { it.proxyAuthorization != null } shouldBe 2
				}
			}
		}
	}

	test("a login refused while a request is redirected does not go along to the next address") {
		val guard = ProxyLoginGuard(TestTimeSource(), patience = Duration.ZERO)
		var login: ProxyLogin? = null
		FakeHttpProxy(
			credentials = "alice:$PASSWORD",
			location = "http://elsewhere.example/tsa",
			onAccepted = {
				guard.admit(login!!)
				guard.refused(login!!)
			},
		).use { proxy ->
			login = ProxyLogin(proxy.host, proxy.port, "alice", Sensitive(PASSWORD))

			shouldBeRefused { loader(proxy.host, proxy.port, guard).get(URL) }

			proxy.authorizations.size shouldBe 1
			proxy.refused shouldContainExactly
					listOf("GET http://tsa.example/tsa HTTP/1.1", "GET http://elsewhere.example/tsa HTTP/1.1")
		}
	}

	test("a login refused while a request waits for its answer is not sent again when the connection breaks") {
		listOf(BASIC to URL, BASIC to "https://tsa.example/tsa", "NTLM" to URL).forEach { (offer, url) ->
			withClue("$offer for $url") {
				val guard = ProxyLoginGuard(TestTimeSource(), patience = Duration.ZERO)
				var login: ProxyLogin? = null
				FakeAuthProxy(
					listOf(offer),
					ntlmPassword = PASSWORD,
					basicCredentials = "alice:$PASSWORD",
					onDroppedLogin = {
						guard.admit(login!!)
						guard.refused(login!!)
					},
				).use { proxy ->
					login = ProxyLogin(proxy.host, proxy.port, "alice", Sensitive(PASSWORD))
					val loader = loader(proxy.host, proxy.port, guard)

					if (url == URL) {
						shouldBeRefused { loader.get(url) }
					} else {
						shouldThrow<DSSExternalResourceException> { loader.get(url) }
							.message shouldContain "The proxy ${proxy.host}:${proxy.port} gave no valid answer"
					}

					proxy.schemesUsed shouldContainExactly listOf(offer.substringBefore(' '))
				}
			}
		}
	}

	test("a request interrupted while another tries the login ends as interrupted and does not send it") {
		FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:$PASSWORD", body = BODY).use { proxy ->
			val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
			guard.admit(ProxyLogin(proxy.host, proxy.port, "alice", Sensitive(PASSWORD)))
			val outcome = CompletableFuture<Pair<Throwable?, Boolean>>()
			val request = thread(isDaemon = true) {
				val error = runCatching { loader(proxy.host, proxy.port, guard).get(URL) }.exceptionOrNull()
				outcome.complete(error to Thread.currentThread().isInterrupted)
			}
			shouldThrow<TimeoutException> { outcome.get(500, TimeUnit.MILLISECONDS) }

			request.interrupt()

			val (error, interrupted) = outcome.get(10, TimeUnit.SECONDS)
			generateSequence(error) { it.cause }.count { it is InterruptedIOException } shouldBe 1
			error?.message shouldNotContain "refused"
			interrupted shouldBe true
			proxy.schemesUsed.shouldBeEmpty()
		}
	}

	test("an issuer download that waits for another's trial of the login still ends when its time is up") {
		FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:$PASSWORD", body = BODY).use { proxy ->
			val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
			guard.admit(ProxyLogin(proxy.host, proxy.port, "alice", Sensitive(PASSWORD)))
			val outcome = CompletableFuture<Throwable?>()
			thread(isDaemon = true) {
				val loader = issuerLoader(proxy.host, proxy.port, guard, timeoutMillis = 500)
				outcome.complete(runCatching { loader.get(URL) }.exceptionOrNull())
			}

			outcome.get(10, TimeUnit.SECONDS)?.message shouldContain "it took longer than 500 ms"
			proxy.schemesUsed.shouldBeEmpty()
		}
	}

	test("a 407 from a server a document names keeps the login from issuer downloads over http alone") {
		FakeAuthProxy(
			listOf(BASIC),
			basicCredentials = "alice:$PASSWORD",
			body = BODY,
			challengingHost = "hostile.example",
		).use { proxy ->
			val guard = ProxyLoginGuard(TestTimeSource())
			val issuers = issuerLoader(proxy.host, proxy.port, guard)
			val others = loader(proxy.host, proxy.port, guard)

			shouldBeDoubted { issuers.get("http://hostile.example/ca.cer") }
			shouldBeDoubted { issuers.get("http://ca.example/ca.cer") }
			proxy.schemesUsed.size shouldBe 1

			others.get(URL) shouldBe BODY
			issuerLoader(proxy.host, proxy.port, guard).get("http://ca.example/ca.cer") shouldBe BODY
			proxy.schemesUsed.size shouldBe 3
		}
	}

	test("a 407 to any other request over http pauses the login, although its server may have sent it") {
		FakeAuthProxy(
			listOf(BASIC),
			basicCredentials = "alice:$PASSWORD",
			body = BODY,
			challengingHost = "crl.example",
		).use { proxy ->
			val guard = ProxyLoginGuard(TestTimeSource())

			shouldBeRefused { loader(proxy.host, proxy.port, guard).get("http://crl.example/ca.crl") }
			shouldBeRefused { loader(proxy.host, proxy.port, guard).get(URL) }

			proxy.schemesUsed.size shouldBe 1
		}
	}

	test("a wrong login goes out twice at most when an issuer download over http is first, and once over https") {
		mapOf("http" to 2, "https" to 1).forEach { (scheme, logins) ->
			withClue(scheme) {
				FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:new").use { proxy ->
					val guard = ProxyLoginGuard(TestTimeSource())

					repeat(2) {
						repeat(2) {
							shouldBeRefused {
								issuerLoader(proxy.host, proxy.port, guard).get("$scheme://ca.example/ca.cer")
							}
						}
						shouldBeRefused { loader(proxy.host, proxy.port, guard).get(URL) }
					}

					proxy.schemesUsed.size shouldBe logins
				}
			}
		}
	}

	test("a login sent in one scheme is not sent in another one that the refusal asks for") {
		mapOf(listOf(DIGEST, BASIC) to listOf(BASIC), listOf(BASIC) to listOf("Negotiate")).forEach { (offers, then) ->
			listOf("http://tsa.example/tsa", "https://tsa.example/tsa").forEach { url ->
				withClue("$offers, then $then for $url") {
					FakeAuthProxy(
						offers,
						basicCredentials = "alice:$PASSWORD",
						refusalOffers = then,
						challengingHost = "tsa.example",
					).use { proxy ->
						val gss = FakeGssManager(byteArrayOf(0x60, 0x00))
						val kerberos =
							ProxyKerberos(gssManager = { gss }, nativeGss = true, ticketCacheLogin = { null })
						val guard = ProxyLoginGuard(TestTimeSource())

						shouldBeRefused { loader(proxy.host, proxy.port, guard, kerberos = kerberos).get(url) }

						proxy.schemesUsed shouldContainExactly listOf(offers.first().substringBefore(' '))
					}
				}
			}
		}
	}

	test("a server cannot ask for the password on a connection the proxy has let through, also after a redirect") {
		val moved = mapOf("http://ca.example/issuer" to "http://ca.example/moved")
		listOf(
			Triple("NTLM", moved, listOf("NTLM", "NTLM")),
			Triple("Negotiate", moved, listOf("Negotiate")),
			Triple("Negotiate", emptyMap(), listOf("Negotiate")),
		).forEach { (offer, redirects, sent) ->
			withClue("$offer, redirects $redirects") {
				FakeAuthProxy(
					listOf(offer),
					ntlmPassword = PASSWORD,
					basicCredentials = "alice:$PASSWORD",
					refusalOffers = listOf(BASIC),
					challengingHost = "ca.example",
					redirects = redirects,
				).use { proxy ->
					val gss = FakeGssManager(byteArrayOf(0x60, 0x00))
					val kerberos = ProxyKerberos(gssManager = { gss }, nativeGss = true, ticketCacheLogin = { null })
					val loader =
						loader(proxy.host, proxy.port, ProxyLoginGuard(TestTimeSource()), kerberos = kerberos)

					shouldThrow<DSSExternalResourceException> {
						loader.get("http://ca.example/issuer")
					}.message shouldContain "407"

					proxy.schemesUsed shouldContainExactly sent
					proxy.requests.size shouldBe redirects.size + 1
				}
			}
		}
	}

	test("the server a tunnel redirects to over http cannot ask for the password in Basic") {
		FakeChallengingServer(
			407,
			listOf(BASIC),
			ticketFor = "CONNECT",
			redirects = mapOf("/issuer" to "http://ca.example/moved"),
		).use { proxy ->
			val gss = FakeGssManager(byteArrayOf(0x60, 0x00))
			val kerberos = ProxyKerberos(gssManager = { gss }, nativeGss = true, ticketCacheLogin = { null })
			val loader = loader(proxy.host, proxy.port, ProxyLoginGuard(TestTimeSource()), kerberos = kerberos)

			shouldThrow<DSSExternalResourceException> { loader.get("https://tsa.example/issuer") }
				.message shouldContain "407"

			proxy.requests.mapNotNull { it.proxyAuthorization?.substringBefore(' ') } shouldContainExactly
					listOf("Negotiate")
			proxy.requests.last().line shouldContain "http://ca.example/moved"
		}
	}

	test("the password a tunnel was opened with in Basic does not go along over http after a ticket did") {
		FakeChallengingServer(
			407,
			listOf(BASIC),
			proxyCredentials = "alice:$PASSWORD",
			ticketFor = "GET",
			redirects = mapOf(
				"http://ca.example/issuer" to "https://tsa.example/issuer",
				"/issuer" to "http://ca.example/moved",
			),
		).use { proxy ->
			val gss = FakeGssManager(byteArrayOf(0x60, 0x00))
			val kerberos = ProxyKerberos(gssManager = { gss }, nativeGss = true, ticketCacheLogin = { null })
			val loader = loader(proxy.host, proxy.port, ProxyLoginGuard(TestTimeSource()), kerberos = kerberos)

			shouldThrow<DSSExternalResourceException> { loader.get("http://ca.example/issuer") }
				.message shouldContain "407"

			proxy.requests.mapNotNull { request ->
				request.proxyAuthorization?.let { "${request.line.substringBefore(' ')} ${it.substringBefore(' ')}" }
			} shouldContainExactly listOf("GET Negotiate", "CONNECT Basic", "GET Negotiate")
			proxy.requests.last().line shouldContain "http://ca.example/moved"
		}
	}

	test("a redirect to the proxy's own address does not take the login along as the server's") {
		FakeAuthProxy(listOf(BASIC), basicCredentials = "alice:$PASSWORD").use { proxy ->
			proxy.redirects = mapOf("http://ca.example/issuer" to "http://${proxy.host}:${proxy.port}/state")
			val guard = ProxyLoginGuard(TestTimeSource())
			listOf(
				loader(proxy.host, proxy.port, guard),
				issuerLoader(proxy.host, proxy.port, guard),
			).forEach { loader ->
				shouldThrow<DSSExternalResourceException> { loader.get("http://ca.example/issuer") }
					.message shouldContain "407"
			}

			proxy.authorizations.shouldBeEmpty()
			proxy.schemesUsed shouldContainExactly listOf("Basic", "Basic")
		}
	}

	test("a page of the proxy's own that asks for a login gets none, neither as the server's nor as the proxy's") {
		listOf(401, 407).forEach { status ->
			withClue(status) {
				FakeChallengingServer(status, listOf(BASIC)).use { proxy ->
					val loader = issuerLoader(proxy.host, proxy.port, ProxyLoginGuard(TestTimeSource()))

					shouldThrow<DSSExternalResourceException> {
						loader.get("http://${proxy.host}:${proxy.port}/state")
					}.message shouldContain "$status"

					proxy.requests.map { it.authorization to it.proxyAuthorization } shouldContainExactly
							listOf(null to null)
				}
			}
		}
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxies answer at once. */
		private const val TIMEOUT_MS = 5_000

		/** The password the loaders send unless a test gives another. */
		private const val PASSWORD = "old-secret"

		/** What the proxies answer each request they let through with. */
		private val BODY = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01)

		/** The URL requested where any will do; the proxy answers for its host. */
		private const val URL = "http://tsa.example/tsa"

		/** A `Basic` challenge. */
		private const val BASIC = "Basic realm=\"proxy\""

		/** A `Digest` challenge. */
		private const val DIGEST = "Digest realm=\"proxy\", nonce=\"n0nce\", qop=\"auth\""

		/** How many requests are sent at once. */
		private const val REQUESTS = 8
	}
}

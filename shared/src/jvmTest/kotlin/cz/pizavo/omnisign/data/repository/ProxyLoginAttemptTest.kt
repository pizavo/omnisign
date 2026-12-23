package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.ProxyLoginAdmission.DOUBTFUL
import cz.pizavo.omnisign.data.repository.ProxyLoginAdmission.GRANTED
import cz.pizavo.omnisign.data.repository.ProxyLoginAdmission.PAUSED
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.excludeRecords
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import org.apache.hc.core5.http.message.BasicClassicHttpResponse

/**
 * Verifies that a [ProxyLoginAttempt] uses a login only with its guard's permission, asks before each
 * message whether that still holds and for another once the proxy has taken the login, reports one outcome
 * for each permission, keeps to the scheme the proxy was answered in, and never uses the login in a
 * request for the proxy's own address.
 */
class ProxyLoginAttemptTest : FunSpec({

	val login = ProxyLogin("proxy.example", 3128, "alice", Sensitive("proxy-secret"))

	/**
	 * A guard that answers one request after another with [admissions], says that a permission still holds
	 * whenever it is asked, and records what else it is told.
	 */
	fun guard(vararg admissions: ProxyLoginAdmission) = mockk<ProxyLoginGuard>(relaxed = true) {
		every { admit(any(), any(), any()) } returnsMany admissions.toList()
		every { stillAdmits(any(), any()) } returns GRANTED
		excludeRecords { stillAdmits(any(), any()) }
	}

	/** An answer with [status] and one `Proxy-Authenticate` header for each of [challenges]. */
	fun answer(status: Int, vararg challenges: String) = BasicClassicHttpResponse(status).apply {
		challenges.forEach { addHeader("Proxy-Authenticate", it) }
	}

	test("the guard is asked once until the proxy has taken the login, however many messages that takes") {
		val guard = guard(GRANTED)
		val attempt = ProxyLoginAttempt(login, guard)

		attempt.credentialsFor("NTLM").shouldNotBeNull()
		attempt.credentialsFor("Basic").shouldNotBeNull()
		attempt.send("NTLM") shouldBe true
		attempt.answered(answer(407, "NTLM TlRMTVNTUAACAAAA"))
		attempt.refusal().shouldBeNull()
		attempt.send("NTLM") shouldBe true
		attempt.answered(answer(200))
		attempt.close()

		verifySequence {
			guard.admit(login, false, any())
			guard.accepted(login)
		}
	}

	test("a login the proxy has taken is sent again only with another permission, which gets its own outcome") {
		val guard = guard(GRANTED, GRANTED)
		val attempt = ProxyLoginAttempt(login, guard)
		attempt.send("Basic") shouldBe true
		attempt.answered(answer(200))
		attempt.refusal().shouldBeNull()

		attempt.send("Basic") shouldBe true
		attempt.answered(answer(407, "Basic realm=\"proxy\""))

		attempt.refusal()?.message shouldContain "The proxy proxy.example:3128 refused"
		attempt.close()
		verifySequence {
			guard.admit(login, false, any())
			guard.accepted(login)
			guard.admit(login, false, any())
			guard.refused(login)
		}
	}

	test("a refused login is not used again in the same attempt") {
		val guard = guard(GRANTED, GRANTED)
		val attempt = ProxyLoginAttempt(login, guard)
		attempt.send("Basic")
		attempt.answered(answer(407, "Basic realm=\"proxy\""))

		attempt.credentialsFor("Basic").shouldBeNull()
		attempt.send("Basic") shouldBe false

		verify(exactly = 1) { guard.admit(any(), any(), any()) }
	}

	test("a 407 goes on with the login only when it carries NTLM's challenge or a new Digest nonce") {
		mapOf(
			("NTLM" to "NTLM TlRMTVNTUAACAAAA") to true,
			("NTLM" to "NTLM") to false,
			("Digest" to "Digest realm=\"proxy\", nonce=\"new\", stale=true") to true,
			("digest" to "Basic realm=\"proxy\", Digest realm=\"proxy\", nonce=\"new\", STALE=\"TRUE\"") to true,
			("Digest" to "Digest realm=\"proxy\", nonce=\"new\", stale=false") to false,
			("Digest" to "Digest realm=\"stale\", nonce=\"true\"") to false,
			("Digest" to "Basic realm=\"proxy\", stale=true") to false,
			("Basic" to "Basic realm=\"proxy\", stale=true") to false,
			("Digest" to "") to false,
		).forEach { (exchange, goesOn) ->
			withClue(exchange) {
				val (scheme, challenge) = exchange
				val guard = guard(GRANTED)
				val attempt = ProxyLoginAttempt(login, guard)
				attempt.send(scheme)

				attempt.answered(answer(407, challenge))

				(attempt.refusal() == null) shouldBe goesOn
				attempt.send(scheme) shouldBe goesOn
				verify(exactly = if (goesOn) 0 else 1) { guard.refused(login) }
			}
		}
	}

	test("a login goes on once, and anew when the credentials are asked for again") {
		val challenge = "NTLM TlRMTVNTUAACAAAA"
		val attempt = ProxyLoginAttempt(login, guard(GRANTED))
		attempt.send("NTLM")
		attempt.answered(answer(407, challenge))
		attempt.credentialsFor("NTLM").shouldNotBeNull()
		attempt.send("NTLM")
		attempt.answered(answer(407, challenge))
		attempt.refusal().shouldBeNull()

		attempt.send("NTLM")
		attempt.answered(answer(407, challenge))

		attempt.refusal().shouldNotBeNull()
	}

	test("a login withheld since it was sent is neither sent again nor gone on with, which ends its trial") {
		val handshake = listOf(answer(407, "NTLM TlRMTVNTUAACAAAA"))
		mapOf("the connection broke" to emptyList(), "the proxy asks for the next message" to handshake)
			.forEach { (why, answers) ->
				mapOf(
					PAUSED to "The proxy proxy.example:3128 refused",
					DOUBTFUL to "The server the request went to can send such an answer as well",
				).forEach { (admission, reason) ->
					withClue("$why, $admission") {
						val guard = guard(GRANTED)
						val attempt = ProxyLoginAttempt(login, guard, mayBeRelayed = true)
						attempt.send("NTLM") shouldBe true
						answers.forEach(attempt::answered)
						every { guard.stillAdmits(login, true) } returns admission

						attempt.send("NTLM") shouldBe false

						attempt.refusal()?.message shouldContain reason
						attempt.credentialsFor("NTLM").shouldBeNull()
						attempt.close()
						verifySequence {
							guard.admit(login, true, any())
							guard.undecided(login)
						}
					}
				}
			}
	}

	test("a request for the proxy's own address gets no login, and a 407 to it is no verdict on one") {
		val guard = guard(GRANTED)
		val attempt = ProxyLoginAttempt(login, guard, isForProxyItself = true)

		attempt.credentialsFor("Basic").shouldBeNull()
		attempt.send("Basic") shouldBe false

		attempt.refusal().shouldBeNull()
		attempt.close()
		confirmVerified(guard)
	}

	test("a withheld login stays withheld, is not reported, and the refusal tells why") {
		mapOf(
			PAUSED to "The proxy proxy.example:3128 refused the username and password of 'alice'",
			DOUBTFUL to "The server the request went to can send such an answer as well",
		).forEach { (admission, reason) ->
			withClue(admission) {
				val guard = guard(admission, GRANTED)
				val attempt = ProxyLoginAttempt(login, guard, mayBeRelayed = true)

				attempt.credentialsFor("Basic").shouldBeNull()
				attempt.send("Basic") shouldBe false

				attempt.refusal()?.message shouldContain reason
				attempt.refusal()?.message shouldContain "15 minutes"
				attempt.refusal()?.message shouldNotContain "proxy-secret"
				attempt.close()
				verify(exactly = 1) { guard.admit(login, true, any()) }
				confirmVerified(guard)
			}
		}
	}

	test("a refusal a server may have sent makes the login doubtful") {
		val guard = guard(GRANTED)
		val attempt = ProxyLoginAttempt(login, guard, mayBeRelayed = true)
		attempt.send("Digest")
		attempt.answered(answer(407))

		attempt.refusal()?.message shouldContain "The server the request went to can send such an answer as well"

		attempt.close()
		verifySequence {
			guard.admit(login, true, any())
			guard.doubted(login)
		}
	}

	test("a login sent without a verdict is reported as undecided, and one never used not at all") {
		listOf(emptyList(), listOf("Digest nonce=\"new\", stale=true")).forEach { challenges ->
			withClue(challenges) {
				val used = guard(GRANTED)
				ProxyLoginAttempt(login, used).run {
					send("Digest")
					challenges.forEach { answered(answer(407, it)) }
					refusal().shouldBeNull()
					close()
				}
				verifySequence {
					used.admit(login, false, any())
					used.undecided(login)
				}
			}
		}

		val unused = guard()
		ProxyLoginAttempt(login, unused).run {
			credentialsFor("Negotiate").shouldBeNull()
			refusal().shouldBeNull()
			close()
		}
		confirmVerified(unused)
	}

	test("once the login is sent in one scheme, no other answers the proxy") {
		val attempt = ProxyLoginAttempt(login, guard(GRANTED))
		attempt.schemes() shouldContainExactly listOf("NTLM", "Digest", "Basic", "Negotiate")
		attempt.credentialsFor("Digest")
		attempt.schemes().size shouldBe 4

		attempt.send("Digest")

		attempt.schemes() shouldContainExactly listOf("Digest")
	}

	test("a withheld login pins no scheme, and the scheme of an earlier attempt stays the only one") {
		val withheld = ProxyLoginAttempt(login, guard(PAUSED))
		withheld.send("Digest") shouldBe false
		withheld.schemes().size shouldBe 4

		ProxyLoginAttempt(login, guard(), answeredIn = "NTLM").schemes() shouldContainExactly listOf("NTLM")
	}

	test("a message with the login in another scheme than the proxy is answered in does not leave, and needs no permission") {
		val guard = guard(GRANTED)
		val attempt = ProxyLoginAttempt(login, guard, answeredIn = "NTLM")

		attempt.send("Basic") shouldBe false

		attempt.answeredIn shouldBe "NTLM"
		attempt.refusal().shouldBeNull()
		confirmVerified(guard)
		attempt.send("ntlm") shouldBe true
	}

	test("the guard learns whether the request was cancelled") {
		val guard = guard(GRANTED)

		ProxyLoginAttempt(login, guard, isAborted = { true }).send("Basic")

		verify { guard.admit(login, false, match { it() }) }
	}
})

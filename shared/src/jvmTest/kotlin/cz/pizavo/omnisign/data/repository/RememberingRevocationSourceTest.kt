package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.crl.CRL
import eu.europa.esig.dss.spi.x509.revocation.RevocationSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationSourceAlternateUrlsSupport
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/**
 * Verifies that [RememberingRevocationSource] asks the source behind it once for each certificate, issuer
 * and list of addresses, and gives the first answer again from then on, whatever it was.
 */
class RememberingRevocationSourceTest : FunSpec({

	/** A certificate DSS identifies as [id]. */
	fun certificate(id: String): CertificateToken = mockk { every { dssIdAsString } returns id }

	val signer = certificate("signer")
	val issuer = certificate("issuer")

	test("the first answer is given again, and the source is asked once") {
		val answer = mockk<RevocationToken<CRL>>()
		val source = mockk<RevocationSource<CRL>> { every { getRevocationToken(signer, issuer) } returns answer }
		val remembering = RememberingRevocationSource(source)

		repeat(2) { remembering.getRevocationToken(signer, issuer) shouldBeSameInstanceAs answer }

		verify(exactly = 1) { source.getRevocationToken(signer, issuer) }
	}

	test("a source that finds nothing, or fails, is not asked a second time either") {
		val other = certificate("other")
		val source = mockk<RevocationSource<CRL>> {
			every { getRevocationToken(signer, issuer) } returns null
			every { getRevocationToken(other, issuer) } throws IllegalStateException("unreachable")
		}
		val remembering = RememberingRevocationSource(source)

		repeat(2) {
			remembering.getRevocationToken(signer, issuer).shouldBeNull()
			shouldThrow<IllegalStateException> { remembering.getRevocationToken(other, issuer) }
				.message shouldBe "unreachable"
		}

		verify(exactly = 1) { source.getRevocationToken(signer, issuer) }
		verify(exactly = 1) { source.getRevocationToken(other, issuer) }
	}

	test("another certificate, another issuer and other addresses are asked for on their own") {
		val answers = List(4) { mockk<RevocationToken<CRL>>() }
		val source = mockk<RevocationSourceAlternateUrlsSupport<CRL>> {
			every { getRevocationToken(signer, issuer) } returns answers[0]
			every { getRevocationToken(issuer, issuer) } returns answers[1]
			every { getRevocationToken(signer, signer) } returns answers[2]
			every { getRevocationToken(signer, issuer, listOf("http://crl.test")) } returns answers[3]
		}
		val remembering = RememberingRevocationSource(source)

		repeat(2) {
			remembering.getRevocationToken(signer, issuer) shouldBeSameInstanceAs answers[0]
			remembering.getRevocationToken(issuer, issuer) shouldBeSameInstanceAs answers[1]
			remembering.getRevocationToken(signer, signer) shouldBeSameInstanceAs answers[2]
			remembering.getRevocationToken(signer, issuer, listOf("http://crl.test")) shouldBeSameInstanceAs answers[3]
		}
	}

	test("it tells what was answered for a certificate, and which other addresses were asked for that") {
		val other = certificate("other")
		val answer = mockk<RevocationToken<CRL>>()
		val source = mockk<RevocationSourceAlternateUrlsSupport<CRL>> {
			every { getRevocationToken(signer, issuer) } throws IllegalStateException("unreachable")
			every { getRevocationToken(signer, issuer, listOf("http://crl.test")) } returns answer
			every { getRevocationToken(other, issuer) } returns null
		}
		val remembering = RememberingRevocationSource(source)
		remembering.answersFor("signer").shouldBeEmpty()

		runCatching { remembering.getRevocationToken(signer, issuer) }
		remembering.getRevocationToken(signer, issuer, listOf("http://crl.test"))
		remembering.getRevocationToken(other, issuer)

		remembering.answersFor("signer") shouldContainExactlyInAnyOrder
			listOf(emptyList<String>() to null, listOf("http://crl.test") to answer)
		remembering.answersFor("other") shouldContainExactlyInAnyOrder listOf(emptyList<String>() to null)
	}

	test("a certificate is asked about as another one of its issuer was, and not when none was") {
		val other = certificate("other")
		val answer = mockk<RevocationToken<CRL>>()
		val source = mockk<RevocationSourceAlternateUrlsSupport<CRL>> {
			every { getRevocationToken(other, issuer, listOf("http://crl.test")) } returns null
			every { getRevocationToken(signer, issuer, listOf("http://crl.test")) } returns answer
			every { getRevocationToken(signer, issuer) } throws IllegalStateException("unreachable")
		}
		val remembering = RememberingRevocationSource(source)

		remembering.askAlike(signer, issuer)
		remembering.answersFor("signer").shouldBeEmpty()
		remembering.getRevocationToken(other, issuer, listOf("http://crl.test"))
		remembering.askAlike(signer, other)
		remembering.answersFor("signer").shouldBeEmpty()
		remembering.askAlike(signer, issuer)

		remembering.answersFor("signer") shouldContainExactlyInAnyOrder listOf(listOf("http://crl.test") to answer)
	}

	test("a source that fails when it is asked about one more certificate has given no answer") {
		val other = certificate("other")
		val source = mockk<RevocationSource<CRL>> {
			every { getRevocationToken(other, issuer) } returns null
			every { getRevocationToken(signer, issuer) } throws IllegalStateException("unreachable")
		}
		val remembering = RememberingRevocationSource(source)

		remembering.getRevocationToken(other, issuer)
		remembering.askAlike(signer, issuer)

		remembering.answersFor("signer") shouldContainExactlyInAnyOrder listOf(emptyList<String>() to null)
	}

	test("a source that takes no other addresses is asked without them") {
		val answer = mockk<RevocationToken<CRL>>()
		val source = mockk<RevocationSource<CRL>> { every { getRevocationToken(signer, issuer) } returns answer }

		RememberingRevocationSource(source)
			.getRevocationToken(signer, issuer, listOf("http://crl.test")) shouldBeSameInstanceAs answer
	}
})

package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.crl.CRL
import eu.europa.esig.dss.model.x509.revocation.ocsp.OCSP
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import eu.europa.esig.dss.spi.x509.revocation.RevocationSourceAlternateUrlsSupport
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies that [RevocationInquiry] takes an authority to have said all about a certificate only when each source of
 * revocation data that there is an address for has answered with genuine data.
 */
class RevocationInquiryTest : FunSpec({

	val genuine = mockk<RevocationToken<*>>()
	val doubtful = mockk<RevocationToken<*>>()
	val unseen = mockk<RevocationToken<*>>()
	val certificate = mockk<CertificateToken> { every { dssIdAsString } returns "signer" }
	val issuer = mockk<CertificateToken> { every { dssIdAsString } returns "issuer" }

	/**
	 * Whether the certificate counts as answered when it names an OCSP responder if [namesOcsp] and a revocation list
	 * if [namesList], and its sources give [ocsp] and [crl]. The sources are asked at [others] too, and neither is
	 * asked at all unless they are [asked]. An answer the verifier has not seen yet is genuine and counts if [counts],
	 * which only a validation with the [judge] of trust of the verifier can tell. The last one was an offline copy's.
	 */
	fun isAnswered(
		namesOcsp: Boolean,
		namesList: Boolean,
		ocsp: () -> RevocationToken<*>?,
		crl: () -> RevocationToken<*>?,
		others: List<String> = emptyList(),
		asked: Boolean = true,
		counts: Boolean = false,
		judge: TrustAnchorVerifier? = null,
	): Boolean {
		var isSeen = false
		var judging: TrustAnchorVerifier? = null
		val verifier = CommonCertificateVerifier().apply {
			trustAnchorVerifier = judge
			revocationDataVerifier = mockk<WorkCheckingRevocationDataVerifier>(relaxed = true) {
				every { isGenuine(genuine) } returns true
				every { isGenuine(doubtful) } returns false
				every { isAcceptable(any<RevocationToken<*>>()) } returns false
				every { judgedBy<Boolean>(any(), any()) } answers {
					judging = firstArg()
					secondArg<() -> Boolean>()()
				}
				every { isGenuine(unseen) } answers { isSeen }
				every { isAcceptable(unseen) } answers {
					isSeen = judging === judge
					counts
				}
			}
			@Suppress("UNCHECKED_CAST")
			ocspSource = mockk<RevocationSourceAlternateUrlsSupport<OCSP>> {
				every { getRevocationToken(certificate, issuer) } answers { ocsp() as RevocationToken<OCSP>? }
				every { getRevocationToken(certificate, issuer, others) } answers { ocsp() as RevocationToken<OCSP>? }
			}
			@Suppress("UNCHECKED_CAST")
			crlSource = mockk<RevocationSourceAlternateUrlsSupport<CRL>> {
				every { getRevocationToken(certificate, issuer) } answers { crl() as RevocationToken<CRL>? }
				every { getRevocationToken(certificate, issuer, others) } answers { crl() as RevocationToken<CRL>? }
			}
		}
		val inquiry = RevocationInquiry(verifier)
		if (asked) {
			listOf(verifier.ocspSource, verifier.crlSource).forEach { source ->
				runCatching {
					(source as RevocationSourceAlternateUrlsSupport<*>).getRevocationToken(certificate, issuer, others)
				}
			}
		}
		return inquiry.isAnswered(
			mockk<CertificateWrapper> {
				every { id } returns "signer"
				every { ocspAccessUrls } returns if (namesOcsp) listOf("http://ocsp.test") else emptyList()
				every { crlDistributionPoints } returns if (namesList) listOf("http://crl.test") else emptyList()
				every { binaries } returns null
			},
		)
	}

	test("both sources have answered with genuine data") {
		isAnswered(namesOcsp = true, namesList = true, ocsp = { genuine }, crl = { genuine }) shouldBe true
	}

	test("one source has, and the certificate names no address of the other kind") {
		isAnswered(namesOcsp = false, namesList = true, ocsp = { null }, crl = { genuine }) shouldBe true
		isAnswered(namesOcsp = true, namesList = false, ocsp = { genuine }, crl = { null }) shouldBe true
	}

	test("a source that had no answer, failed, or gave one that is not genuine leaves the question open") {
		listOf({ null }, { error("unreachable") }, { doubtful }).forEach { answer ->
			isAnswered(namesOcsp = true, namesList = true, ocsp = answer, crl = { genuine }) shouldBe false
			isAnswered(namesOcsp = true, namesList = true, ocsp = { genuine }, crl = answer) shouldBe false
			isAnswered(namesOcsp = false, namesList = true, ocsp = { null }, crl = answer) shouldBe false
		}
	}

	test("an answer that DSS has not asked for itself is judged first, and leaves the question open if it counts") {
		listOf(false, true).forEach { counts ->
			isAnswered(namesOcsp = false, namesList = true, { null }, { unseen }, counts = counts) shouldBe !counts
		}
	}

	test("such an answer is judged as in a validation of the verifier itself, and not of an offline copy") {
		val judge = TrustAnchorVerifier.createDefaultTrustAnchorVerifier()

		isAnswered(namesOcsp = true, namesList = false, { unseen }, { null }, judge = judge) shouldBe true
	}

	test("an address that only a trusted list names has to answer too") {
		val others = listOf("http://list.test")

		isAnswered(namesOcsp = false, namesList = true, ocsp = { null }, crl = { genuine }, others) shouldBe false
		isAnswered(namesOcsp = false, namesList = false, ocsp = { genuine }, crl = { genuine }, others) shouldBe true
	}

	test("a certificate that nobody was asked about, or that names no address, has no answer") {
		isAnswered(namesOcsp = true, namesList = true, { genuine }, { genuine }, asked = false) shouldBe false
		isAnswered(namesOcsp = false, namesList = false, { null }, { null }) shouldBe false
	}
})

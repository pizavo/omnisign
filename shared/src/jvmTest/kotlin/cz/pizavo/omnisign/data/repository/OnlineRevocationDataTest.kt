package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.crl.CRL
import eu.europa.esig.dss.model.x509.revocation.ocsp.OCSP
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.TrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationSourceAlternateUrlsSupport
import eu.europa.esig.dss.spi.x509.revocation.crl.CRLToken
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPToken
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/**
 * Verifies which addresses [onlineRevocationData] has the sources of a verifier ask, in which order, and that a
 * source that gives nothing is passed over.
 */
class OnlineRevocationDataTest : FunSpec({

	val certificate = mockk<CertificateToken>()
	val issuer = mockk<CertificateToken>()
	val anchor = mockk<CertificateToken>()
	val answer = mockk<OCSPToken>()
	val list = mockk<CRLToken>()

	/** A trusted list that gives [responders] and [lists] as addresses for the anchor. */
	fun trustedList(responders: List<String>, lists: List<String>): ListCertificateSource {
		val source = mockk<ListCertificateSource>()
		val trustedList = mockk<TrustedCertificateSource> {
			every { getAlternativeOCSPUrls(anchor) } returns responders
			every { getAlternativeCRLUrls(anchor) } returns lists
		}
		every { source.sources } returns listOf(CommonCertificateSource(), trustedList)
		return source
	}

	/** A verifier with these sources, which trusts [trusted]. */
	fun verifier(
		responders: RevocationSource<OCSP>?,
		lists: RevocationSource<CRL>?,
		trusted: ListCertificateSource = trustedList(emptyList(), emptyList()),
	): CertificateVerifier = mockk {
		every { ocspSource } returns responders
		every { crlSource } returns lists
		every { trustedCertSources } returns trusted
	}

	test("the answer of a responder comes first, and the list is asked for only when it is wanted") {
		val responders =
			mockk<RevocationSource<OCSP>> { every { getRevocationToken(certificate, issuer) } returns answer }
		val lists = mockk<RevocationSource<CRL>> { every { getRevocationToken(certificate, issuer) } returns list }
		val data = verifier(responders, lists).onlineRevocationData(certificate, issuer, anchor)

		data.take(1).toList() shouldContainExactly listOf(answer)
		verify(exactly = 0) { lists.getRevocationToken(any(), any()) }
		data.toList() shouldContainExactly listOf(answer, list)
	}

	test("a source that fails, gives nothing or is missing is passed over") {
		val failing = mockk<RevocationSource<OCSP>> {
			every { getRevocationToken(certificate, issuer) } throws DSSException("Not now")
		}
		val silent = mockk<RevocationSource<OCSP>> { every { getRevocationToken(certificate, issuer) } returns null }
		val lists = mockk<RevocationSource<CRL>> { every { getRevocationToken(certificate, issuer) } returns list }

		listOf(failing, silent, null).forEach { responders ->
			verifier(responders, lists).onlineRevocationData(certificate, issuer, anchor).toList() shouldContainExactly
				listOf(list)
		}
		verifier(null, null).onlineRevocationData(certificate, issuer, anchor).toList().shouldBeEmpty()
	}

	test("the addresses a trusted list gives for the anchor are asked too, each by its own kind of source") {
		val trusted = trustedList(listOf("http://ocsp.test/"), listOf("http://crl.test/"))
		val responders = mockk<RevocationSourceAlternateUrlsSupport<OCSP>> {
			every { getRevocationToken(certificate, issuer, listOf("http://ocsp.test/")) } returns answer
		}
		val lists = mockk<RevocationSourceAlternateUrlsSupport<CRL>> {
			every { getRevocationToken(certificate, issuer, listOf("http://crl.test/")) } returns list
		}
		val plain = mockk<RevocationSource<CRL>> { every { getRevocationToken(certificate, issuer) } returns list }

		listOf(lists, plain).forEach { source ->
			verifier(responders, source, trusted).onlineRevocationData(certificate, issuer, anchor)
				.toList() shouldContainExactly listOf(answer, list)
		}
	}
})

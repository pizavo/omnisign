package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.matchers.collections.shouldBeEmpty
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic

/**
 * Compares what [OcspResponderVerifier] last said about an OCSP answer while DSS looked for revocation data
 * with what [refusedOcspAnswers] says of it once DSS's report is finished. If they disagreed, an answer that
 * the verdict leaves out could have kept DSS from downloading something newer.
 *
 * @param stored The certificates in the user's trust settings, each with its type.
 */
internal class ResponderDecisions(private val stored: List<Pair<CertificateToken, TrustedCertificateType>>) {

	private val said = mutableMapOf<Pair<String, String>, Boolean>()

	private val disagreements = mutableListOf<String>()

	/** How many answers were compared. */
	var compared = 0
		private set

	/** How often DSS validated the document. */
	var rounds = 0
		private set

	/** Note what the check of [verifier] says from now on, unless it has DSS's own check. */
	fun listenTo(verifier: CommonCertificateVerifier) {
		if (verifier.revocationDataVerifier !is OcspResponderVerifier) return
		val rule = spyk(verifier.ocspResponderRule(stored)) {
			every { mayAnswer(any(), any(), any(), any()) } answers {
				val (signer, certificate) = listOf(firstArg<CertificateToken>(), secondArg())
				callOriginal().also { said[signer.dssIdAsString to certificate.dssIdAsString] = it }
			}
		}
		val authorities = verifier.timestampAuthorityRule(stored)
		verifier.revocationDataVerifier =
			OcspResponderVerifier(rule, authorities, verifier) { verifier.trustedCertSources }
	}

	/**
	 * What [validation] returns. It fails when a verdict on the way counted an answer that the check had
	 * refused, or refused one that the check had let count. A document that is validated twice is compared
	 * each time, as the second time DSS may know more.
	 */
	suspend fun <T> compareDuring(validation: suspend () -> T): T {
		mockkStatic(DiagnosticData::refusedOcspAnswers)
		every { any<DiagnosticData>().refusedOcspAnswers(any(), any()) } answers {
			callOriginal().also { compare(firstArg(), it) }
		}
		return try {
			validation()
		} finally {
			unmockkStatic(DiagnosticData::refusedOcspAnswers)
		}.also { disagreements.shouldBeEmpty() }
	}

	/** Compare what the check said since the last time with the answers [refused] for the verdict on [data]. */
	private fun compare(data: DiagnosticData, refused: Map<String, Set<String>>) {
		rounds++
		data.usedCertificates.forEach { certificate ->
			val answers = certificate.certificateRevocationData.filter { it.revocationType == RevocationType.OCSP }
			answers.forEach { answer ->
				val counted = answer.id !in refused[certificate.id].orEmpty()
				said[answer.signingCertificate?.id.orEmpty() to certificate.id]?.let { let ->
					compared++
					if (let != counted) disagreements += "${certificate.commonName}: check $let, verdict $counted"
				}
			}
		}
		said.clear()
	}
}

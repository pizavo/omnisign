package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.spi.DSSUtils
import java.util.Date

/**
 * The [refused] OCSP answers, and with them those whose signer's certificate was revoked: their identifiers by
 * the identifier of the certificate they report on. DSS asks for revocation data about the signer of an answer,
 * but not what that data says, so whoever stole the key of a responder could still vouch for any certificate.
 *
 * An answer from before the revocation counts, but only when a [valid] timestamp covers it and was made before the
 * revocation. The time in the answer proves nothing, because its signer wrote it.
 *
 * A timestamp is no proof while its own authority's certificates are known to be good from a refused answer
 * alone. So the proofs are gathered from none upwards: otherwise a stolen responder key could vouch for a stolen
 * key of a timestamp authority, whose timestamp then proves that the responder's answers are old.
 *
 * An answer that counts for nothing does not end the suspension of another signer either. So the search goes on
 * with what it found among the [refused] until there is nothing more to find. It ends because nothing it refused
 * is taken back.
 *
 * A signer whose certificate carries `id-pkix-ocsp-nocheck` is not asked about, since its issuer says so (RFC 6960,
 * section 4.2.2.2.1), nor is one that is trusted itself.
 *
 * @param refused The answers whose signer may not answer for the certificate (see [refusedOcspAnswers]).
 * @param valid Whether a timestamp is valid, apart from what the answers say.
 */
internal fun DiagnosticData.withAnswersOfRevokedResponders(
	refused: Map<String, Set<String>>,
	valid: (TimestampWrapper) -> Boolean,
): Map<String, Set<String>> {
	val doubtful = answersOfRevokedResponders(refused)
	if (doubtful.isEmpty()) return refused
	val candidates = timestampList.filter(valid)
	var proofs = emptyList<TimestampWrapper>()
	while (true) {
		val unproven = doubtful.filterNot { answer -> proofs.any { it.provesAgeOf(answer) } }
		val all = (refused.keys + unproven.map { it.certificateId }).associateWith { id ->
			refused[id].orEmpty() + unproven.filter { it.certificateId == id }.map { it.answerId }
		}
		val resting = restingOn(all.keys)
		val next = candidates.filter { it.id !in resting }
		if (next.size == proofs.size) return if (all == refused) all else withAnswersOfRevokedResponders(all, valid)
		proofs = next
	}
}

/**
 * Whether this timestamp is intact and its authority trusted for timestamps, as [authorities] decides, and neither
 * it nor one above it known to be revoked, as far as DSS's data tells without a verdict on it.
 */
internal fun TimestampWrapper.isIntactAndTrusted(authorities: TimestampAuthorityRule): Boolean {
	val signer = signingCertificate ?: return false
	val issuers = listOf(signer) + signer.certificateChain
	val chain = issuers.take(issuers.indexOfFirst { it.isTrusted } + 1)
	return isMessageImprintDataFound && isMessageImprintDataIntact && isSignatureValid && chain.isNotEmpty() &&
		chain.all { it.revokedSince(emptyMap()) == null } &&
		authorities.mayStateTime(chain.map { DSSUtils.loadCertificate(it.binaries ?: return false) })
}

/** The OCSP answers that are not [refused] and whose signer's certificate was revoked at some time. */
private fun DiagnosticData.answersOfRevokedResponders(refused: Map<String, Set<String>>): List<DoubtfulAnswer> =
	usedCertificates.flatMap { certificate ->
		certificate.certificateRevocationData
			.filter { it.revocationType == RevocationType.OCSP && it.id !in refused[certificate.id].orEmpty() }
			.mapNotNull { answer ->
				answer.signingCertificate?.revokedSince(refused)?.let { DoubtfulAnswer(certificate.id, answer.id, it) }
			}
	}

/**
 * Since when this certificate is revoked, or `null` when nothing but a [refused] answer says that it is, or when
 * nobody has to ask.
 */
private fun CertificateWrapper.revokedSince(refused: Map<String, Set<String>>): Date? {
	if (isTrusted || isIdPkixOcspNoCheck) return null
	return certificateRevocationData
		.filter { it.isKnown && it.isSignatureValid && it.id !in refused[id].orEmpty() }
		.map {
			val revoked = if (it.isRevoked) it.revocationDate else null
			RevocationStatement(it.productionDate, revoked, it.reason == RevocationReason.CERTIFICATE_HOLD)
		}.revokedSince()
}

/** Whether this timestamp covers [answer] and was made before the certificate of its signer was revoked. */
private fun TimestampWrapper.provesAgeOf(answer: DoubtfulAnswer): Boolean =
	productionTime.before(answer.signerRevoked) && timestampedRevocations.any { it.id == answer.answerId }

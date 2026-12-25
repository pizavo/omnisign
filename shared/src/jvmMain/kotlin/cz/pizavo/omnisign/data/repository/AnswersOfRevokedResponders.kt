package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.spi.DSSUtils
import java.util.Date

/**
 * The [refused] OCSP answers, and with them those whose signer's certificate was revoked, and the timestamps that
 * count without them. DSS asks for revocation data about the signer of an answer, but not what that data says, so
 * whoever stole the key of a responder could still vouch for any certificate.
 *
 * An answer from before the revocation counts, but only when a [valid] timestamp covers it and was made before the
 * revocation. The time in the answer proves nothing, because its signer wrote it.
 *
 * A timestamp is no proof while DSS's verdict on it rests on a refused answer, because that is the [newest] data
 * about its authority or a certificate above it. Older data does not make up for that: whoever has the key of a
 * responder and of a timestamp authority could put a list into the document that is from before the authority was
 * revoked. Newer data does, as a list that DSS downloaded since. So the proofs are gathered from none upwards:
 * otherwise a stolen responder key could vouch for a stolen key of a timestamp authority, whose timestamp then
 * proves that the responder's answers are old.
 *
 * An answer that counts for nothing does not end the suspension of another signer either. So the search goes on
 * with what it found among the [refused] until there is nothing more to find. It ends because nothing it refused
 * is taken back.
 *
 * A signer whose certificate carries `id-pkix-ocsp-nocheck` is not asked about, since its issuer says so (RFC 6960,
 * section 4.2.2.2.1), nor is one that is trusted itself.
 *
 * Nor does DSS ask what the data on an authority above the signer says. When the signer may answer only by a renewed
 * key of the certificate's issuer, the certificates of that key [behind] the answer are asked about like the signer,
 * whatever the signer's own certificate says, and one that has expired vouches no more than a revoked one: the answer
 * names a time before that as easily as any other. Of the other authorities, one is trusted, and the issuer is judged
 * with the certificate itself.
 *
 * @param refused The answers whose signer may not answer for the certificate (see [refusedOcspAnswers]).
 * @param behind The certificates one of which has to be good for an answer to count (see [renewedKeysBehindAnswers]).
 * @param newest What DSS's verdict goes by for a certificate (see [newestAcceptableData]).
 * @param valid Whether a timestamp is valid, apart from what the answers say.
 */
internal fun DiagnosticData.withAnswersOfRevokedResponders(
	refused: Map<String, Set<String>>,
	behind: (CertificateRevocationWrapper, CertificateWrapper) -> List<CertificateWrapper>,
	newest: (CertificateWrapper) -> CertificateRevocationWrapper?,
	valid: (TimestampWrapper) -> Boolean,
): CountingEvidence {
	val doubtful = answersOfRevokedResponders(refused, behind)
	val candidates = timestampList.filter(valid)
	var proofs = emptyList<TimestampWrapper>()
	while (true) {
		DocumentWork.current()?.check()
		val unproven = doubtful.filterNot { answer -> proofs.any { it.provesAgeOf(answer) } }
		val all = (refused.keys + unproven.map { it.certificateId }).associateWith { id ->
			refused[id].orEmpty() + unproven.filter { it.certificateId == id }.map { it.answerId }
		}
		val next = candidates.filterNot { it.restsOn(all, newest) }
		if (next.size == proofs.size) {
			if (all != refused) return withAnswersOfRevokedResponders(all, behind, newest, valid)
			return CountingEvidence(refused, proofs.map { it.id }.toSet())
		}
		proofs = next
	}
}

/**
 * Whether the verdict on this timestamp rests on one of the [refused] answers: one that reports on its authority, or
 * on a certificate between it and the trusted one, where the [newest] data is refused, or says that it was revoked.
 */
private fun TimestampWrapper.restsOn(
	refused: Map<String, Set<String>>,
	newest: (CertificateWrapper) -> CertificateRevocationWrapper?,
): Boolean = (listOfNotNull(signingCertificate) + certificateChain)
	.takeWhile { !it.isTrusted }
	.filter { it.id in refused }
	.any { certificate ->
		val data = newest(certificate)
		data == null || data.isRevoked || data.id in refused.getValue(certificate.id)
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

/**
 * The OCSP answers that are not [refused] and whose signer's certificate was revoked at some time, or all of those
 * [behind] them have been revoked or have expired.
 */
private fun DiagnosticData.answersOfRevokedResponders(
	refused: Map<String, Set<String>>,
	behind: (CertificateRevocationWrapper, CertificateWrapper) -> List<CertificateWrapper>,
): List<DoubtfulAnswer> = usedCertificates.flatMap { certificate ->
	certificate.certificateRevocationData
		.filter { it.revocationType == RevocationType.OCSP && it.id !in refused[certificate.id].orEmpty() }
		.mapNotNull { answer ->
			val signerRevoked = answer.signingCertificate?.revokedSince(refused)
			val keySilent = behind(answer, certificate)
				.map { endOfSay(it.saidToBeRevokedSince(refused), it.notAfter, validationDate) }.endOfAll()
			listOfNotNull(signerRevoked, keySilent).minOrNull()?.let { DoubtfulAnswer(certificate.id, answer.id, it) }
		}
}

/**
 * Since when this certificate is revoked, or `null` when nothing but a [refused] answer says that it is, or when
 * nobody has to ask.
 */
private fun CertificateWrapper.revokedSince(refused: Map<String, Set<String>>): Date? =
	if (isTrusted || isIdPkixOcspNoCheck) null else saidToBeRevokedSince(refused)

/** Since when this certificate is revoked, or `null` when nothing but a [refused] answer says that it is. */
private fun CertificateWrapper.saidToBeRevokedSince(refused: Map<String, Set<String>>): Date? =
	certificateRevocationData
		.filter { it.isKnown && it.isSignatureValid && it.id !in refused[id].orEmpty() }
		.map {
			val revoked = if (it.isRevoked) it.revocationDate else null
			RevocationStatement(it.productionDate, revoked, it.reason == RevocationReason.CERTIFICATE_HOLD)
		}.revokedSince()

/** Whether this timestamp covers [answer] and was made before the signer of that one lost its say. */
private fun TimestampWrapper.provesAgeOf(answer: DoubtfulAnswer): Boolean =
	productionTime.before(answer.signerSilent) && timestampedRevocations.any { it.id == answer.answerId }

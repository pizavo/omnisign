package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.TokenIssuerSelector
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import java.util.Date

/**
 * DSS's check of the revocation data it gathers, which also asks whether the signer of an OCSP answer may
 * answer for the certificate, as [rule] decides. An answer whose signer may not is neither acceptable nor
 * fresh, so DSS goes on as if it did not have it: it downloads newer data although the document holds the
 * answer, turns to the revocation list when a responder gave it, and says that newer data is missing when
 * none can be had. DSS alone would be content with any answer whose signer needs no revocation data itself,
 * and [refusedOcspAnswers], which leaves the answer out of the verdict, comes too late to download anything.
 *
 * Both decide from the same certificates: those DSS has processed, which its report names, and the trusted
 * ones (see [knownCertificates]). A certificate that only lies in an answer, or in the document, decides
 * nothing. If it did here, an answer the verdict leaves out could keep the revocation list from being
 * downloaded, and the report would only say that nothing is known about the certificate. DSS does process
 * such a certificate once it takes it for the issuer of something, a downloaded revocation list for one,
 * which it may where an authority has several certificates. One that a trusted authority issued counts then.
 *
 * For the same reason an answer counts for nothing here when the certificate of its signer was revoked, unless a
 * timestamp proves that the answer is older (see [withAnswersOfRevokedResponders]). DSS asks only whether the
 * certificate was good when it is first known to exist, which an older answer of the same signer may prove. It is
 * content with data on the signer from that time as well, so a revocation list in the document could hide that the
 * signer was revoked since. Therefore newer data is downloaded here when the document's is older than the answer.
 * All that holds for the certificates of a renewed key too when the signer may answer by that key alone (see
 * [OcspResponderRule.renewedKeysBehind]), of which DSS asks nothing. They vouch for nothing either once they expired.
 *
 * Only a timestamp that the verdict accepts proves how old an answer is. There is no verdict yet while DSS gathers
 * revocation data, so [authorities] decides from the certificates behind a timestamp. What only a verdict can tell,
 * such as that nobody knows whether they were revoked, it tells afterwards (see [agreesOnProofs]).
 *
 * The same goes for the time since when DSS takes a signature to exist, on which depends whether the data in the
 * document is new enough. DSS asks this check about the authority of the timestamp, and would be content with any
 * data that calls it good, however old. Here an authority that was revoked says nothing any more (see
 * [isCertificateChainValid]), and the rest again is for the verdict to tell.
 *
 * Everything else is checked as a [WorkCheckingRevocationDataVerifier] does, which is how DSS checks it by
 * default, within the computing time a document may take.
 *
 * An offline copy of a verifier shares its check, and nothing is downloaded for such a copy here either.
 *
 * It also remembers whom each signer has answered for ([answeredFor]), which nothing else tells once an answer is
 * refused.
 *
 * @param rule Decides who may answer for a certificate.
 * @param authorities Decides whose timestamps may prove how old an answer is.
 * @param online Has the sources that newer data on the signer of an answer is downloaded from, those of the
 *   verifier this check belongs to; `null` for a check that downloads nothing itself.
 * @param trusted Gives the certificates of the trusted lists and of the user's trust settings.
 */
internal class OcspResponderVerifier(
	private val rule: OcspResponderRule,
	private val authorities: TimestampAuthorityRule,
	private val online: CertificateVerifier? = null,
	private val trusted: () -> ListCertificateSource,
) : WorkCheckingRevocationDataVerifier() {

	private var validation: ValidationContext? = null

	/** The signers of answers, and the keys behind them, that newer data was asked for in this validation. */
	private val askedAbout = mutableSetOf<CertificateToken>()

	/** The timestamps that were taken for proof since the last verdict that disagreed. */
	private val takenForProof = mutableSetOf<String>()

	/**
	 * The validation that has gathered its data. After it DSS only looks whether the document itself holds all data, to
	 * name the level of a signature, and does not ask then what a timestamp proves.
	 */
	private var gathered: ValidationContext? = null

	/** The timestamps that may still prove something, or `null` before the first verdict, when any may. */
	private var accepted: Set<String>? = null

	/** The certificates that each signer of revocation data has answered for, all by their DSS identifiers. */
	private val answered = mutableMapOf<String, MutableSet<String>>()

	public override fun setValidationContext(validationContext: ValidationContext?) {
		super.setValidationContext(validationContext)
		if (validationContext !== validation) askedAbout.clear()
		validation = validationContext
	}

	/**
	 * Have the signers of all OCSP answers in [context] checked with data as new as [askForNewerData] wants it.
	 * DSS asks only about the answers it needs while it looks for revocation data, but the verdict chooses among all.
	 */
	fun checkAllResponders(context: ValidationContext) {
		setValidationContext(context)
		do {
			val answers = context.processedRevocations.toList()
			answers.forEach { mayCount(it, signerOf(it)) }
			context.validate()
		} while (context.processedRevocations.size > answers.size)
		gathered = context
	}

	/**
	 * Whether every timestamp that was taken for proof in a validation, here or by DSS ([noteProof]), is among those
	 * that count in its verdict, the [accepted] ones. No other proves anything from here on, so once this said no, a
	 * new validation asks for what the timestamps had spared. When that one's verdict disagrees as well, no timestamp
	 * proves anything any more, so that a document is validated three times at most, however many timestamps depend on
	 * each other. It may be asked twice about one validation, when fewer timestamps turn out to count.
	 */
	fun agreesOnProofs(accepted: Set<String>): Boolean {
		val before = this.accepted
		val agrees = accepted.containsAll(takenForProof)
		if (!agrees) takenForProof.clear()
		gathered = null
		this.accepted = when {
			before == null -> accepted
			agrees -> before.intersect(accepted)
			else -> emptySet()
		}
		return agrees
	}

	/**
	 * The DSS identifiers of the certificates that the holder of the one with the identifier [signer] has answered for,
	 * whether or not the answers counted, and of those that these have answered for in turn.
	 *
	 * An answer is refused when nothing is known of its signer. DSS takes neither into the document then, so nothing
	 * there tells whom the signer matters to.
	 */
	fun answeredFor(signer: String): Set<String> {
		val subjects = mutableSetOf<String>()
		var signers = setOf(signer)
		while (signers.isNotEmpty()) {
			signers = signers.flatMap { answered[it].orEmpty() }.filterTo(mutableSetOf()) { subjects.add(it) }
		}
		return subjects
	}

	/** Whether [timestamp] may still prove something by the verdicts so far. */
	fun mayProve(timestamp: TimestampToken): Boolean = accepted?.contains(timestamp.dssIdAsString) != false

	/** Note that [timestamp] is taken for proof of what it covers while the data is gathered. */
	fun noteProof(timestamp: TimestampToken) {
		if (gathered == null || gathered === validation) takenForProof += timestamp.dssIdAsString
	}

	/**
	 * Whether [certificateTokenChain] was valid at the time [controlTime]. That of a timestamp's authority was not when
	 * any of it is known to be revoked since before then, whatever older data says. DSS asks this before it takes the
	 * timestamp for proof, with the time since when others prove that the timestamp itself exists, or with the current
	 * one, as whoever has the key of the authority can date a timestamp back.
	 */
	override fun isCertificateChainValid(
		certificateTokenChain: List<CertificateToken>,
		controlTime: Date,
		context: Context,
	): Boolean = super.isCertificateChainValid(certificateTokenChain, controlTime, context) &&
		(context != Context.TIMESTAMP || !wasRevoked(certificateTokenChain, controlTime))

	/** Whether one of [chain] below the first trusted one was revoked by the time [then]. */
	private fun wasRevoked(chain: List<CertificateToken>, then: Date): Boolean {
		val context = validation ?: return false
		return chain.takeWhile { !trusted().isKnown(it) }.any { revokedSince(it, context)?.after(then) == false }
	}

	/** Whether DSS may rely on [revocationToken]. DSS's other overloads end here too. */
	override fun isAcceptable(
		revocationToken: RevocationToken<*>,
		issuerCertificateToken: CertificateToken?,
		certificateChain: List<CertificateToken>,
		controlTime: Date,
	): Boolean {
		val subject = revocationToken.relatedCertificate?.dssIdAsString
		if (issuerCertificateToken != null && subject != null) {
			answered.getOrPut(issuerCertificateToken.dssIdAsString, ::mutableSetOf) += subject
		}
		return mayCount(revocationToken, issuerCertificateToken) &&
			super.isAcceptable(revocationToken, issuerCertificateToken, certificateChain, controlTime)
	}

	override fun isRevocationDataFresh(
		revocationToken: RevocationToken<*>,
		validationTime: Date,
		context: Context,
	): Boolean = super.isRevocationDataFresh(revocationToken, validationTime, context) &&
		mayCount(revocationToken, signerOf(revocationToken))

	/**
	 * The certificate that signed [answer]: the one DSS found when it read the answer, or when the answer came
	 * without it, the one DSS has processed since that its report will name.
	 */
	private fun signerOf(answer: RevocationToken<*>): CertificateToken? = answer.issuerCertificateToken
		?: answer.publicKeyOfTheSigner?.let { TokenIssuerSelector(answer, processed()).issuer }

	/** The certificates DSS has processed by now. */
	private fun processed(): Collection<CertificateToken> = validation?.processedCertificates.orEmpty()

	/**
	 * Whether [answer] is a revocation list, which DSS takes from the issuer of the certificate alone, or was
	 * given by a [signer] that may answer for the certificate and that had not lost its say by then.
	 */
	private fun mayCount(answer: RevocationToken<*>, signer: CertificateToken?): Boolean =
		isAuthorised(answer, signer) && (signer == null || !isOutdated(answer, signer))

	/** Whether [answer] is a revocation list, or was given by a [signer] that may answer for the certificate. */
	private fun isAuthorised(answer: RevocationToken<*>, signer: CertificateToken?): Boolean {
		val certificate = answer.relatedCertificate
		if (answer.revocationType != RevocationType.OCSP || certificate == null) return true
		DocumentWork.current()?.check()
		if (signer == null) return false
		processIssuerOf(signer, answer)
		return rule.mayAnswer(signer, certificate, knownBeside(signer))
	}

	/**
	 * Whether the [signer] of [answer] lost its say because a certificate was revoked or expired, and no timestamp
	 * proves that the answer is older than that.
	 */
	private fun isOutdated(answer: RevocationToken<*>, signer: CertificateToken): Boolean {
		val context = validation ?: return false
		if (answer.revocationType != RevocationType.OCSP) return false
		(listOf(signer).filterNot { isRevocationDataSkip(it) } + keysBehind(answer, signer)).forEach { certificate ->
			context.addCertificateTokenForVerification(certificate)
			askForNewerData(certificate, context) {
				proofsOf(answer, context).minOfOrNull { it.generationTime } ?: context.currentTime
			}
		}
		val silent = signerSilentSince(answer, signer, context) ?: return false
		return proofsOf(answer, context).none { it.generationTime.before(silent) }
	}

	/** The certificates of a renewed key by which alone the [signer] of [answer] may answer. */
	private fun keysBehind(answer: RevocationToken<*>, signer: CertificateToken): List<CertificateToken> =
		answer.relatedCertificate
			?.let { rule.renewedKeysBehind(signer, it, knownBeside(signer)) }.orEmpty()

	/**
	 * Since when the [signer] of [answer] has no say by the data in [context], because its certificate was revoked or
	 * all those of the key behind it were or have expired, or `null` when it has one. A signer that needs no revocation
	 * data, as one that is trusted itself, is not asked about, but the key behind it is.
	 */
	private fun signerSilentSince(
		answer: RevocationToken<*>,
		signer: CertificateToken,
		context: ValidationContext,
	): Date? = listOfNotNull(
		if (isRevocationDataSkip(signer)) null else revokedSince(signer, context),
		keysBehind(answer, signer).map { endOfSay(revokedSince(it, context), it.notAfter, context.currentTime) }
			.endOfAll(),
	).minOrNull()

	/** The timestamps that prove how old [answer] is, as far as [context] tells by now. */
	private fun proofsOf(answer: RevocationToken<*>, context: ValidationContext): List<TimestampToken> =
		context.processedTimestamps
			.filter { timestamp -> timestamp.timestampedReferences.any { it.objectId == answer.dssIdAsString } }
			.filter { proves(it, context) }
			.onEach { noteProof(it) }

	/**
	 * Have newer data on [certificate], that of the signer of an answer or of the key behind it, downloaded, unless
	 * [context] holds some that is as new as the answer, which is known to exist since [age], or some that was
	 * downloaded in this validation.
	 *
	 * Of the data in the document only a revocation list can be new enough: the time in an OCSP answer is written by
	 * its signer, who may have lost its key as well. No data has to be newer than the answer, since a list is issued
	 * once a day or a week, so that there is none for a fresh answer. When nothing newer can be had, what there is
	 * decides.
	 *
	 * Nor is anything downloaded for an offline copy of the verifier, with which DSS looks up the level of a
	 * signature. It does that for every one of a document before it gives one its first timestamp. Such a copy has a
	 * judge of trust of its own. The one of [online] has proven no authority of the document by then
	 * ([ProvenAuthorities]), so the sources would give nothing, and a trial of an extension would keep to that
	 * ([RevocationInquiry]).
	 *
	 * DSS would refuse a list that is newer than the expiry of the certificate and does not say that it reports on
	 * expired ones. One that names the certificate all the same tells the truth, so it is taken.
	 */
	private fun askForNewerData(certificate: CertificateToken, context: ValidationContext, age: () -> Date) {
		if (online == null || trust !== online.trustAnchorVerifier || certificate in askedAbout) return
		val held = context.getRevocationData(certificate)
		if (held.any { !it.isInternal }) return
		val lists = held.filter { it.revocationType == RevocationType.CRL && it.isValid }
		if (lists.maxOfOrNull { it.productionDate }?.before(age()) == false) return
		askedAbout += certificate
		val issuer = rule.issuerOf(certificate, knownBeside(certificate)) ?: return
		val anchor = trustedChainOf(certificate)?.last() ?: return
		online.onlineRevocationData(certificate, issuer, anchor).firstOrNull { isAcceptable(it, Date()) || revokes(it) }
			?.let { context.addRevocationTokenForVerification(it) }
	}

	/** Whether [data] says that its certificate is revoked, and whoever signed it may say so. */
	private fun revokes(data: RevocationToken<*>): Boolean =
		data.status?.isRevoked == true && data.isValid && isAuthorised(data, signerOf(data))

	/** Since when [certificate] is revoked by the data in [context], or `null` when nothing says that it is. */
	private fun revokedSince(certificate: CertificateToken, context: ValidationContext): Date? =
		dataOn(certificate, context)
			.map {
				val since = if (it.status.isRevoked) it.revocationDate else null
				RevocationStatement(it.productionDate, since, it.reason == RevocationReason.CERTIFICATE_HOLD)
			}.revokedSince()

	/** The data in [context] that says something of [certificate] and whose signer may. */
	private fun dataOn(certificate: CertificateToken, context: ValidationContext): List<RevocationToken<*>> =
		context.getRevocationData(certificate)
			.filter { it.status?.isKnown == true && it.isValid && isAuthorised(it, signerOf(it)) }

	/**
	 * Whether the newest data in [context] on [certificate] is an answer of a responder that lost its say at some time.
	 */
	private fun restsOnRevokedResponder(certificate: CertificateToken, context: ValidationContext): Boolean {
		val newest = dataOn(certificate, context).maxByOrNull { it.productionDate } ?: return false
		val signer = signerOf(newest).takeIf { newest.revocationType == RevocationType.OCSP } ?: return false
		return signerSilentSince(newest, signer, context) != null
	}

	/**
	 * Whether [timestamp] proves its time as far as [context] and the verdicts so far tell. The one of an authority
	 * that was revoked at any time does not, as whoever has its key can date a timestamp back. Nor does one of an
	 * authority for which only a revoked responder vouches, not even when a later timestamp proves that answer old:
	 * the verdict finds that out (see [withAnswersOfRevokedResponders]), and asking for newer data does no harm.
	 */
	private fun proves(timestamp: TimestampToken, context: ValidationContext): Boolean {
		if (!mayProve(timestamp) || !timestamp.isValid) return false
		val signer = TokenIssuerSelector(timestamp, processed()).issuer ?: return false
		val chain = trustedChainOf(signer) ?: return false
		return authorities.mayStateTime(chain) &&
			chain.dropLast(1).all { revokedSince(it, context) == null && !restsOnRevokedResponder(it, context) }
	}

	/** [certificate] and those above it up to the first trusted one, or `null` when there is none. */
	private fun trustedChainOf(certificate: CertificateToken): List<CertificateToken>? {
		val chain = linkedSetOf<CertificateToken>()
		var next: CertificateToken? = certificate
		while (next != null && chain.add(next)) {
			if (trusted().isKnown(next)) return chain.toList()
			next = rule.issuerOf(next, knownBeside(next))
		}
		return null
	}

	/** The certificates known by now, [signer] among them, which DSS processes when it takes its answer. */
	private fun knownBeside(signer: CertificateToken): (X500PrincipalHelper) -> Collection<CertificateToken> =
		knownCertificates(processed() + signer, trusted())

	/**
	 * Have DSS process the certificate that issued the [signer]'s, unless it is known already. It decides
	 * whether the signer may answer, and an answer often comes without it, or DSS has not processed it yet.
	 *
	 * DSS looks for it when it validates the signer, which it does for every signer sooner or later and once
	 * only, so having it done here costs no request more. The signer has to be added first, because DSS leaves
	 * a certificate out of its results that it validated without having been given it. So has an issuer that
	 * came with an [answer] DSS has just downloaded, as DSS does not know the certificates of that one yet.
	 */
	private fun processIssuerOf(signer: CertificateToken, answer: RevocationToken<*>) {
		val context = validation ?: return
		if (rule.issuerOf(signer, knownBeside(signer)) != null) return
		context.addCertificateTokenForVerification(signer)
		rule.issuerOf(signer, knownCertificates(answer.certificates, ListCertificateSource()))
			?.let { context.addCertificateTokenForVerification(it) }
		context.getRevocationData(signer)
	}
}

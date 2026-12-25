package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.enumerations.ExtendedKeyUsage
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Decides whether the signer of an OCSP answer may answer for the certificate it reports on, as RFC 6960,
 * 4.2.2.2, asks of everyone who relies on an answer. DSS checks that the signer's chain reaches a trusted
 * certificate, but not whether the signer has any say in this certificate.
 *
 * The signer may answer when it is one of these, and never when it is the certificate itself:
 * 1. The authority that issued the certificate.
 * 2. A responder whose certificate is marked for OCSP signing and was issued by that authority, or by a
 *    trusted one above it: some national identity cards have their responders under the root.
 * 3. A responder that is trusted for itself, which is what the RFC calls a local configuration: a trusted
 *    list names it, or the user trusts its certificate for more than timestamping and that certificate is
 *    marked for OCSP signing. Without the mark the user trusts a person's signatures or what an authority
 *    issues, and neither says anything about the certificates of others.
 *
 * An authority is known by its name and its key together, and anyone can issue a certificate for the name
 * and the key of another: a copy, which seems to put its issuer above that authority. Nothing tells a
 * genuine authority between the issuer and a trusted one from the issuer of such a copy, so only the issuer
 * and the trusted authorities above it have responders. A trusted authority is one that a trusted list names
 * or whose certificate the user trusts. One the user trusts for timestamps only counts as long as no
 * authority trusted for more is above the certificate, as is so for the certificate of a timestamp authority.
 *
 * An authority that renewed its key keeps the name, and the RFC leaves it to the client whether a responder
 * issued with the other key counts. It does here, or an honest answer would turn a good signature
 * indeterminate. The name alone would let in any authority that calls itself the same, though, so the other
 * certificate of that name must be trusted itself, or issued by the issuer or by a trusted one above it.
 *
 * The rule does not ask what was trusted when an answer was made, since that is for its signer to say, who could
 * name a day on which a trusted list did not yet trust the issuer. Whether the signer's own chain was trusted then,
 * DSS checks. DSS also refuses an answer that was made when the certificate of its signer had expired, and the rule
 * does the same for the certificate of a renewed key, at which DSS does not look. Whether that one was revoked is
 * for the caller to find out (see [renewedKeysBehind]).
 *
 * DSS remembers who issued a certificate, and the rule remembers who did not, as the same certificates come
 * up for every answer in a document.
 *
 * @param stored The certificates in the user's trust settings, each with its type.
 * @param listed The certificates a trusted list names for the name and the key of a certificate.
 */
internal class OcspResponderRule(
	stored: List<Pair<CertificateToken, TrustedCertificateType>>,
	private val listed: (CertificateToken) -> Collection<CertificateToken>,
) {
	private val stored = stored.map { (certificate, _) -> certificate }.groupBy { it.entity }

	private val nonAuthorities = nonAuthoritiesAmong(stored.map { (certificate, _) -> certificate })

	private val storedForSigners = stored.filter { (_, type) -> type != TrustedCertificateType.TSA }
		.map { (certificate, _) -> certificate }.groupBy { it.entity }

	private val storedResponders = storedForSigners.filterValues { same -> same.any { it.isMarkedForOcsp() } }.keys

	/** The holders, each with a certificate that names its issuer like them, of which they are not the issuer. */
	private val refuted = mutableSetOf<Pair<String, String>>()

	/**
	 * Whether [signer] may answer for [certificate] in an answer that was [made] at that time.
	 *
	 * @param known The certificates of a name that are at hand, among them the issuers of both and the
	 *   trusted ones (see [knownCertificates]).
	 */
	fun mayAnswer(
		signer: CertificateToken,
		certificate: CertificateToken,
		made: Date,
		known: (X500PrincipalHelper) -> Collection<CertificateToken>,
	): Boolean = signer.entity != certificate.entity &&
		(answersByItself(signer, certificate) || authoritiesBehind(signer, certificate, made, known).any())

	/**
	 * The certificates of a renewed key by which alone [signer] may answer for [certificate]: the one that issued its
	 * own, or that is for its name and key. The signer has a say as long as one of them is good. There are none when
	 * it may answer without them, because of the issuer or of a trusted authority. Whether the issuer was revoked, the
	 * verdict on [certificate] asks itself, and nobody asks that of a certificate that is trusted.
	 *
	 * @param made When the answer was made, as it says.
	 * @param known See [mayAnswer].
	 */
	fun renewedKeysBehind(
		signer: CertificateToken,
		certificate: CertificateToken,
		made: Date,
		known: (X500PrincipalHelper) -> Collection<CertificateToken>,
	): List<CertificateToken> {
		if (answersByItself(signer, certificate)) return emptyList()
		val authorities = authoritiesBehind(signer, certificate, made, known).toList()
		return if (authorities.any { isTrusted(it) || it.issued(certificate) }) emptyList() else authorities
	}

	/** Whether [signer] may answer for [certificate] without another authority behind it. */
	private fun answersByItself(signer: CertificateToken, certificate: CertificateToken): Boolean =
		signer.entity in storedResponders || isListed(signer) || signer.issued(certificate)

	/** The [authoritiesOver] [certificate] by which [signer] may answer: those that issued its own, or its holder. */
	private fun authoritiesBehind(
		signer: CertificateToken,
		certificate: CertificateToken,
		made: Date,
		known: (X500PrincipalHelper) -> Collection<CertificateToken>,
	): Sequence<CertificateToken> {
		val isMarked = signer.isMarkedForOcsp()
		val hasIssuersName = signer.name == certificate.issuerX500Principal
		if (!isMarked && !hasIssuersName) return emptySequence()
		return authoritiesOver(certificate, made, known).asSequence()
			.filter { hasIssuersName && it.entity == signer.entity || isMarked && it.issued(signer) }
	}

	/** The one of the [known] certificates whose holder issued [certificate], or `null` when none did. */
	fun issuerOf(
		certificate: CertificateToken,
		known: (X500PrincipalHelper) -> Collection<CertificateToken>,
	): CertificateToken? =
		known(X500PrincipalHelper(certificate.issuerX500Principal)).firstOrNull { it.issued(certificate) }

	/**
	 * The authorities whose responders may answer for [certificate]: its issuer, the trusted ones above it,
	 * and those of a renewed key whose certificate had not expired when the answer was [made]. The holder of
	 * [certificate] is none of them, whatever other certificates for the same name and key say.
	 */
	private fun authoritiesOver(
		certificate: CertificateToken,
		made: Date,
		known: (X500PrincipalHelper) -> Collection<CertificateToken>,
	): List<CertificateToken> {
		/** The known certificates of authorities called [name]. */
		fun authoritiesNamed(name: X500Principal): List<CertificateToken> = known(X500PrincipalHelper(name)).distinct()
			.filter { it.entity != certificate.entity && isAuthority(it) }

		val issuer = authoritiesNamed(certificate.issuerX500Principal).firstOrNull { it.issued(certificate) }
		val trusted = trustedAbove(certificate, ::authoritiesNamed)
		val forSigners = trusted.filter { isTrustedForSigners(it) }
		val appointing = listOfNotNull(issuer) + forSigners.ifEmpty { trusted }
		val renewed = appointing.map { it.name }.distinct().flatMap(::authoritiesNamed).filter { other ->
			isTrustedForSigners(other) || forSigners.isEmpty() && other.entity in stored ||
				!made.after(other.notAfter) && appointing.any { it.issued(other) }
		}
		return appointing + renewed
	}

	/**
	 * One certificate of each trusted authority above [certificate], whatever it is trusted for.
	 *
	 * The way up from an authority that is not trusted leads through every certificate for its name and key,
	 * since any may be the genuine one, and only trusted authorities are taken from it. The way up from a
	 * trusted authority leads through the trusted certificate alone, because any other may be a copy.
	 *
	 * Anyone can put many certificates that name the same issuer into a document, and many authorities of that
	 * name. So the way up goes by the names alone at first, which costs no signature check. Then it is checked
	 * from the trusted authorities downwards: a certificate only against those that a trusted one vouches for.
	 */
	private fun trustedAbove(
		certificate: CertificateToken,
		authoritiesNamed: (X500Principal) -> List<CertificateToken>,
	): List<CertificateToken> {
		val trusted = mutableMapOf<String, CertificateToken>()
		val byIssuersName = mutableMapOf(certificate.issuerX500Principal to mutableListOf(certificate))
		val names = ArrayDeque(byIssuersName.keys)
		while (names.isNotEmpty()) {
			authoritiesNamed(names.removeFirst()).groupBy { it.entity }.forEach { (entity, same) ->
				val originals = stored[entity].orEmpty() + listed(same.first())
				originals.firstOrNull()?.let { trusted[entity] = it }
				originals.ifEmpty { same }.distinct().forEach { other ->
					byIssuersName.getOrPut(other.issuerX500Principal) {
						names += other.issuerX500Principal
						mutableListOf()
					} += other
				}
			}
		}

		val issuers = mutableMapOf<String, MutableSet<String>>()
		val vouchedFor = (trusted.keys + certificate.entity).toMutableSet()
		val vouching = ArrayDeque(trusted.values)
		while (vouching.isNotEmpty()) {
			val authority = vouching.removeFirst()
			byIssuersName[authority.name].orEmpty().filter { authority.issued(it) }.forEach { below ->
				issuers.getOrPut(below.entity) { mutableSetOf() } += authority.entity
				if (vouchedFor.add(below.entity)) vouching += below
			}
		}

		val above = mutableSetOf<String>()
		val pending = ArrayDeque(listOf(certificate.entity))
		while (pending.isNotEmpty()) {
			pending += issuers[pending.removeFirst()].orEmpty().filter { above.add(it) }
		}
		return trusted.filterKeys { it in above }.values.toList()
	}

	/**
	 * Whether [other] is the certificate of an authority. A trusted list decides for the ones it names, and
	 * the certificate the user trusts for the ones that have its name and key. Any other certificate has to
	 * say so itself, which one of version 1 cannot.
	 */
	private fun isAuthority(other: CertificateToken): Boolean = when {
		isListed(other) -> true
		other.entity in stored -> other.entity !in nonAuthorities
		else -> other.isMarkedAsAuthority()
	}

	/** Whether a trusted list names [other], or the user trusts it for more than timestamps. */
	private fun isTrustedForSigners(other: CertificateToken): Boolean =
		other.entity in storedForSigners || isListed(other)

	/** Whether a trusted list names [other], or the user trusts it for anything. */
	private fun isTrusted(other: CertificateToken): Boolean = other.entity in stored || isListed(other)

	/** Whether a trusted list names [other]. */
	private fun isListed(other: CertificateToken): Boolean = listed(other).isNotEmpty()

	/** Whether this certificate's key signed [other], which names this certificate as its issuer. */
	private fun CertificateToken.issued(other: CertificateToken): Boolean {
		val claim = entity to other.dssIdAsString
		return when {
			other.issuerX500Principal != name || claim in refuted -> false
			other.entity == entity && other.isSelfSigned -> true
			else -> other.isSignedBy(this).also { if (!it) refuted += claim }
		}
	}

	/** Whether this certificate says that its holder may sign OCSP answers. */
	private fun CertificateToken.isMarkedForOcsp(): Boolean = isMarkedFor(ExtendedKeyUsage.OCSP_SIGNING)

	/** The name of the holder of this certificate. */
	private val CertificateToken.name: X500Principal get() = subject.principal

	/** The name and the key of the holder of this certificate, which all certificates of that holder share. */
	private val CertificateToken.entity: String get() = entityKey.asXmlId()
}

/**
 * The [OcspResponderRule] under which this verifier's answers count, where [stored] are the certificates in
 * the user's trust settings and the trusted lists are the ones this verifier trusts.
 */
internal fun CertificateVerifier.ocspResponderRule(
	stored: List<Pair<CertificateToken, TrustedCertificateType>>,
): OcspResponderRule = OcspResponderRule(stored) { certificate ->
	trustedCertSources.sources.filter { it.certificateSourceType == CertificateSourceType.TRUSTED_LIST }
		.flatMap { it.getByEntityKey(certificate.entityKey) }
}

/**
 * The certificates an [OcspResponderRule] decides from, by their name: those DSS has [processed], which are
 * the ones its report names, and the [trusted] ones, whether DSS came across them or not.
 */
internal fun knownCertificates(
	processed: Collection<CertificateToken>,
	trusted: ListCertificateSource,
): (X500PrincipalHelper) -> Collection<CertificateToken> {
	val named = processed.groupBy { it.subject.principal }
	return { name -> named[name.principal].orEmpty() + trusted.getBySubject(name) }
}

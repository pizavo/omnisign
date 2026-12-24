package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.trust.certFingerprint
import cz.pizavo.omnisign.domain.model.text.shownInMessage
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.CertificateExtensionsUtils
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import io.github.oshai.kotlinlogging.KotlinLogging
import java.security.PublicKey
import java.util.Date

private val logger = KotlinLogging.logger {}

/**
 * Tells which issuers of the certificates in one document operation are proven certificate authorities, so
 * that only the certificates they issued decide which OCSP responder or revocation list is asked for
 * ([AuthorityCheckedOcspSource] and [AuthorityCheckedCrlSource]).
 *
 * DSS asks the addresses of any certificate whose chain reaches a trust anchor, also when an issuer in it
 * is an ordinary certificate, which vouches for nothing. The validation policy rejects such a chain, but
 * only once the requests are sent. So an issuer counts as proven only when it is a trust anchor, or
 * says it is an authority, in its basic constraints and, where it has one, its key usage, and was itself
 * issued by a proven one. What an issuer says of itself proves nothing without those above it, as the
 * document's maker can write that into a certificate too.
 *
 * It is the [TrustAnchorVerifier] of a verifier, configured as DSS's default one is, because DSS asks that
 * one about each certificate of a chain, from the lowest up to the first trusted one, just before it asks
 * for revocation data. By then DSS has found the issuer of each, in the document, among the trusted
 * certificates or at the address the certificate names, and checked its signature, so [isTrustedAtTime]
 * only notes the certificates it is asked about. An issuer DSS has not asked about is not proven.
 *
 * Each verifier [DssServiceFactory] builds has one of its own, so nothing is carried over from one
 * operation to another.
 *
 * @property isTrustAnchor Whether a certificate is one of the verifier's trust anchors.
 */
class ProvenAuthorities(private val isTrustAnchor: (CertificateToken) -> Boolean) : TrustAnchorVerifier() {

	private val known = mutableMapOf<PublicKey, MutableMap<CertificateToken, CertificateToken>>()
	private val reported = mutableSetOf<CertificateToken>()

	init {
		isUseSunsetDate = true
	}

	/** DSS's answer for [certificateToken], which is noted as one of the chains' certificates. */
	@Synchronized
	override fun isTrustedAtTime(certificateToken: CertificateToken, controlTime: Date?, context: Context?): Boolean {
		val sameKey = known.getOrPut(certificateToken.publicKey) { mutableMapOf() }
		if (certificateToken !in sameKey || certificateToken.publicKeyOfTheSigner != null) {
			sameKey[certificateToken] = certificateToken
		}
		return super.isTrustedAtTime(certificateToken, controlTime, context)
	}

	/**
	 * Whether [issuer], which signed [certificate], is a proven authority, so that the revocation addresses
	 * [certificate] names may be asked. Where they may not, a warning names the certificate that lacks the
	 * proof, once for each such certificate.
	 */
	@Synchronized
	fun vouchFor(certificate: CertificateToken, issuer: CertificateToken): Boolean {
		val authorities = authoritiesFrom(issuer)
		if (authorities.any(isTrustAnchor)) return true
		val unproven = authorities.firstOrNull { !it.saysItIsAnAuthority() } ?: authorities.last()
		if (certificate.namesRevocationAddress() && reported.add(unproven)) {
			logger.warn {
				"The revocation data of the certificate '${certificate.shownName()}' is not fetched from the " +
						"addresses it names, because its issuer is not proven to be a certificate authority: the " +
						"proof is missing for '${unproven.shownName()}' (${certFingerprint(unproven.encoded)}). Add " +
						"that certificate to the trusted certificates only if it is an authority of your own " +
						"organization. Otherwise treat the certificates below it as forged."
			}
		}
		return false
	}

	/**
	 * [issuer], followed by the certificates that hold a key above it, as far up as each one between says it
	 * is an authority. Several certificates can hold the same key, such as cross-certified ones.
	 */
	private fun authoritiesFrom(issuer: CertificateToken): Set<CertificateToken> {
		val authorities = mutableSetOf<CertificateToken>()
		val pending = ArrayDeque(holdersOf(issuer.publicKey) + issuer)
		while (pending.isNotEmpty()) {
			val authority = pending.removeFirst()
			if (authorities.add(authority) && authority.saysItIsAnAuthority()) {
				authority.publicKeyOfTheSigner?.let { pending += holdersOf(it) }
			}
		}
		return authorities
	}

	/** The certificates of the chains so far that hold [key]. */
	private fun holdersOf(key: PublicKey): Collection<CertificateToken> = known[key]?.values.orEmpty()

	/**
	 * Whether the certificate says that its holder may issue certificates: `cA` in its basic constraints, and
	 * `keyCertSign` in its key usage unless it has none.
	 */
	private fun CertificateToken.saysItIsAnAuthority(): Boolean {
		val keyUsage = certificate.keyUsage
		return isCA && (keyUsage == null || keyUsage[KEY_CERT_SIGN])
	}

	/** The certificate's subject as a log line shows it, since whoever made the certificate chose it. */
	private fun CertificateToken.shownName(): String = shownInMessage(certificate.subjectX500Principal.name)

	/** Whether the certificate names an OCSP responder or a revocation list. */
	private fun CertificateToken.namesRevocationAddress(): Boolean =
		CertificateExtensionsUtils.getOCSPAccessUrls(this).isNotEmpty() ||
				CertificateExtensionsUtils.getCRLAccessUrls(this).isNotEmpty()

	private companion object {
		/** The place of `keyCertSign` in a certificate's key usage. */
		const val KEY_CERT_SIGN = 5
	}
}

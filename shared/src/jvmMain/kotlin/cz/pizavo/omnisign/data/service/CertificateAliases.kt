package cz.pizavo.omnisign.data.service

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.commonNameOf
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TokenInfo
import java.security.cert.X509Certificate

/**
 * The aliases that name one certificate among all those listed with it from the same token.
 *
 * An alias is a certificate's common name, serial number and token ([pkcs11CertAlias]). A serial number is
 * unique only among the certificates of one issuer, so two certificates of a token can share all three. When
 * they do, each is listed under the alias that has a fingerprint of the certificate in it as well
 * ([fingerprintedPkcs11CertAlias]), and any other certificate keeps the alias it has always had. A certificate whose
 * alias is the one that earlier versions gave another one is listed with its fingerprint too, as nothing tells which
 * of the two a saved alias means.
 *
 * @property listed The alias the certificate is listed under, which no other certificate listed with it has.
 * @property others The further aliases that name this certificate and no other one listed with it: the one with
 *   the fingerprint, which a user may have saved while another certificate shared the alias, the one that
 *   earlier versions listed it under ([earlierPkcs11CertAlias]), and those as a screen or a terminal shows them
 *   ([shownInReport]), where a name with a line break or another control character in it reads differently.
 * @property shared The aliases that name this certificate and another one listed with it, so that neither can be
 *   chosen by them.
 * @property issuer The common name of the certificate's issuer, or its whole distinguished name when it has none,
 *   which tells the user which certificate an alias in a message names.
 */
internal data class CertificateAliases(
	val listed: String,
	val others: Set<String>,
	val shared: Set<String>,
	val issuer: String,
) {

	/**
	 * What the aliases of one certificate are chosen from.
	 *
	 * @property certificate The certificate, by which one that stands in two slots counts as one.
	 * @property plain The alias without a fingerprint ([pkcs11CertAlias]).
	 * @property fingerprinted The alias with the first digits of one ([fingerprintedPkcs11CertAlias]), which tells
	 *   the certificate from any other here, unless somebody made two whose fingerprints begin alike.
	 * @property earlier The alias earlier versions gave the certificate ([earlierPkcs11CertAlias]).
	 */
	private data class Candidates(
		val certificate: X509Certificate,
		val plain: String,
		val fingerprinted: String,
		val earlier: String,
	) {

		/** [plain] and [fingerprinted] as the user reads them in a list and in a message. */
		val shown: Set<String> = setOf(shownInReport(plain), shownInReport(fingerprinted))
	}

	companion object {

		/**
		 * The aliases of each of [certificates], all those read together from [tokenInfo], in the same order. A
		 * certificate that stands among them twice, as in two slots of a card, has the same aliases both times.
		 */
		fun of(certificates: List<X509Certificate>, tokenInfo: TokenInfo): List<CertificateAliases> {
			val all = certificates.map { certificate ->
				Candidates(
					certificate = certificate,
					plain = pkcs11CertAlias(certificate, tokenInfo),
					fingerprinted = fingerprintedPkcs11CertAlias(certificate, tokenInfo),
					earlier = earlierPkcs11CertAlias(certificate, tokenInfo),
				)
			}
			val distinct = all.toSet()
			return all.zip(certificates) { own, certificate ->
				val listed = when {
					distinct.count { own.plain == it.plain || own.plain == it.earlier } == 1 -> own.plain
					distinct.count { own.fingerprinted == it.fingerprinted } == 1 -> own.fingerprinted
					else -> wholeFingerprintPkcs11CertAlias(certificate, tokenInfo)
				}
				val (others, shared) = (setOf(own.plain, own.earlier, own.fingerprinted) + own.shown - listed)
					.filter { own in namedBy(it, distinct) }
					.partition { namedBy(it, distinct).size == 1 }
				CertificateAliases(
					listed = listed,
					others = others.toSet(),
					shared = shared.toSet(),
					issuer = issuerNameOf(certificate.issuerX500Principal.name),
				)
			}
		}

		/**
		 * The certificates [alias] names among [certificates]: those that earlier versions listed under it, so
		 * that it keeps naming the one it was saved for, or else those that have it now, without a fingerprint
		 * or with one, or else those shown under it.
		 */
		private fun namedBy(alias: String, certificates: Set<Candidates>): List<Candidates> =
			certificates.filter { it.earlier == alias }
				.ifEmpty { certificates.filter { it.plain == alias } }
				.ifEmpty { certificates.filter { it.fingerprinted == alias } }
				.ifEmpty { certificates.filter { alias in it.shown } }
	}
}

/** The aliases of this certificate, as the listing that returned it found them. */
internal fun CertificateEntry.aliases(): CertificateAliases =
	CertificateAliases(alias, otherAliases, sharedAliases, issuerNameOf(issuerDN))

/**
 * The one of these, all read together from one token, that [alias] names: the one listed under it, or else the one
 * that has it among its other aliases ([CertificateAliases.others]).
 *
 * @param alias The alias the user chose, or saved earlier.
 * @param aliasesOf The aliases of one of these.
 * @return The one named, `null` when [alias] names none of them, or the error that it names several
 *   ([SigningError.aliasNotUnique]), which lists them.
 */
internal fun <T> List<T>.namedBy(alias: String, aliasesOf: (T) -> CertificateAliases): OperationResult<T?> {
	val named = firstOrNull { aliasesOf(it).listed == alias } ?: firstOrNull { alias in aliasesOf(it).others }
	if (named != null) return named.right()
	val sharing = map(aliasesOf).filter { alias in it.shared }.distinctBy { it.listed }
	if (sharing.isEmpty()) return null.right()
	return SigningError.aliasNotUnique(alias, sharing.joinToString("; ") { "${it.listed} (${it.issuer})" }).left()
}

/**
 * The error that [alias] names several certificates of the token [tokenInfo], when one of these, all listed from it
 * without a login, has that alias and is another certificate than [certificate], whose key the token gave for it once
 * it was logged in to; or `null` when it does not.
 *
 * A token may show a certificate only after a login, and only in the slot that was opened. Until then the listing has
 * the other one alone under an alias that both share, and whoever chose it there means that one.
 *
 * @param slotId The slot the certificate was chosen in, or `null` when any slot of the token may be meant.
 */
internal fun List<CertificateEntry>.conflictWith(
	certificate: X509Certificate,
	alias: String,
	slotId: Long?,
	tokenInfo: TokenInfo,
): SigningError? {
	val fingerprint = fingerprintOf(certificate)
	val named = filter { slotId == null || it.pkcs11SlotId == slotId }
		.filter { entry -> entry.aliases().let { alias == it.listed || alias in it.others || alias in it.shared } }
		.filter { it.fingerprint != null }
	if (named.isEmpty() || named.any { it.fingerprint == fingerprint }) return null
	val signer =
		fingerprintedPkcs11CertAlias(certificate, tokenInfo) to issuerNameOf(certificate.issuerX500Principal.name)
	val certificates = (listOf(signer) + named.map { it.fingerprintedAlias() to issuerNameOf(it.issuerDN) }).distinct()
	return SigningError.aliasNotUnique(alias, certificates.joinToString("; ") { (own, issuer) -> "$own ($issuer)" })
}

/** The common name in the distinguished name [issuerDN], or [issuerDN] itself when it has none. */
private fun issuerNameOf(issuerDN: String): String = commonNameOf(issuerDN) ?: issuerDN

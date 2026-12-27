package cz.pizavo.omnisign.data.repository

import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.util.CollectionStore
import java.security.cert.X509Certificate

/**
 * This document without the certificates in the signature that was written last. No key is needed for that: a signature
 * does not cover the certificates beside it.
 */
internal fun ByteArray.withoutCertificates(): ByteArray = withCertificates { emptyList() }

/**
 * This document with [added] among the certificates in the signature or timestamp that was written last. No key is
 * needed for that either, but the document has to have room for one more certificate there.
 */
internal fun ByteArray.withAnotherCertificate(added: X509Certificate): ByteArray =
	withCertificates { it + JcaX509CertificateHolder(added) }

/** This document with what [change] makes of the certificates in the signature or timestamp that was written last. */
private fun ByteArray.withCertificates(
	change: (Collection<X509CertificateHolder>) -> Collection<X509CertificateHolder>,
): ByteArray {
	val text = toString(Charsets.ISO_8859_1)
	val hex = Regex("/Contents ?<([0-9A-Fa-f]+)>").findAll(text).last().groups[1]!!
	val container = CMSSignedData(hex.value.hexToByteArray().inputStream())
	val changed = CMSSignedData.replaceCertificatesAndCRLs(
		container, CollectionStore(change(container.certificates.getMatches(null))),
		container.crLs, container.attributeCertificates,
	)
	val written = changed.encoded.toHexString().padEnd(hex.value.length, '0')
	check(written.length == hex.value.length) { "The document has no room for these certificates" }
	return text.replaceRange(hex.range, written).toByteArray(Charsets.ISO_8859_1)
}

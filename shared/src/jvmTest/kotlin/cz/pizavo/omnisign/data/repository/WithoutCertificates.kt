package cz.pizavo.omnisign.data.repository

import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.util.CollectionStore

/**
 * This document without the certificates in the signature that was written last. No key is needed for that: a signature
 * does not cover the certificates beside it.
 */
internal fun ByteArray.withoutCertificates(): ByteArray {
	val text = toString(Charsets.ISO_8859_1)
	val hex = Regex("/Contents ?<([0-9A-Fa-f]+)>").findAll(text).last().groups[1]!!
	val container = CMSSignedData(hex.value.hexToByteArray().inputStream())
	val bare = CMSSignedData.replaceCertificatesAndCRLs(
		container, CollectionStore<X509CertificateHolder>(emptyList()), container.crLs, container.attributeCertificates,
	)
	return text.replaceRange(hex.range, bare.encoded.toHexString().padEnd(hex.value.length, '0'))
		.toByteArray(Charsets.ISO_8859_1)
}

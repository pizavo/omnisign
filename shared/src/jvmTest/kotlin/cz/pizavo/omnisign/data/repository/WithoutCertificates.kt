package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.cms.CMSObjectIdentifiers
import org.bouncycastle.asn1.cms.OtherRevocationInfoFormat
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.SignerInformation
import org.bouncycastle.cms.SignerInformationStore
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

/** This document with an OCSP [answer] beside the certificates in the timestamp that was written last. */
internal fun ByteArray.withOcspAnswer(answer: ByteArray): ByteArray = withContainer { it.withOcspAnswer(answer) }

/** This document with an OCSP [answer] in the timestamp of the signature that was written last. */
internal fun ByteArray.withOcspAnswerInTimestamp(answer: ByteArray): ByteArray = withContainer { signature ->
	val signer = signature.signerInfos.signers.single()
	val place = PKCSObjectIdentifiers.id_aa_signatureTimeStampToken
	val timestamp = CMSSignedData(signer.unsignedAttributes[place].attributeValues.single().toASN1Primitive().encoded)
	val attributes = signer.unsignedAttributes.remove(place)
		.add(place, timestamp.withOcspAnswer(answer).toASN1Structure())
	CMSSignedData.replaceSigners(
		signature, SignerInformationStore(SignerInformation.replaceUnsignedAttributes(signer, attributes)),
	)
}

/** This signature or timestamp with an OCSP [answer] beside its certificates. */
private fun CMSSignedData.withOcspAnswer(answer: ByteArray): CMSSignedData = CMSSignedData.replaceCertificatesAndCRLs(
	this, certificates, attributeCertificates,
	CollectionStore(
		crLs.getMatches(null) +
			OtherRevocationInfoFormat(CMSObjectIdentifiers.id_ri_ocsp_response, ASN1Primitive.fromByteArray(answer)),
	),
)

/** This document with what [change] makes of the certificates in the signature or timestamp that was written last. */
private fun ByteArray.withCertificates(
	change: (Collection<X509CertificateHolder>) -> Collection<X509CertificateHolder>,
): ByteArray = withContainer {
	CMSSignedData.replaceCertificatesAndCRLs(
		it, CollectionStore(change(it.certificates.getMatches(null))), it.attributeCertificates, it.crLs,
	)
}

/** This document with what [change] makes of the signature or timestamp that was written last. */
private fun ByteArray.withContainer(change: (CMSSignedData) -> CMSSignedData): ByteArray {
	val text = toString(Charsets.ISO_8859_1)
	val hex = Regex("/Contents ?<([0-9A-Fa-f]+)>").findAll(text).last().groups[1]!!
	val changed = change(CMSSignedData(hex.value.hexToByteArray().inputStream()))
	val written = changed.encoded.toHexString().padEnd(hex.value.length, '0')
	check(written.length == hex.value.length) { "The document has no room for what was added" }
	return text.replaceRange(hex.range, written).toByteArray(Charsets.ISO_8859_1)
}

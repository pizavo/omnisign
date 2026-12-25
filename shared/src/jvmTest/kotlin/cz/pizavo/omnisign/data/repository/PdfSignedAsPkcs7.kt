package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.AttributeTable
import org.bouncycastle.cert.X509CRLHolder
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder
import java.io.ByteArrayOutputStream
import java.security.cert.X509Certificate
import java.util.Calendar

/**
 * [input] signed once more, by [leaf], as many signing programs do: with a plain PKCS#7 signature
 * (`adbe.pkcs7.detached`) that carries the certificate of [leaf] and that of its [issuer]. DSS reads it
 * at a PKCS#7 level, never at one of the PAdES baseline levels.
 *
 * @param subFilter The format the signature states. DSS reads one that states `ETSI.CAdES.detached` without the
 *   attributes of a CAdES signature as no ETSI signature at all.
 * @param attributes Attributes signed beside the usual ones.
 * @param dated Whether the signature states when it was made, as a baseline signature has to.
 * @param lists Revocation lists that the signature carries.
 */
internal fun pdfSignedAsPkcs7(
	leaf: TestPki.Leaf,
	issuer: X509Certificate,
	input: ByteArray,
	subFilter: COSName = PDSignature.SUBFILTER_ADBE_PKCS7_DETACHED,
	attributes: List<Attribute> = emptyList(),
	dated: Boolean = true,
	lists: List<ByteArray> = emptyList(),
): ByteArray {
	val signature = PDSignature().apply {
		setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
		setSubFilter(subFilter)
		if (dated) signDate = Calendar.getInstance()
	}
	val signed = ByteArrayOutputStream()
	Loader.loadPDF(input).use { document ->
		document.addSignature(signature) { content ->
			val generator = CMSSignedDataGenerator().apply {
				addSignerInfoGenerator(
					JcaSimpleSignerInfoGeneratorBuilder()
						.setSignedAttributeGenerator(AttributeTable(DERSet(attributes.toTypedArray())))
						.build("SHA256withRSA", leaf.privateKey, leaf.certificate)
				)
				addCertificates(JcaCertStore(listOf(leaf.certificate, issuer)))
				lists.forEach { addCRL(X509CRLHolder(it)) }
			}
			generator.generate(CMSProcessableByteArray(content.readBytes()), false).encoded
		}
		document.saveIncremental(signed)
	}
	return signed.toByteArray()
}

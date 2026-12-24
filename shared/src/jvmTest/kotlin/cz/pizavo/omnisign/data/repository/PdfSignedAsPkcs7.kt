package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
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
 */
internal fun pdfSignedAsPkcs7(leaf: TestPki.Leaf, issuer: X509Certificate, input: ByteArray): ByteArray {
	val signature = PDSignature().apply {
		setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
		setSubFilter(PDSignature.SUBFILTER_ADBE_PKCS7_DETACHED)
		signDate = Calendar.getInstance()
	}
	val signed = ByteArrayOutputStream()
	Loader.loadPDF(input).use { document ->
		document.addSignature(signature) { content ->
			val generator = CMSSignedDataGenerator().apply {
				addSignerInfoGenerator(
					JcaSimpleSignerInfoGeneratorBuilder().build("SHA256withRSA", leaf.privateKey, leaf.certificate)
				)
				addCertificates(JcaCertStore(listOf(leaf.certificate, issuer)))
			}
			generator.generate(CMSProcessableByteArray(content.readBytes()), false).encoded
		}
		document.saveIncremental(signed)
	}
	return signed.toByteArray()
}

package cz.pizavo.omnisign.data.repository

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationSquare
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.SignatureOptions
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLNumber
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder
import org.bouncycastle.cert.ocsp.CertificateID
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.bouncycastle.cert.ocsp.OCSPRespBuilder
import org.bouncycastle.cert.ocsp.RespID
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.SignerInfoGeneratorBuilder
import org.bouncycastle.operator.ContentSigner
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TimeStampRequestGenerator
import org.bouncycastle.tsp.TimeStampTokenGenerator
import org.bouncycastle.util.CollectionStore
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant

/**
 * PDFs for specs that hold much more of one thing than an honest document does, so that DSS takes far longer to
 * check them than their size suggests. Each is signed once, unless it says otherwise, with a certificate that an
 * authority in the document issued.
 *
 * The keys are on the curve P-256, which makes the documents quick to build. No certificate names an address.
 */
class CostlyDocuments {

	private val now = Clock.System.now()
	private val from = Date.from((now - 1.days).toJavaInstant())
	private val until = Date.from((now + 3650.days).toJavaInstant())
	private val digests = JcaDigestCalculatorProviderBuilder().build()
	private var serial = 1L

	private val authorityKey = key()
	private val signerKey = key()
	private val timestampKey = key()
	private val strangerKey = key()
	private val rsaKey by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }

	private val authority = certificate("CN=authority", authorityKey, "CN=authority", authorityKey, authority = true)
	private val signer = certificate("CN=signer", signerKey, "CN=authority", authorityKey)
	private val timestamps = certificate(
		"CN=timestamps", timestampKey, "CN=authority", authorityKey, purpose = KeyPurposeId.id_kp_timeStamping,
	)

	/** A document of one page with one signature and nothing out of the ordinary. */
	val signed: ByteArray = sign(blank())

	/** [signed] with [count] more certificates for the signer's name and key, each from an issuer of its own. */
	fun twins(count: Int): ByteArray = withRevocationMaterial(
		List(count) { certificate("CN=signer", signerKey, "CN=stranger $it", strangerKey) }
	)

	/** A signed document with a chain of [count] authorities above the signer, whose last one's issuer is missing. */
	fun chain(count: Int): ByteArray {
		val keys = List(count + 1) { key() }
		val leaf = certificate("CN=signer", signerKey, "CN=link 0", keys[0])
		val links = List(count) {
			certificate("CN=link $it", keys[it], "CN=link ${it + 1}", keys[it + 1], authority = true)
		}
		return withRevocationMaterial(links, document = sign(blank(), certificates = listOf(leaf)))
	}

	/** [signed] with [count] more certificates for the signer and as many revocation lists of their authority. */
	fun revocationLists(count: Int): ByteArray = withRevocationMaterial(
		List(count) { certificate("CN=signer", signerKey, "CN=authority", authorityKey) } + authority,
		lists = List(count) { revocationList(it + 1L) },
	)

	/** [signed] with [count] OCSP answers for the signer's certificate. */
	fun ocspAnswers(count: Int): ByteArray =
		withRevocationMaterial(listOf(authority), answers = List(count) { ocspAnswer(it + 1) })

	/** A document with [count] signatures, one over the other. */
	fun signatures(count: Int): ByteArray = (1..count).fold(blank()) { document, _ -> sign(document) }

	/** [signed] with [count] document timestamps, one over the other. */
	fun timestamps(count: Int): ByteArray = (1..count).fold(signed) { document, _ -> timestamp(document) }

	/** A signed document whose catalog holds an array of [count] references to one object. */
	fun references(count: Int): ByteArray = sign(blank { document ->
		val target = COSObject(COSDictionary().apply { setInt(COSName.getPDFName("A"), 1) })
		document.documentCatalog.cosObject.setItem(NAME, COSArray().apply { repeat(count) { add(target) } })
	})

	/** A signed document whose catalog holds a dictionary of [count] entries. */
	fun entries(count: Int): ByteArray = sign(blank { document ->
		val entries = COSDictionary().apply { repeat(count) { setInt(COSName.getPDFName("Entry$it"), 1) } }
		document.documentCatalog.cosObject.setItem(NAME, entries)
	})

	/** A signed document with [count] annotations on its page, none of which overlaps another. */
	fun annotations(count: Int): ByteArray = sign(blank { document ->
		document.getPage(0).annotations = List(count) {
			PDAnnotationSquare().apply { rectangle = PDRectangle((it % 200) * 3f, (it / 200) * 3f, 1f, 1f) }
		}
	})

	/**
	 * A signed document with a certificate for each of [keys], under the name that [name] gives it. All of them and
	 * the signer's name CN=stranger as their issuer, and an RSA key that is not among [keys] signed them.
	 */
	fun certificatesFor(keys: List<SubjectPublicKeyInfo>, name: (Int) -> String = { "CN=holder $it" }): ByteArray =
		withRevocationMaterial(
			keys.mapIndexed { index, key -> certificate(name(index), key, "CN=stranger", rsaKey) },
			document = sign(blank(), listOf(certificate("CN=signer", signerKey, "CN=stranger", rsaKey))),
		)

	/** A document of one page with a signature made with [key], whose certificate the authority issued. */
	fun signedWith(key: KeyPair): ByteArray =
		sign(blank(), listOf(certificate("CN=signer", key, "CN=authority", authorityKey), authority), key)

	/** A key pair on the curve P-256. */
	private fun key(): KeyPair =
		KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

	/** A certificate for [subject] and [key], signed by [issuer] with [issuerKey]. */
	private fun certificate(
		subject: String,
		key: KeyPair,
		issuer: String,
		issuerKey: KeyPair,
		authority: Boolean = false,
		purpose: KeyPurposeId? = null,
	): X509CertificateHolder = certificate(
		subject, SubjectPublicKeyInfo.getInstance(key.public.encoded), issuer, issuerKey, authority, purpose,
	)

	/** A certificate for [subject] and [key], signed by [issuer] with [issuerKey]. */
	private fun certificate(
		subject: String,
		key: SubjectPublicKeyInfo,
		issuer: String,
		issuerKey: KeyPair,
		authority: Boolean = false,
		purpose: KeyPurposeId? = null,
	): X509CertificateHolder =
		X509v3CertificateBuilder(X500Name(issuer), BigInteger.valueOf(serial++), from, until, X500Name(subject), key)
			.apply {
				if (authority) {
					addExtension(Extension.basicConstraints, true, BasicConstraints(true))
					addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
				}
				purpose?.let { addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(it)) }
			}.build(contentSigner(issuerKey))

	/** The [number]th revocation list of [authority], which names no certificate. */
	private fun revocationList(number: Long): ByteArray =
		X509v2CRLBuilder(authority.subject, issuedAt(number)).setNextUpdate(until)
			.addExtension(Extension.cRLNumber, false, CRLNumber(BigInteger.valueOf(number)))
			.build(contentSigner(authorityKey)).encoded

	/** The [number]th OCSP answer of [authority], which calls [signer] good. */
	private fun ocspAnswer(number: Int): ByteArray {
		val at = issuedAt(number.toLong())
		val id = CertificateID(digests.get(CertificateID.HASH_SHA1), authority, signer.serialNumber)
		val answer = BasicOCSPRespBuilder(RespID(authority.subject))
			.addResponse(id, CertificateStatus.GOOD, at, until, null)
			.build(contentSigner(authorityKey), arrayOf(), at)
		return OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, answer).encoded
	}

	/** A time for the [number]th item of a kind, a different one for each. */
	private fun issuedAt(number: Long): Date = Date.from((now - 1.hours - number.seconds).toJavaInstant())

	/** A PDF of one page, after [edit]. */
	private fun blank(edit: (PDDocument) -> Unit = {}): ByteArray = PDDocument().use { document ->
		document.addPage(PDPage())
		edit(document)
		ByteArrayOutputStream().also { document.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
	}

	/** [document] signed with [key], in a signature that carries [certificates], the signer's first. */
	private fun sign(
		document: ByteArray,
		certificates: List<X509CertificateHolder> = listOf(signer, authority),
		key: KeyPair = signerKey,
	): ByteArray = withSignature(document, "ETSI.CAdES.detached", null) { content ->
		CMSSignedDataGenerator().apply {
			addSignerInfoGenerator(
				SignerInfoGeneratorBuilder(digests).build(contentSigner(key), certificates.first())
			)
			addCertificates(CollectionStore(certificates))
		}.generate(CMSProcessableByteArray(content), false).encoded
	}

	/** [document] with a document timestamp. */
	private fun timestamp(document: ByteArray): ByteArray =
		withSignature(document, "ETSI.RFC3161", "DocTimeStamp") { content ->
			val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
			val generator = TimeStampTokenGenerator(
				SignerInfoGeneratorBuilder(digests).build(contentSigner(timestampKey), timestamps),
				digests.get(sha256),
				ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"),
			).apply { addCertificates(CollectionStore(listOf(timestamps, authority))) }
			val request = TimeStampRequestGenerator().apply { setCertReq(true) }
				.generate(sha256.algorithm, MessageDigest.getInstance("SHA-256").digest(content))
			generator.generate(request, BigInteger.valueOf(serial++), Date()).encoded
		}

	/** [document] with a signature dictionary whose contents [contents] makes of the bytes it covers. */
	private fun withSignature(
		document: ByteArray,
		subFilter: String,
		type: String?,
		contents: (ByteArray) -> ByteArray,
	): ByteArray = Loader.loadPDF(document).use { pdf ->
		val signature = PDSignature().apply {
			setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
			setSubFilter(COSName.getPDFName(subFilter))
			type?.let { setType(COSName.getPDFName(it)) }
			signDate = Calendar.getInstance()
		}
		pdf.addSignature(signature, SignatureOptions().apply { preferredSignatureSize = SIGNATURE_BYTES })
		val out = ByteArrayOutputStream()
		pdf.saveIncrementalForExternalSigning(out).run { setSignature(contents(content.readBytes())) }
		out.toByteArray()
	}

	/** [document] with a DSS dictionary of [certificates], revocation [lists] and OCSP [answers]. */
	private fun withRevocationMaterial(
		certificates: List<X509CertificateHolder>,
		lists: List<ByteArray> = emptyList(),
		answers: List<ByteArray> = emptyList(),
		document: ByteArray = signed,
	): ByteArray = Loader.loadPDF(document).use { pdf ->
		val material = COSDictionary()
		mapOf("Certs" to certificates.map { it.encoded }, "CRLs" to lists, "OCSPs" to answers)
			.filterValues { it.isNotEmpty() }
			.forEach { (name, items) ->
				val streams = COSArray()
				items.forEach { item ->
					streams.add(pdf.document.createCOSStream().also { stream ->
						stream.createOutputStream(COSName.FLATE_DECODE).use { it.write(item) }
					})
				}
				material.setItem(COSName.getPDFName(name), streams)
			}
		val catalog = pdf.documentCatalog.cosObject
		catalog.setItem(COSName.getPDFName("DSS"), material)
		catalog.isNeedToBeUpdated = true
		ByteArrayOutputStream().also { pdf.saveIncremental(it) }.toByteArray()
	}

	/** Signs what BouncyCastle builds with [key]. */
	private fun contentSigner(key: KeyPair): ContentSigner {
		val algorithm = if (key.private is RSAPrivateKey) "SHA256withRSA" else "SHA256withECDSA"
		return JcaContentSignerBuilder(algorithm).build(key.private)
	}

	companion object {
		private const val SIGNATURE_BYTES = 2_600
		private val NAME = COSName.getPDFName("X")
	}
}

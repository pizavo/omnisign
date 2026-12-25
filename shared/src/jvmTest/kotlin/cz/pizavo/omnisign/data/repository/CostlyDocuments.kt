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
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.AttributeTable
import org.bouncycastle.asn1.ess.OtherCertID
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.RSASSAPSSparams
import org.bouncycastle.asn1.x500.RDN
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLNumber
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.GeneralSubtree
import org.bouncycastle.asn1.x509.IssuerSerial
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.NameConstraints
import org.bouncycastle.asn1.x509.PolicyInformation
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
import org.bouncycastle.cms.SimpleAttributeTableGenerator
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
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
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

	private val authority = certificate(
		X500Name("CN=authority"), authorityKey.info(), X500Name("CN=authority"), authorityKey, authority = true,
		extensions = listOf(allowing(ANY_POLICY, times = 1)),
	)
	private val signer = certificate("CN=signer", signerKey, "CN=authority", authorityKey)
	private val timestamps = certificate(
		"CN=timestamps", timestampKey, "CN=authority", authorityKey, purpose = KeyPurposeId.id_kp_timeStamping,
	)

	/** The certificate of the authority that issued the others, for a trust store. */
	val trustAnchor: ByteArray = authority.encoded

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

	/**
	 * A document with two signatures and [count] revocation lists that belong to neither: they came after the first
	 * signature, and what came after the second one has taken their place.
	 */
	fun forgottenLists(count: Int): ByteArray {
		val lists = List(count) { revocationList(it + 1L) }
		return withRevocationMaterial(
			listOf(authority), document = sign(withRevocationMaterial(listOf(authority), lists)),
		)
	}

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
			keys.mapIndexed { index, key -> certificate(X500Name(name(index)), key, X500Name("CN=stranger"), rsaKey) },
			document = sign(blank(), listOf(certificate("CN=signer", signerKey, "CN=stranger", rsaKey))),
		)

	/**
	 * [signed] with a document timestamp that names the issuer of its certificate, a name of [parts] parts, with
	 * these parts in the reverse order.
	 */
	fun reorderedIssuer(parts: Int): ByteArray {
		val names = List(parts) { RDN(BCStyle.CN, DERUTF8String("part $it")) }
		val (held, named) = listOf(names, names.reversed()).map { order ->
			certificate(
				X500Name("CN=timestamps"), timestampKey.info(), X500Name(order.toTypedArray()), authorityKey,
				purpose = KeyPurposeId.id_kp_timeStamping,
			)
		}
		return timestamp(signed, held, named, bytes = SIGNATURE_BYTES + 60 * parts)
	}

	/**
	 * A document whose signature refers to [count] certificates that nobody has, by their digests and the issuer
	 * CN=nobody, and which holds a certificate whose issuer's name has [parts] parts.
	 */
	fun certificateReferences(count: Int, parts: Int): ByteArray {
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
		val nobody = GeneralNames(GeneralName(X500Name("CN=nobody")))
		val references = List(count) {
			val digest = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(it.toByte(), (it shr 8).toByte()))
			OtherCertID(sha256, digest, IssuerSerial(nobody, ASN1Integer(it.toLong())))
		}
		val named = certificate(
			X500Name("CN=named"), signerKey.info(),
			X500Name(Array(parts) { RDN(BCStyle.CN, DERUTF8String("part $it")) }), strangerKey,
		)
		val attribute = Attribute(
			PKCSObjectIdentifiers.id_aa_ets_certificateRefs, DERSet(DERSequence(references.toTypedArray())),
		)
		return withRevocationMaterial(listOf(named), document = sign(blank(), unsigned = listOf(attribute)))
	}

	/** [signed] with one more certificate, whose serial number has [bytes] bytes. */
	fun serialNumber(bytes: Int): ByteArray = withRevocationMaterial(
		listOf(
			certificate(
				X500Name("CN=numbered"), signerKey.info(), X500Name("CN=authority"), authorityKey,
				number = BigInteger(ByteArray(bytes) { 1 }),
			)
		)
	)

	/** A certificate of the authority whose subject has [name] as its common name. */
	fun certificateNamed(name: String): ByteArray = holder(name).encoded

	/** [signed] with one more certificate, whose subject has [name] as its common name. */
	fun holderNamed(name: String): ByteArray = withRevocationMaterial(listOf(holder(name)))

	/** A signed document whose signer's certificate has [count] extensions that nobody knows. */
	fun extensions(count: Int): ByteArray {
		val unknown = List(count) {
			Extension(ASN1ObjectIdentifier("1.3.6.1.4.1.99999.2.$it"), false, byteArrayOf(5, 0))
		}
		val leaf = certificate(
			X500Name("CN=signer"), signerKey.info(), X500Name("CN=authority"), authorityKey, extensions = unknown,
		)
		return sign(blank(), listOf(leaf, authority))
	}

	/**
	 * A document whose signer stands at the end of a chain of [count] authorities under the first one, each of whose
	 * certificates allows [policy], which is any policy unless given, and says so [times] times.
	 */
	fun policies(count: Int, times: Int, policy: String = ANY_POLICY): ByteArray {
		val policies = allowing(policy, times)
		val links = List(count) {
			val issuer = if (it == 0) "CN=authority" else "CN=link ${it - 1}"
			certificate(
				X500Name("CN=link $it"), authorityKey.info(), X500Name(issuer), authorityKey, authority = true,
				extensions = listOf(policies),
			)
		}
		val leaf = certificate(
			X500Name("CN=signer"), signerKey.info(), links.last().subject, authorityKey, extensions = listOf(policies),
		)
		return withRevocationMaterial(links + authority, document = sign(blank(), listOf(leaf)))
	}

	/** A document whose signer has [count] alternative names, and whose authority excludes [count] others. */
	fun nameConstraints(count: Int): ByteArray {
		fun names(tag: String) = Array(count) { GeneralName(GeneralName.uniformResourceIdentifier, "http://$tag$it/") }
		val constraints = NameConstraints(null, names("no").map(::GeneralSubtree).toTypedArray())
		val link = certificate(
			X500Name("CN=link"), authorityKey.info(), X500Name("CN=authority"), authorityKey, true, null,
			listOf(Extension(Extension.nameConstraints, true, constraints.encoded)),
		)
		val leaf = certificate(
			X500Name("CN=signer"), signerKey.info(), X500Name("CN=link"), authorityKey,
			extensions = listOf(Extension(Extension.subjectAlternativeName, false, GeneralNames(names("yes")).encoded)),
		)
		return withRevocationMaterial(listOf(leaf, link, authority), document = sign(blank(), listOf(leaf)))
	}

	/**
	 * A document whose signature and whose signer's certificate are both made with RSASSA-PSS and a salt of
	 * [saltLength] bytes. Both are valid when the RSA key, of 2048 bits, has room for that salt, and the document
	 * still names it when not.
	 */
	fun saltOf(saltLength: Int): ByteArray {
		val issuer = certificate("CN=salt", rsaKey, "CN=salt", rsaKey, authority = true)
		val leaf = certificate(
			X500Name("CN=signer"), rsaKey.info(), X500Name("CN=salt"), rsaKey, signedBy = saltedSigner(saltLength),
		)
		return sign(blank(), listOf(leaf, issuer), signedBy = saltedSigner(saltLength))
	}

	/** A document of one page with a signature made with [key], whose certificate the authority issued. */
	fun signedWith(key: KeyPair): ByteArray =
		sign(blank(), listOf(certificate("CN=signer", key, "CN=authority", authorityKey), authority), key)

	/** A certificate of the authority whose subject has [name] as its common name. */
	private fun holder(name: String): X509CertificateHolder = certificate(
		X500Name(arrayOf(RDN(BCStyle.CN, DERUTF8String(name)))), signerKey.info(), X500Name("CN=authority"),
		authorityKey,
	)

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
	): X509CertificateHolder =
		certificate(X500Name(subject), key.info(), X500Name(issuer), issuerKey, authority, purpose)

	/** The extension of a certificate that allows [policy], and says so [times] times. */
	private fun allowing(policy: String, times: Int) = Extension(
		Extension.certificatePolicies, false,
		DERSequence(Array<ASN1Encodable>(times) { PolicyInformation(ASN1ObjectIdentifier(policy)) }).encoded,
	)

	/** The public key as a certificate holds it. */
	private fun KeyPair.info(): SubjectPublicKeyInfo = SubjectPublicKeyInfo.getInstance(public.encoded)

	/**
	 * A certificate for [subject] and [key] with the serial [number], signed by [issuer] with [issuerKey], with
	 * [extensions] of its own.
	 */
	private fun certificate(
		subject: X500Name,
		key: SubjectPublicKeyInfo,
		issuer: X500Name,
		issuerKey: KeyPair,
		authority: Boolean = false,
		purpose: KeyPurposeId? = null,
		extensions: List<Extension> = emptyList(),
		signedBy: ContentSigner = contentSigner(issuerKey),
		number: BigInteger = BigInteger.valueOf(serial++),
	): X509CertificateHolder =
		X509v3CertificateBuilder(issuer, number, from, until, subject, key)
			.apply {
				if (authority) {
					addExtension(Extension.basicConstraints, true, BasicConstraints(true))
					addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
				}
				purpose?.let { addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(it)) }
				extensions.forEach(::addExtension)
			}.build(signedBy)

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

	/**
	 * [document] signed with [key], or by [signedBy], in a signature with [certificates], the signer's first, and
	 * the attributes [unsigned], which it does not cover.
	 */
	private fun sign(
		document: ByteArray,
		certificates: List<X509CertificateHolder> = listOf(signer, authority),
		key: KeyPair = signerKey,
		signedBy: ContentSigner = contentSigner(key),
		unsigned: List<Attribute> = emptyList(),
	): ByteArray {
		val bytes = SIGNATURE_BYTES + certificates.sumOf { it.encoded.size } + unsigned.sumOf { it.encoded.size }
		return withSignature(document, "ETSI.CAdES.detached", null, bytes) { content ->
			CMSSignedDataGenerator().apply {
				addSignerInfoGenerator(
					SignerInfoGeneratorBuilder(digests)
						.apply {
							if (unsigned.isNotEmpty()) setUnsignedAttributeGenerator(
								SimpleAttributeTableGenerator(AttributeTable(DERSet(unsigned.toTypedArray())))
							)
						}
						.build(signedBy, certificates.first())
				)
				addCertificates(CollectionStore(certificates))
			}.generate(CMSProcessableByteArray(content), false).encoded
		}
	}

	/** [document] with a document timestamp that carries the certificate [held] and names the one of [named]. */
	private fun timestamp(
		document: ByteArray,
		held: X509CertificateHolder = timestamps,
		named: X509CertificateHolder = held,
		bytes: Int = SIGNATURE_BYTES,
	): ByteArray =
		withSignature(document, "ETSI.RFC3161", "DocTimeStamp", bytes) { content ->
			val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
			val generator = TimeStampTokenGenerator(
				SignerInfoGeneratorBuilder(digests).build(contentSigner(timestampKey), named),
				digests.get(sha256),
				ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"),
			).apply { addCertificates(CollectionStore(listOf(held, authority))) }
			val request = TimeStampRequestGenerator().apply { setCertReq(true) }
				.generate(sha256.algorithm, MessageDigest.getInstance("SHA-256").digest(content))
			generator.generate(request, BigInteger.valueOf(serial++), Date()).encoded
		}

	/** [document] with a signature dictionary whose contents, at most [bytes], [contents] makes of what it covers. */
	private fun withSignature(
		document: ByteArray,
		subFilter: String,
		type: String?,
		bytes: Int = SIGNATURE_BYTES,
		contents: (ByteArray) -> ByteArray,
	): ByteArray = Loader.loadPDF(document).use { pdf ->
		val signature = PDSignature().apply {
			setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
			setSubFilter(COSName.getPDFName(subFilter))
			type?.let { setType(COSName.getPDFName(it)) }
			signDate = Calendar.getInstance()
		}
		pdf.addSignature(signature, SignatureOptions().apply { preferredSignatureSize = bytes })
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

	/** Signs with [rsaKey] and names a salt of [length] bytes, though the salt is shorter when the key has no room. */
	private fun saltedSigner(length: Int): ContentSigner {
		val salt = PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, minOf(length, LONGEST_SALT), 1)
		val signer = JcaContentSignerBuilder("SHA256withRSAandMGF1", salt).build(rsaKey.private)
		if (length <= LONGEST_SALT) return signer
		val parameters = RSASSAPSSparams.getInstance(signer.algorithmIdentifier.parameters)
		val named = RSASSAPSSparams(
			parameters.hashAlgorithm, parameters.maskGenAlgorithm, ASN1Integer(length.toLong()), ASN1Integer(1),
		)
		return object : ContentSigner by signer {
			override fun getAlgorithmIdentifier() = AlgorithmIdentifier(PKCSObjectIdentifiers.id_RSASSA_PSS, named)
		}
	}

	companion object {
		/** The longest salt for which an RSA key of 2048 bits has room beside a digest of 32 bytes. */
		const val LONGEST_SALT = 222

		private const val SIGNATURE_BYTES = 2_600
		private val NAME = COSName.getPDFName("X")
		private const val ANY_POLICY = "2.5.29.32.0"
	}
}

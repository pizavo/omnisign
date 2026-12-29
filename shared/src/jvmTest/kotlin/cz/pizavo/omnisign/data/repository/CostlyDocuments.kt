package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pades.validation.RevocationInfoArchival
import eu.europa.esig.dss.spi.OID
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
import org.bouncycastle.asn1.ASN1GeneralizedTime
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1UTCTime
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.AttributeTable
import org.bouncycastle.asn1.esf.CrlIdentifier
import org.bouncycastle.asn1.esf.CrlListID
import org.bouncycastle.asn1.esf.CrlOcspRef
import org.bouncycastle.asn1.esf.CrlValidatedID
import org.bouncycastle.asn1.esf.OcspIdentifier
import org.bouncycastle.asn1.esf.OcspListID
import org.bouncycastle.asn1.esf.OcspResponsesID
import org.bouncycastle.asn1.esf.OtherHash
import org.bouncycastle.asn1.esf.OtherHashAlgAndValue
import org.bouncycastle.asn1.ess.ESSCertIDv2
import org.bouncycastle.asn1.ess.OtherCertID
import org.bouncycastle.asn1.ess.SigningCertificateV2
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.ocsp.ResponderID
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.RSASSAPSSparams
import org.bouncycastle.asn1.x500.RDN
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CertificateList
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
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator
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
 * Documents for specs that hold much more of one thing than an honest document does, so that DSS takes far longer
 * to check them than their size suggests. Each is a PDF and signed once, unless it says otherwise, with a
 * certificate that an authority in the document issued.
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

	/** A document whose signature carries [count] timestamps of something else in the attributes it does not cover. */
	fun signatureTimestamps(count: Int): ByteArray =
		sign(blank(), unsigned = List(count) { signatureTimestamp(token(byteArrayOf(it.toByte()))) })

	/** A signature in a file of its own, which holds what it signs and carries [timestamps] timestamps. */
	fun signatureFile(timestamps: Int): ByteArray = signature(
		"signed".encodeToByteArray(), listOf(signer, authority), contentSigner(signerKey),
		List(timestamps) { signatureTimestamp(token(byteArrayOf(it.toByte()))) }, encapsulated = true,
	)

	/** [signed] with certificates for [count] strangers, whom nobody asks for, and then [timestamps] timestamps. */
	fun strangers(count: Int, timestamps: Int): ByteArray =
		(1..timestamps).fold(withRevocationMaterial(strangers(count))) { document, _ -> timestamp(document) }

	/**
	 * A document with [signatures] signatures, each covered by a dictionary with [lists] revocation lists more than
	 * the one before and by a document timestamp, as a document that several people sign for the archive.
	 */
	fun archived(signatures: Int, lists: Int): ByteArray {
		val all = List(signatures * lists) { revocationList(it + 1L) }
		return (1..signatures).fold(blank()) { document, count ->
			timestamp(withRevocationMaterial(listOf(authority), all.take(count * lists), document = sign(document)))
		}
	}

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
	 * these parts in the reverse order. The serial number it names is that of the certificate, as BouncyCastle, from
	 * 1.87 on, compares the names of the issuers only when the serial numbers are the same.
	 */
	fun reorderedIssuer(parts: Int): ByteArray {
		val names = nameOf(parts).rdNs
		val number = BigInteger.valueOf(serial++)
		val (held, named) = listOf(names, names.reversedArray()).map { order ->
			certificate(
				X500Name("CN=timestamps"), timestampKey.info(), X500Name(order), authorityKey,
				purpose = KeyPurposeId.id_kp_timeStamping, number = number,
			)
		}
		return timestamp(signed, held, named, bytes = SIGNATURE_BYTES + 60 * parts)
	}

	/**
	 * A document whose signature refers to [count] certificates that nobody has, by their digests and the issuer
	 * CN=nobody, and which holds a certificate whose issuer's name has [parts] parts, and those of [others] others.
	 */
	fun certificateReferences(count: Int, parts: Int, others: Int = 0): ByteArray {
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
		val nobody = GeneralNames(GeneralName(X500Name("CN=nobody")))
		val references = List(count) {
			val digest = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(it.toByte(), (it shr 8).toByte()))
			OtherCertID(sha256, digest, IssuerSerial(nobody, ASN1Integer(it.toLong())))
		}
		val named = certificate(X500Name("CN=named"), signerKey.info(), nameOf(parts), strangerKey)
		val attribute = Attribute(
			PKCSObjectIdentifiers.id_aa_ets_certificateRefs, DERSet(DERSequence(references.toTypedArray())),
		)
		return withRevocationMaterial(
			strangers(others) + named, document = sign(blank(), unsigned = listOf(attribute)),
		)
	}

	/** Where a document can hold a timestamp. */
	enum class Place {
		/** Over the document, as a timestamp for the archive does. */
		DOCUMENT,

		/** In the attributes of the signature, after another one that nobody can read. */
		SIGNATURE,

		/** Beside what the document holds for the revocation of one signature (VRI). */
		DICTIONARY,
	}

	/**
	 * A signed document with an OCSP answer of a responder whose name has [parts] parts, and with a timestamp at
	 * [place] that refers to [count] answers of others from the same second, without their digests and in lists of
	 * [length] each. After all this come [later] document timestamps.
	 */
	fun ocspReferences(
		count: Int,
		parts: Int,
		length: Int = 1,
		place: Place = Place.DOCUMENT,
		later: Int = 0,
	): ByteArray {
		val references = List(count) {
			OcspResponsesID(OcspIdentifier(ResponderID(X500Name("CN=responder $it")), ASN1GeneralizedTime(issuedAt(1))))
		}.chunked(length) { CrlOcspRef(null, OcspListID(it.toTypedArray()), null) }
		return (1..later).fold(
			withReferences(references, place, answers = listOf(ocspAnswer(1, RespID(nameOf(parts)))))
		) { document, _ -> timestamp(document) }
	}

	/**
	 * A document with [lists] revocation lists of a stranger, which the signature itself holds when they are
	 * [inSignature], with [dictionaries] dictionaries for the revocation of one signature each, and with a document
	 * timestamp that refers to [count] other lists by their digests.
	 */
	fun listReferences(count: Int, lists: Int, dictionaries: Int = 0, inSignature: Boolean = false): ByteArray {
		val references = List(count) {
			val digest = MessageDigest.getInstance("SHA-1").digest(byteArrayOf(it.toByte(), (it shr 8).toByte()))
			CrlOcspRef(CrlListID(arrayOf(CrlValidatedID(OtherHash(digest)))), null, null)
		}
		val held = List(lists) { revocationList(it + 1L, X500Name("CN=stranger")) }
		if (!inSignature) return withReferences(references, Place.DOCUMENT, held, dictionaries = dictionaries)
		val values = RevocationInfoArchival(held.map(CertificateList::getInstance).toTypedArray(), null, null)
		val attribute = Attribute(OID.adbe_revocationInfoArchival, DERSet(values))
		return withReferences(references, Place.DOCUMENT, document = sign(blank(), signed = listOf(attribute)))
	}

	/**
	 * A document with a dictionary of [lists] revocation lists of a stranger and a document timestamp that refers to
	 * [count] other lists by their digests, then [dictionaries] times a dictionary without any list and one more
	 * document timestamp.
	 */
	fun forgottenReferences(count: Int, lists: Int, dictionaries: Int): ByteArray =
		strangers(dictionaries).fold(listReferences(count, lists)) { document, other ->
			timestamp(withRevocationMaterial(listOf(other), document = document))
		}

	/**
	 * A document whose signature names [count] certificates that nobody has as its signer's, by their digests alone,
	 * and carries [timestamps] timestamps. After it come the certificates of [others] strangers and then [later]
	 * document timestamps.
	 */
	fun signerReferences(count: Int, others: Int = 0, timestamps: Int = 0, later: Int = 0): ByteArray {
		val names = Array(count) {
			ESSCertIDv2(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(it.toByte(), (it shr 8).toByte())))
		}
		val attribute = Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, DERSet(SigningCertificateV2(names)))
		val document = sign(
			blank(), signed = listOf(attribute).filter { count > 0 },
			unsigned = List(timestamps) { signatureTimestamp(token(byteArrayOf(it.toByte()))) },
		)
		return (1..later).fold(withRevocationMaterial(strangers(others), document = document)) { covered, _ ->
			timestamp(covered)
		}
	}

	/**
	 * [signed] with a document timestamp that holds the certificates of [others] strangers and refers to [count]
	 * certificates that nobody has, by their digests alone, and with [later] more document timestamps.
	 */
	fun timestampReferences(count: Int, others: Int, later: Int): ByteArray {
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
		val references = List(count) {
			val digest = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(it.toByte(), (it shr 8).toByte()))
			OtherCertID(sha256, digest)
		}
		val attribute = attribute(PKCSObjectIdentifiers.id_aa_ets_certificateRefs, references)
		return (1..later).fold(
			timestamp(signed, unsigned = listOf(attribute), others = strangers(others))
		) { document, _ -> timestamp(document) }
	}

	/**
	 * A document whose signer stands at the end of a chain of authorities, one of each of [names], the last of which
	 * the first authority issued. It holds a revocation list and an OCSP answer of each, and a document timestamp
	 * that refers to all of this and to each certificate of the chain, by its digest and by its issuer or its
	 * responder, as a signature with complete references does (CAdES-C).
	 */
	fun completeReferences(names: List<X500Name>): ByteArray {
		val issuers = names + authority.subject
		val links = names.mapIndexed { index, name ->
			certificate(name, authorityKey.info(), issuers[index + 1], authorityKey, authority = true)
		}
		val leaf = certificate(X500Name("CN=signer"), signerKey.info(), names.first(), authorityKey)
		val lists = names.mapIndexed { index, name -> revocationList(index + 1L, name) }
		val answers = names.mapIndexed { index, name -> ocspAnswer(index + 1, RespID(name)) }
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)

		/** The SHA-256 digest of [encoded]. */
		fun digest(encoded: ByteArray) = MessageDigest.getInstance("SHA-256").digest(encoded)

		/** The digest of [encoded] as a reference to revocation data holds it. */
		fun hash(encoded: ByteArray) = OtherHash(OtherHashAlgAndValue(sha256, DEROctetString(digest(encoded))))

		val certificates = (links + authority).map {
			OtherCertID(
				sha256, digest(it.encoded),
				IssuerSerial(GeneralNames(GeneralName(it.issuer)), ASN1Integer(it.serialNumber)),
			)
		}
		val revocations = names.mapIndexed { index, name ->
			val issued = issuedAt(index + 1L)
			val list = CrlIdentifier(name, ASN1UTCTime(issued), BigInteger.valueOf(index + 1L))
			val answer = OcspIdentifier(ResponderID(name), ASN1GeneralizedTime(issued))
			CrlOcspRef(
				CrlListID(arrayOf(CrlValidatedID(hash(lists[index]), list))),
				OcspListID(arrayOf(OcspResponsesID(answer, hash(answers[index])))),
				null,
			)
		}
		return timestamp(
			withRevocationMaterial(links + authority, lists, answers, document = sign(blank(), listOf(leaf))),
			unsigned = listOf(
				attribute(PKCSObjectIdentifiers.id_aa_ets_certificateRefs, certificates),
				attribute(PKCSObjectIdentifiers.id_aa_ets_revocationRefs, revocations),
			),
		)
	}

	/**
	 * A signed document with revocation [lists], OCSP [answers] and [dictionaries], and with a timestamp at [place]
	 * that has [references].
	 */
	private fun withReferences(
		references: List<CrlOcspRef>,
		place: Place,
		lists: List<ByteArray> = emptyList(),
		answers: List<ByteArray> = emptyList(),
		dictionaries: Int = 0,
		document: ByteArray = signed,
	): ByteArray {
		val attributes = listOf(attribute(PKCSObjectIdentifiers.id_aa_ets_revocationRefs, references))

		/** What a dictionary adds to [document], with [timestamp] in it. */
		fun with(document: ByteArray, timestamp: ByteArray? = null) =
			withRevocationMaterial(listOf(authority), lists, answers, document, dictionaries, timestamp)
		return when (place) {
			Place.DOCUMENT -> timestamp(with(document), unsigned = attributes)
			Place.SIGNATURE -> {
				val timestamps = listOf(byteArrayOf(5, 0), token(byteArrayOf(1), unsigned = attributes))
				with(sign(blank(), unsigned = timestamps.map(::signatureTimestamp)))
			}
			Place.DICTIONARY -> with(document, token(byteArrayOf(1), unsigned = attributes))
		}
	}

	/** The attribute [type] with a list of [members]. */
	private fun attribute(type: ASN1ObjectIdentifier, members: List<ASN1Encodable>) =
		Attribute(type, DERSet(DERSequence(members.toTypedArray())))

	/** The attribute of a signature that carries the timestamp [token]. */
	private fun signatureTimestamp(token: ByteArray) =
		Attribute(PKCSObjectIdentifiers.id_aa_signatureTimeStampToken, DERSet(ASN1Primitive.fromByteArray(token)))

	/** Certificates for [count] others, which a stranger issued. */
	private fun strangers(count: Int): List<X509CertificateHolder> =
		List(count) { certificate("CN=holder $it", signerKey, "CN=stranger", strangerKey) }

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
	fun extensions(count: Int): ByteArray =
		extensions(List(count) { ASN1ObjectIdentifier("1.3.6.1.4.1.99999.2.$it") })

	/** A signed document whose signer's certificate has [count] extensions with the longest identifiers there are. */
	fun longIdentifiers(count: Int): ByteArray = extensions(List(count) { identifierOf(4_096, it) })

	/** A signed document whose signer's certificate has an extension for each of [identifiers]. */
	private fun extensions(identifiers: List<ASN1ObjectIdentifier>): ByteArray {
		val unknown = identifiers.map { Extension(it, false, byteArrayOf(5, 0)) }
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

	/** The [number]th revocation list of [issuer], which names no certificate. */
	private fun revocationList(number: Long, issuer: X500Name = authority.subject): ByteArray =
		X509v2CRLBuilder(issuer, issuedAt(number)).setNextUpdate(until)
			.addExtension(Extension.cRLNumber, false, CRLNumber(BigInteger.valueOf(number)))
			.build(contentSigner(authorityKey)).encoded

	/** The [number]th OCSP answer of [authority], which calls [signer] good and names [responder]. */
	private fun ocspAnswer(number: Int, responder: RespID = RespID(authority.subject)): ByteArray {
		val at = issuedAt(number.toLong())
		val id = CertificateID(digests.get(CertificateID.HASH_SHA1), authority, signer.serialNumber)
		val answer = BasicOCSPRespBuilder(responder)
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
	 * the attributes [unsigned], which it does not cover, and [signed], which it does.
	 */
	private fun sign(
		document: ByteArray,
		certificates: List<X509CertificateHolder> = listOf(signer, authority),
		key: KeyPair = signerKey,
		signedBy: ContentSigner = contentSigner(key),
		unsigned: List<Attribute> = emptyList(),
		signed: List<Attribute> = emptyList(),
	): ByteArray {
		val bytes = SIGNATURE_BYTES + certificates.sumOf { it.encoded.size } +
			(unsigned + signed).sumOf { it.encoded.size }
		return withSignature(document, "ETSI.CAdES.detached", null, bytes) { content ->
			signature(content, certificates, signedBy, unsigned, signed)
		}
	}

	/** The signature that [sign] makes, or one that holds [content] when it is to be [encapsulated]. */
	private fun signature(
		content: ByteArray,
		certificates: List<X509CertificateHolder>,
		signedBy: ContentSigner,
		unsigned: List<Attribute>,
		signed: List<Attribute> = emptyList(),
		encapsulated: Boolean = false,
	): ByteArray = CMSSignedDataGenerator().apply {
		addSignerInfoGenerator(
			SignerInfoGeneratorBuilder(digests).adding(unsigned)
				.setSignedAttributeGenerator(
					DefaultSignedAttributeTableGenerator(AttributeTable(DERSet(signed.toTypedArray())))
				)
				.build(signedBy, certificates.first())
		)
		addCertificates(CollectionStore(certificates))
	}.generate(CMSProcessableByteArray(content), encapsulated).encoded

	/**
	 * [document] with a document timestamp that carries the certificate [held] and those of [others], names the one of
	 * [named] and has the attributes [unsigned], which it does not cover.
	 */
	private fun timestamp(
		document: ByteArray,
		held: X509CertificateHolder = timestamps,
		named: X509CertificateHolder = held,
		bytes: Int = SIGNATURE_BYTES,
		unsigned: List<Attribute> = emptyList(),
		others: List<X509CertificateHolder> = emptyList(),
	): ByteArray =
		withSignature(
			document, "ETSI.RFC3161", "DocTimeStamp",
			bytes + unsigned.sumOf { it.encoded.size } + others.sumOf { it.encoded.size },
		) { content -> token(content, held, named, unsigned, others) }

	/** A timestamp token for [content] with the certificates and the attributes that [timestamp] gives it. */
	private fun token(
		content: ByteArray,
		held: X509CertificateHolder = timestamps,
		named: X509CertificateHolder = held,
		unsigned: List<Attribute> = emptyList(),
		others: List<X509CertificateHolder> = emptyList(),
	): ByteArray {
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
		val generator = TimeStampTokenGenerator(
			SignerInfoGeneratorBuilder(digests).adding(unsigned).build(contentSigner(timestampKey), named),
			digests.get(sha256),
			ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"),
		).apply { addCertificates(CollectionStore(listOf(held, authority) + others)) }
		val request = TimeStampRequestGenerator().apply { setCertReq(true) }
			.generate(sha256.algorithm, MessageDigest.getInstance("SHA-256").digest(content))
		return generator.generate(request, BigInteger.valueOf(serial++), Date()).encoded
	}

	/** This, for signatures with the attributes [unsigned], which they do not cover. */
	private fun SignerInfoGeneratorBuilder.adding(unsigned: List<Attribute>) = apply {
		if (unsigned.isNotEmpty()) setUnsignedAttributeGenerator(
			SimpleAttributeTableGenerator(AttributeTable(DERSet(unsigned.toTypedArray())))
		)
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

	/**
	 * [document] with a DSS dictionary of [certificates], revocation [lists] and OCSP [answers]. In it are
	 * [dictionaries] for one signature each, which hold nothing, and one more with a [timestamp] unless that is
	 * `null`.
	 */
	private fun withRevocationMaterial(
		certificates: List<X509CertificateHolder>,
		lists: List<ByteArray> = emptyList(),
		answers: List<ByteArray> = emptyList(),
		document: ByteArray = signed,
		dictionaries: Int = 0,
		timestamp: ByteArray? = null,
	): ByteArray = Loader.loadPDF(document).use { pdf ->
		/** A stream of the document that holds [item]. */
		fun stream(item: ByteArray) = pdf.document.createCOSStream().also { stream ->
			stream.createOutputStream(COSName.FLATE_DECODE).use { it.write(item) }
		}

		val material = COSDictionary()
		mapOf("Certs" to certificates.map { it.encoded }, "CRLs" to lists, "OCSPs" to answers)
			.filterValues { it.isNotEmpty() }
			.forEach { (name, items) ->
				material.setItem(COSName.getPDFName(name), COSArray().apply { items.forEach { add(stream(it)) } })
			}
		val forSignatures = List(dictionaries) { COSDictionary() } +
			listOfNotNull(timestamp).map { COSDictionary().apply { setItem(COSName.getPDFName("TS"), stream(it)) } }
		if (forSignatures.isNotEmpty()) {
			material.setItem(COSName.getPDFName("VRI"), COSDictionary().apply {
				forSignatures.forEachIndexed { index, dictionary ->
					setItem(COSName.getPDFName("%040X".format(index)), dictionary)
				}
			})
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
		/** An identifier of [bytes] bytes, all for one number, which ends with [last], at most 127. */
		fun identifierOf(bytes: Int, last: Int = 0): ASN1ObjectIdentifier = ASN1ObjectIdentifier.fromContents(
			ByteArray(bytes) { if (it == bytes - 1) last.toByte() else 0xFF.toByte() }
		)

		/** A name of [parts] parts. */
		fun nameOf(parts: Int) = X500Name(Array(parts) { RDN(BCStyle.CN, DERUTF8String("part $it")) })

		/** The longest salt for which an RSA key of 2048 bits has room beside a digest of 32 bytes. */
		const val LONGEST_SALT = 222

		private const val SIGNATURE_BYTES = 2_600
		private val NAME = COSName.getPDFName("X")
		private const val ANY_POLICY = "2.5.29.32.0"
	}
}

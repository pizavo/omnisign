package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.SignatureValue
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.tsp.KeyEntityTSPSource
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AccessDescription
import org.bouncycastle.asn1.x509.AuthorityInformationAccess
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLDistPoint
import org.bouncycastle.asn1.x509.DistributionPoint
import org.bouncycastle.asn1.x509.DistributionPointName
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.ocsp.BasicOCSPResp
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder
import org.bouncycastle.cert.ocsp.CertificateID
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.bouncycastle.cert.ocsp.OCSPReq
import org.bouncycastle.cert.ocsp.OCSPRespBuilder
import org.bouncycastle.cert.ocsp.RespID
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Security
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * A public key infrastructure for specs, whose addresses are all on one server on the loopback interface
 * that records what it is asked for.
 *
 * A certificate issued by the member `X` names `/crl/X` for its revocation list, `/ocsp/X` for its OCSP
 * responder and `/issuer/X` for its issuer's certificate, whichever of them [issue] is told to put into
 * it, and the server answers each of them. So [requests] tells which certificates' addresses were asked,
 * whether `X` is an authority or an ordinary certificate whose holder issued one with it.
 */
class LoopbackPki : AutoCloseable {

	/** What a certificate is for, and so which extensions [issue] gives it. */
	enum class Purpose {
		/** An authority: `cA` is true, and the key may sign certificates and revocation lists. */
		AUTHORITY,

		/** A person's or a seal's certificate, which may sign documents and is no authority. */
		SIGNER,

		/** A timestamp server's certificate. */
		TIMESTAMPS,

		/** The certificate of an OCSP responder that answers for the authority that issued it. */
		OCSP_RESPONSES,
	}

	/** What a certificate names an address for. */
	enum class Address { CRL, OCSP, ISSUER }

	/**
	 * A certificate with its key, and the [issuer] whose key signed it, `null` for a root.
	 *
	 * @property name The name in its subject and in the addresses of the certificates it issues.
	 */
	class Member(
		val name: String,
		val certificate: X509Certificate,
		val privateKey: PrivateKey,
		val issuer: Member?,
	) {
		/** The certificate as DSS holds it, a new token each time, so that no spec shares what DSS notes in it. */
		val token: CertificateToken get() = CertificateToken(certificate)

		/** This member and each issuer above it, up to the root. */
		val chain: List<Member> get() = generateSequence(this) { it.issuer }.toList()

		/** A PKCS#12 with the key and [chain], protected by [password]. */
		fun p12(password: String = PASSWORD): ByteArray = ByteArrayOutputStream().also { out ->
			KeyStore.getInstance("PKCS12").apply {
				load(null, null)
				setKeyEntry(name, privateKey, password.toCharArray(), chain.map { it.certificate }.toTypedArray())
			}.store(out, password.toCharArray())
		}.toByteArray()
	}

	init {
		if (Security.getProvider(BC) == null) Security.addProvider(BouncyCastleProvider())
	}

	private val members = ConcurrentHashMap<String, Member>()
	private val responders = ConcurrentHashMap<String, Member>()
	private val answers = ConcurrentHashMap<String, (HttpExchange) -> Unit>()
	private val serials = AtomicLong(System.currentTimeMillis())
	private val recorded = CopyOnWriteArrayList<String>()

	private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
		createContext("/") { exchange ->
			val path = exchange.requestURI.toString()
			val body = exchange.requestBody.readAllBytes()
			recorded += path
			try {
				answers[path]?.invoke(exchange) ?: answer(exchange, path, body)
			} catch (_: Exception) {
				runCatching { exchange.sendResponseHeaders(500, -1) }
			} finally {
				exchange.close()
			}
		}
		start()
	}

	/** The server every address of this infrastructure is on. */
	val url: String = "http://127.0.0.1:${server.address.port}"

	/** The path of every request the server got, in the order they came. */
	val requests: List<String> get() = recorded.toList()

	/** Forget the [requests] so far. */
	fun forgetRequests() = recorded.clear()

	/** Answer [path] with [answer] from now on instead of what the server would send. */
	fun answerWith(path: String, answer: (HttpExchange) -> Unit) {
		answers[path] = answer
	}

	/** Let [responder] sign the OCSP responses for the certificates [authority] issued, in its place. */
	fun delegateOcsp(authority: Member, responder: Member) {
		responders[authority.name] = responder
	}

	/** Issue a self-signed root authority named [name]. */
	fun root(name: String): Member = issue(name, null, Purpose.AUTHORITY)

	/**
	 * Issue a certificate for [name] with the key of [issuer], whether or not that is an authority, or a
	 * self-signed one without it.
	 *
	 * @param purpose What the certificate says it is for.
	 * @param addresses What it names an address for.
	 * @param statesAuthority Whether its basic constraints say it is an authority; `null` leaves them out.
	 * @param keyUsage Its key usage; `null` leaves it out.
	 * @param sameKeyAs A member whose key this certificate is for as well, instead of a new one.
	 */
	fun issue(
		name: String,
		issuer: Member?,
		purpose: Purpose = Purpose.SIGNER,
		addresses: Set<Address> = emptySet(),
		statesAuthority: Boolean? = purpose == Purpose.AUTHORITY,
		keyUsage: Int? = when (purpose) {
			Purpose.AUTHORITY -> KeyUsage.keyCertSign or KeyUsage.cRLSign
			Purpose.OCSP_RESPONSES -> KeyUsage.digitalSignature
			else -> KeyUsage.digitalSignature or KeyUsage.nonRepudiation
		},
		sameKeyAs: Member? = null,
	): Member {
		val keyPair = sameKeyAs?.let { KeyPair(it.certificate.publicKey, it.privateKey) }
			?: KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_KEY_SIZE) }.generateKeyPair()
		val now = Clock.System.now()
		val issuerName = issuer?.let { JcaX509CertificateHolder(it.certificate).subject } ?: X500Name("CN=$name")
		val builder = JcaX509v3CertificateBuilder(
			issuerName,
			BigInteger.valueOf(serials.incrementAndGet()),
			Date.from((now - 30.days).toJavaInstant()),
			Date.from((now + 365.days).toJavaInstant()),
			X500Name("CN=$name"),
			keyPair.public,
		)
		val keyIds = JcaX509ExtensionUtils()
		builder.addExtension(Extension.subjectKeyIdentifier, false, keyIds.createSubjectKeyIdentifier(keyPair.public))
		builder.addExtension(
			Extension.authorityKeyIdentifier,
			false,
			keyIds.createAuthorityKeyIdentifier(issuer?.certificate?.publicKey ?: keyPair.public),
		)
		statesAuthority?.let { builder.addExtension(Extension.basicConstraints, true, BasicConstraints(it)) }
		keyUsage?.let { builder.addExtension(Extension.keyUsage, true, KeyUsage(it)) }
		when (purpose) {
			Purpose.TIMESTAMPS -> KeyPurposeId.id_kp_timeStamping
			Purpose.OCSP_RESPONSES -> KeyPurposeId.id_kp_OCSPSigning
			else -> null
		}?.let { builder.addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(it)) }

		fun address(kind: String) = GeneralName(GeneralName.uniformResourceIdentifier, "$url/$kind/${issuer?.name}")
		val access = buildList {
			if (Address.OCSP in addresses) add(AccessDescription(AccessDescription.id_ad_ocsp, address("ocsp")))
			if (Address.ISSUER in addresses) add(AccessDescription(AccessDescription.id_ad_caIssuers, address("issuer")))
		}
		if (access.isNotEmpty()) {
			builder.addExtension(
				Extension.authorityInfoAccess, false, AuthorityInformationAccess(access.toTypedArray()),
			)
		}
		if (Address.CRL in addresses) {
			val point = DistributionPoint(DistributionPointName(GeneralNames(address("crl"))), null, null)
			builder.addExtension(Extension.cRLDistributionPoints, false, CRLDistPoint(arrayOf(point)))
		}

		val certificate = JcaX509CertificateConverter().setProvider(BC)
			.getCertificate(builder.build(contentSigner(issuer?.privateKey ?: keyPair.private)))
		return Member(name, certificate, keyPair.private, issuer).also { members[name] = it }
	}

	/** An OCSP response that calls the certificate [id] names good, signed by [responder]. */
	fun ocspResponse(id: CertificateID, responder: Member): BasicOCSPResp {
		val holder = JcaX509CertificateHolder(responder.certificate)
		val now = Date()
		return BasicOCSPRespBuilder(RespID(holder.subject))
			.addResponse(id, CertificateStatus.GOOD, now, Date(now.time + 1.days.inWholeMilliseconds))
			.build(contentSigner(responder.privateKey), arrayOf(holder), now)
	}

	/**
	 * A PDF of one page signed by [signer] with DSS itself, offline, so that OmniSign's own checks have no
	 * say in what it holds.
	 *
	 * @param included The members whose certificates the signature carries.
	 * @param timestamps The member that timestamps the signature, which is at B-B without one.
	 * @param level The level the signature is made at.
	 * @param verifier Gives DSS the revocation data that [level] needs, if any.
	 * @param document The PDF to sign, by default one without a signature.
	 * @param adjust Changes the parameters of the signature, for example to give it a look.
	 */
	fun signedPdf(
		signer: Member,
		included: List<Member> = signer.chain,
		timestamps: Member? = null,
		level: SignatureLevel =
			if (timestamps == null) SignatureLevel.PAdES_BASELINE_B else SignatureLevel.PAdES_BASELINE_T,
		verifier: CertificateVerifier = CommonCertificateVerifier(true),
		document: ByteArray = unsignedPdf(),
		adjust: PAdESSignatureParameters.() -> Unit = {},
	): ByteArray {
		val parameters = PAdESSignatureParameters().apply {
			signingCertificate = signer.token
			certificateChain = included.map { it.token }
			signatureLevel = level
			digestAlgorithm = DigestAlgorithm.SHA256
			adjust()
		}
		val service = PAdESService(verifier).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			timestamps?.let { tsa ->
				setTspSource(
					KeyEntityTSPSource(tsa.privateKey, tsa.certificate, tsa.chain.map { it.certificate })
						.apply { setTsaPolicy(TSA_POLICY) }
				)
			}
		}
		val toSign = InMemoryDocument(document)
		val signature = Signature.getInstance(SIGNATURE_ALGORITHM).run {
			initSign(signer.privateKey)
			update(service.getDataToSign(toSign, parameters).bytes)
			SignatureValue(SignatureAlgorithm.RSA_SHA256, sign())
		}
		return service.signDocument(toSign, parameters, signature).openStream().use { it.readBytes() }
	}

	override fun close() = server.stop(0)

	/** Send what the certificates name [path] for: the revocation list, OCSP response or certificate of a member. */
	private fun answer(exchange: HttpExchange, path: String, body: ByteArray) {
		val (kind, name) = path.removePrefix("/").split('/', limit = 2)
		val member = members.getValue(name)
		val bytes = when (kind) {
			"crl" -> revocationList(member)
			"ocsp" -> {
				val response = ocspResponse(OCSPReq(body).requestList.single().certID, responders[name] ?: member)
				OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, response).encoded
			}
			else -> member.certificate.encoded
		}
		exchange.sendResponseHeaders(200, bytes.size.toLong())
		exchange.responseBody.use { it.write(bytes) }
	}

	/** An empty revocation list [issuer] signed just now. */
	private fun revocationList(issuer: Member): ByteArray {
		val now = Date()
		return X509v2CRLBuilder(JcaX509CertificateHolder(issuer.certificate).subject, now)
			.setNextUpdate(Date(now.time + 1.days.inWholeMilliseconds))
			.build(contentSigner(issuer.privateKey))
			.encoded
	}

	/** Signs what BouncyCastle builds with [key]. */
	private fun contentSigner(key: PrivateKey) =
		JcaContentSignerBuilder(SIGNATURE_ALGORITHM).setProvider(BC).build(key)

	companion object {
		/** Protects the PKCS#12 files [Member.p12] makes. */
		const val PASSWORD = "test1234"

		private const val BC = "BC"
		private const val SIGNATURE_ALGORITHM = "SHA256withRSA"
		private const val RSA_KEY_SIZE = 2048
		private const val TSA_POLICY = "1.3.6.1.4.1.99999.1"

		/** A PDF of one empty page. */
		fun unsignedPdf(): ByteArray = ByteArrayOutputStream().also { out ->
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(out)
			}
		}.toByteArray()
	}
}

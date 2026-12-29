package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import cz.pizavo.omnisign.e2e.testKeyPair
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pades.timestamp.PAdESTimestampService
import eu.europa.esig.dss.pades.validation.PDFDocumentAnalyzer
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.executor.CompleteValidationContextExecutor
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.ExternalResourcesOCSPSource
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.ASN1GeneralizedTime
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.AttributeTable
import org.bouncycastle.asn1.cms.CMSAttributes
import org.bouncycastle.asn1.cms.Time
import org.bouncycastle.asn1.ess.ESSCertIDv2
import org.bouncycastle.asn1.ess.SigningCertificateV2
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.tsp.MessageImprint
import org.bouncycastle.asn1.tsp.TSTInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AccessDescription
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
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
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v1CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder
import org.bouncycastle.cert.ocsp.CertificateID
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.bouncycastle.cert.ocsp.OCSPRespBuilder
import org.bouncycastle.cert.ocsp.RespID
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator
import org.bouncycastle.cms.SignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a spec needs to validate real documents without leaving this machine: certificates of any kind, the
 * revocation lists and OCSP answers about them, documents signed and timestamped with them, and the report
 * on such a document.
 *
 * Every certificate names an address of a server on the loopback interface, where its issuer's revocation
 * list is published or an OCSP responder answers for it.
 *
 * @param newFolder Gives a new, empty folder for a trust store.
 */
class RevocationLab(private val newFolder: () -> File) : AutoCloseable {

	/** The password of every key store the lab makes. */
	val password = "test1234"

	/** What the server answers with at each path. */
	val published = ConcurrentHashMap<String, ByteArray>()

	/** The paths the server was asked for, in order, once for each request. */
	val requests = CopyOnWriteArrayList<String>()

	/** The usage of the key of a certificate authority. */
	val authorityUsage = KeyUsage.keyCertSign or KeyUsage.cRLSign

	/** The usage of the key of a person. */
	val personalUsage = KeyUsage.digitalSignature or KeyUsage.nonRepudiation or KeyUsage.cRLSign

	/** How many OCSP answers the verdicts of [validate] judged as the check had while DSS validated. */
	var comparedAnswers = 0
		private set

	/** How often DSS validated the document of the last [validate]. */
	var rounds = 0
		private set

	/** Builds the certificate verifiers of every validation in the lab. */
	val factory =
		DssServiceFactory(mockk(relaxed = true), aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = true))

	private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			requests += exchange.requestURI.path
			val answer = published[exchange.requestURI.path]
			exchange.sendResponseHeaders(if (answer == null) 404 else 200, answer?.size?.toLong() ?: -1)
			answer?.let { bytes -> exchange.responseBody.use { it.write(bytes) } }
			exchange.close()
		}
		start()
	}

	override fun close() {
		server.stop(0)
		factory.shutdownTrustedSources()
	}

	/** The time [days] days from now, or before now when negative. */
	fun day(days: Int) = Date(System.currentTimeMillis() + days * 86_400_000L)

	/** The address of [path] on the server. */
	fun url(path: String): String = "http://127.0.0.1:${server.address.port}$path"

	/** The path the revocation list of [issuer] is published at. */
	fun listPath(issuer: TestPki.Leaf): String = "/${issuer.certificate.serialNumber}"

	/**
	 * The revocation list of [issuer], [age] days old, that names the [revoked] certificates, each with the
	 * time it was revoked. The issuer promises the next one for [until], and signs with [algorithm].
	 */
	fun revocationList(
		issuer: TestPki.Leaf,
		age: Int = 0,
		vararg revoked: Pair<TestPki.Leaf, Date>,
		until: Date = day(30),
		algorithm: String = "SHA256withRSA",
	): ByteArray =
		TestPki(issuer.certificate, issuer.privateKey).buildCrl(
			day(-age),
			until,
			expiredCertsOnCRL = day(-365),
			revoked = revoked.associate { (certificate, date) -> certificate.certificate.serialNumber to date },
			signatureAlgorithm = algorithm,
		).encoded

	/** The address the revocation list of [issuer] is published at, once it is. */
	private fun listUrl(issuer: TestPki.Leaf): String {
		published.computeIfAbsent(listPath(issuer)) { revocationList(issuer) }
		return url(listPath(issuer))
	}

	/** A key pair that this spec has not used yet. */
	fun newKey(): KeyPair = testKeyPair()

	/** [certificate] with the key of [key] and the certificates of [issuer] above it. */
	private fun leaf(certificate: X509Certificate, key: KeyPair, issuer: TestPki.Leaf?): TestPki.Leaf {
		val issuers = issuer?.let {
			KeyStore.getInstance("PKCS12").apply { load(it.p12.inputStream(), password.toCharArray()) }
				.getCertificateChain("key").toList()
		}.orEmpty()
		val p12 = ByteArrayOutputStream()
		KeyStore.getInstance("PKCS12").apply {
			load(null, null)
			setKeyEntry("key", key.private, password.toCharArray(), (listOf(certificate) + issuers).toTypedArray())
		}.store(p12, password.toCharArray())
		return TestPki.Leaf(certificate, key.private, p12.toByteArray())
	}

	/**
	 * A certificate of version 3 for [name], issued by [issuer], or by itself without one, with the basic
	 * constraints [constraints] and the key usage [usage], each left out when `null`.
	 *
	 * Its revocation list is published, unless an OCSP responder at [ocspPath] answers for it, or beside that
	 * one with [listed]. A certificate for [ocspSigning] needs no revocation data of its own with [noCheck].
	 * With [issuerPath] it names that path as the one its issuer's certificate is published at. It is valid
	 * [from] one day [until] another.
	 *
	 * @param serialNumber Its number, by which signatures and timestamps name it together with its issuer.
	 */
	fun certificate(
		name: String,
		issuer: TestPki.Leaf? = null,
		constraints: BasicConstraints? = BasicConstraints(false),
		usage: Int? = personalUsage,
		timeStamping: Boolean = false,
		ocspSigning: Boolean = false,
		noCheck: Boolean = ocspSigning,
		ocspPath: String? = null,
		issuerPath: String? = null,
		listed: Boolean = ocspPath == null,
		from: Date = day(-300),
		until: Date = day(300),
		key: KeyPair = newKey(),
		serialNumber: BigInteger = BigInteger.valueOf(System.nanoTime()),
	): TestPki.Leaf {
		val subject = X500Name("CN=$name")
		val builder = JcaX509v3CertificateBuilder(
			issuer?.let { JcaX509CertificateHolder(it.certificate).subject } ?: subject,
			serialNumber,
			from,
			until,
			subject,
			key.public,
		)
		builder.addExtension(
			Extension.subjectKeyIdentifier,
			false,
			JcaX509ExtensionUtils().createSubjectKeyIdentifier(key.public),
		)
		constraints?.let { builder.addExtension(Extension.basicConstraints, true, it) }
		usage?.let { builder.addExtension(Extension.keyUsage, true, KeyUsage(it)) }
		listOfNotNull(
			KeyPurposeId.id_kp_timeStamping.takeIf { timeStamping },
			KeyPurposeId.id_kp_OCSPSigning.takeIf { ocspSigning },
		).forEach { builder.addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(it)) }
		if (noCheck) builder.addExtension(OCSPObjectIdentifiers.id_pkix_ocsp_nocheck, false, DERNull.INSTANCE)
		val accesses = listOf(AccessDescription.id_ad_ocsp to ocspPath, AccessDescription.id_ad_caIssuers to issuerPath)
			.mapNotNull { (method, path) ->
				path?.let { AccessDescription(method, GeneralName(GeneralName.uniformResourceIdentifier, url(it))) }
			}
		if (accesses.isNotEmpty()) {
			val access = AuthorityInformationAccess(accesses.toTypedArray())
			builder.addExtension(Extension.authorityInfoAccess, false, access)
		}
		issuer?.takeIf { listed }?.let {
			val address = GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, listUrl(it)))
			val point = DistributionPoint(DistributionPointName(address), null, null)
			builder.addExtension(Extension.cRLDistributionPoints, false, CRLDistPoint(arrayOf(point)))
		}
		val signer = JcaContentSignerBuilder("SHA256withRSA").build(issuer?.privateKey ?: key.private)
		return leaf(JcaX509CertificateConverter().getCertificate(builder.build(signer)), key, issuer)
	}

	/** [owner] with a key store that holds none of the certificates above its own. */
	fun withoutIssuers(owner: TestPki.Leaf): TestPki.Leaf = leaf(owner.certificate, keyOf(owner), null)

	/** [owner] with a key store that holds [issuer] and what is above it in place of its own issuers. */
	fun under(issuer: TestPki.Leaf, owner: TestPki.Leaf): TestPki.Leaf =
		leaf(owner.certificate, keyOf(owner), issuer)

	/** The key pair of [owner]. */
	fun keyOf(owner: TestPki.Leaf): KeyPair = KeyPair(owner.certificate.publicKey, owner.privateKey)

	/**
	 * A certificate authority called [name], issued by [issuer], or by itself without one, with the key [key]
	 * and a certificate that is valid [from] a day on.
	 */
	fun authority(
		name: String,
		issuer: TestPki.Leaf? = null,
		key: KeyPair = newKey(),
		from: Date = day(-300),
	): TestPki.Leaf = certificate(name, issuer, BasicConstraints(true), authorityUsage, from = from, key = key)

	/**
	 * A certificate of version 1 for [name], issued by [issuer], or by itself without one. It knows no
	 * extensions, so it does not say whether its holder is a certificate authority.
	 */
	fun versionOne(name: String, issuer: TestPki.Leaf? = null): TestPki.Leaf {
		val key = newKey()
		val subject = X500Name("CN=$name")
		val issuedBy = issuer?.let { JcaX509CertificateHolder(it.certificate).subject } ?: subject
		val serialNumber = BigInteger.valueOf(System.nanoTime())
		val holder = JcaX509v1CertificateBuilder(issuedBy, serialNumber, day(-300), day(300), subject, key.public)
			.build(JcaContentSignerBuilder("SHA256withRSA").build(issuer?.privateKey ?: key.private))
		return leaf(JcaX509CertificateConverter().getCertificate(holder), key, issuer)
	}

	/**
	 * Certificates for the names and the keys of the [copied] authorities that [issuer] issued, though it
	 * stands above none of them: anyone can issue such certificates. DSS may take one that is valid already
	 * for the genuine one, and never one that is valid only [from] a later day.
	 */
	fun copiesBy(
		issuer: TestPki.Leaf,
		vararg copied: TestPki.Leaf,
		from: Date = day(-300),
	): List<TestPki.Leaf> = copied.map {
		authority(it.certificate.subjectX500Principal.name.removePrefix("CN="), issuer, keyOf(it), from)
	}

	/**
	 * What [responder] answers when asked about [subject], which [issuer] issued: that its certificate is good,
	 * or what [status] says. The answer comes with the certificates of the responder and of [alongside], or
	 * with none when it is [bare], and says that it was made on the day [made], about what was known at [asOf].
	 */
	fun ocspResponse(
		subject: TestPki.Leaf,
		issuer: TestPki.Leaf,
		responder: TestPki.Leaf,
		status: CertificateStatus? = CertificateStatus.GOOD,
		alongside: List<TestPki.Leaf> = emptyList(),
		bare: Boolean = false,
		made: Date = day(0),
		asOf: Date = day(0),
	): ByteArray {
		val digest = JcaDigestCalculatorProviderBuilder().build().get(CertificateID.HASH_SHA1)
		val id = CertificateID(digest, JcaX509CertificateHolder(issuer.certificate), subject.certificate.serialNumber)
		val certificates = (listOf(responder) + alongside).map { JcaX509CertificateHolder(it.certificate) }
		val contentSigner = JcaContentSignerBuilder("SHA256withRSA").build(responder.privateKey)
		val response = BasicOCSPRespBuilder(RespID(certificates.first().subject))
			.addResponse(id, status, asOf, day(30))
			.build(contentSigner, certificates.takeUnless { bare }?.toTypedArray(), made)
		return OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, response).encoded
	}

	/** An unsigned document of one page. */
	fun blankPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/**
	 * [document] signed by [signer] [age] days ago, with a timestamp by [tsa] of that time when given, and with
	 * whatever else [shape] asks of the signature, such as a place on a page or a certification.
	 */
	fun signed(
		signer: TestPki.Leaf,
		tsa: TestPki.Leaf? = null,
		age: Int = 0,
		document: ByteArray = blankPdf(),
		shape: PAdESSignatureParameters.() -> Unit = {},
	): ByteArray {
		val level = if (tsa == null) SignatureLevel.PAdES_BASELINE_B else SignatureLevel.PAdES_BASELINE_T
		val server = tsa?.let { LocalTestTsa.start(it.p12, password, genTime = { day(-age) }) }
		return server.use {
			Pkcs12SignatureToken(signer.p12, KeyStore.PasswordProtection(password.toCharArray())).use { token ->
				val key = token.keys.single()
				val parameters = PAdESSignatureParameters().apply {
					signatureLevel = level
					digestAlgorithm = DigestAlgorithm.SHA256
					signingCertificate = key.certificate
					certificateChain = key.certificateChain.toList()
					bLevel().signingDate = day(-age)
					shape()
				}
				val service = PAdESService(lenientVerifier()).apply {
					setPdfObjFactory(PdfBoxNativeObjectFactory())
					server?.let { setTspSource(OnlineTSPSource(it.url).apply { setDataLoader(TimestampDataLoader()) }) }
				}
				val unsigned = InMemoryDocument(document)
				val value = token.sign(service.getDataToSign(unsigned, parameters), parameters.digestAlgorithm, key)
				service.signDocument(unsigned, parameters, value).openStream().use { it.readBytes() }
			}
		}
	}

	/**
	 * A blank document [signed] like that, whose signature signs a timestamp by [early] of the day before with the
	 * document, as proof that this is older than the signature.
	 */
	fun signedAfterTimestamp(
		signer: TestPki.Leaf,
		early: TestPki.Leaf,
		tsa: TestPki.Leaf? = null,
		age: Int = 0,
	): ByteArray {
		val document = blankPdf()
		val service = PAdESService(lenientVerifier()).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			setTspSource(timestampsBy(early, day(-age - 1)))
		}
		return signed(signer, tsa, age, document) {
			contentTimestampParameters.digestAlgorithm = digestAlgorithm
			contentTimestamps = listOf(service.getContentTimestamp(InMemoryDocument(document), this))
		}
	}

	/** A verifier with which DSS changes a document whatever it finds out about its certificates and its level. */
	private fun lenientVerifier() = CommonCertificateVerifier(true).apply {
		alertOnMissingRevocationData = null
		alertOnInvalidTimestamp = null
		alertOnRevokedCertificate = null
		alertOnExpiredCertificate = null
		alertOnUncoveredPOE = null
		alertOnNoRevocationAfterBestSignatureTime = null
		augmentationAlertOnHigherSignatureLevel = null
	}

	/** Takes every answer for good and none for fresh, so that DSS embeds whatever a source gives it. */
	private class Credulous : RevocationDataVerifier() {
		override fun isAcceptable(
			revocationToken: RevocationToken<*>,
			issuerCertificateToken: CertificateToken?,
			certificateChain: List<CertificateToken>,
			controlTime: Date,
		) = true

		override fun isRevocationDataFresh(
			revocationToken: RevocationToken<*>,
			validationTime: Date,
			context: Context,
		) = false
	}

	/**
	 * [document], which has a signature timestamp, extended to B-LT with the [lists] and the [ocspResponses]
	 * as they are, forged ones too, the only revocation data in it.
	 */
	fun withRevocationData(
		document: ByteArray,
		lists: List<ByteArray> = emptyList(),
		ocspResponses: List<ByteArray> = emptyList(),
	): ByteArray {
		val crls = ExternalResourcesCRLSource(*lists.map { InMemoryDocument(it) }.toTypedArray())
		val answers = ExternalResourcesOCSPSource(*ocspResponses.map { InMemoryDocument(it) }.toTypedArray())
		return listOf(
			lenientVerifier().apply { crlSource = crls },
			lenientVerifier().apply { ocspSource = answers }.takeIf { ocspResponses.isNotEmpty() },
		).filterNotNull().fold(document) { extended, verifier ->
			verifier.isCheckRevocationForUntrustedChains = true
			verifier.revocationDataVerifier = Credulous()
			val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT }
			val service = PAdESService(verifier).apply {
				setPdfObjFactory(PdfBoxNativeObjectFactory())
				setTspSource(mockk<TSPSource>())
			}
			service.extendDocument(InMemoryDocument(extended), parameters).openStream().use { it.readBytes() }
		}
	}

	/**
	 * [document] with those of the revocation [lists] in it that are about its certificates. PDF viewers add them so
	 * also to a signature without a timestamp, for which DSS adds none ([withRevocationData]).
	 */
	fun withViewerData(document: ByteArray, vararg lists: ByteArray): ByteArray {
		val analyzer = PDFDocumentAnalyzer(InMemoryDocument(document)).apply {
			setCertificateVerifier(
				lenientVerifier().apply {
					crlSource = ExternalResourcesCRLSource(*lists.map { InMemoryDocument(it) }.toTypedArray())
					isCheckRevocationForUntrustedChains = true
					revocationDataVerifier = Credulous()
				},
			)
			setValidationContextExecutor(CompleteValidationContextExecutor.INSTANCE)
			setPdfObjFactory(PdfBoxNativeObjectFactory())
		}
		val data = analyzer.getValidationData(analyzer.signatures, analyzer.detachedTimestamps)
		return PdfBoxNativeObjectFactory().newPAdESSignatureService()
			.addDssDictionary(InMemoryDocument(document), data, null, false).openStream().use { it.readBytes() }
	}

	/**
	 * [document] with a document timestamp by [tsa] that says it was made [age] days ago.
	 *
	 * @param alone Whether it is added alone. Otherwise DSS first writes into the document, for each of its signatures,
	 *   all that is known about the certificates in it.
	 */
	fun stamped(document: ByteArray, tsa: TestPki.Leaf, age: Int = 10, alone: Boolean = false): ByteArray =
		LocalTestTsa.start(tsa.p12, password, genTime = { day(-age) }).use { server ->
			val source = OnlineTSPSource(server.url).apply { setDataLoader(TimestampDataLoader()) }
			timestamped(document, source, alone)
		}

	/**
	 * [document] with a document timestamp that says it was made at [made], signed with the key of [owner],
	 * whatever its certificate is for. The maker of a document can write such a timestamp, while [stamped] asks a
	 * timestamp authority, which works with no other certificate than one for timestamps.
	 */
	fun stampedByAnyone(document: ByteArray, owner: TestPki.Leaf, made: Date): ByteArray =
		timestamped(document, timestampsBy(owner, made))

	/** Gives the timestamps of [stampedByAnyone], signed at [signedAt], for whatever digest it is asked. */
	fun timestampsBy(owner: TestPki.Leaf, made: Date, signedAt: Date = made): TSPSource =
		TSPSource { algorithm, digest ->
			val imprint = MessageImprint(AlgorithmIdentifier(ASN1ObjectIdentifier(algorithm.oid)), digest)
			TimestampBinary(tokenOf(owner, imprint, made, signedAt))
		}

	/**
	 * The timestamp token over [imprint] that says it was made at [made], signed with the key of [owner] at [signedAt].
	 * That is best the same time, since a token that was signed after the certificate of [owner] expired counts as
	 * broken.
	 */
	private fun tokenOf(owner: TestPki.Leaf, imprint: MessageImprint, made: Date, signedAt: Date): ByteArray {
		val info = TSTInfo(
			ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"), imprint, ASN1Integer(System.nanoTime()),
			ASN1GeneralizedTime(made), null, null, null, null, null,
		)
		val hash = MessageDigest.getInstance("SHA-256").digest(owner.certificate.encoded)
		val named = DERSet(SigningCertificateV2(ESSCertIDv2(hash)))
		val attributes = AttributeTable(Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, named))
			.add(CMSAttributes.signingTime, Time(signedAt))
		val chain = KeyStore.getInstance("PKCS12").apply { load(owner.p12.inputStream(), password.toCharArray()) }
			.getCertificateChain("key").map { it as X509Certificate }
		return CMSSignedDataGenerator().apply {
			addSignerInfoGenerator(
				SignerInfoGeneratorBuilder(JcaDigestCalculatorProviderBuilder().build())
					.setSignedAttributeGenerator(DefaultSignedAttributeTableGenerator(attributes))
					.build(
						JcaContentSignerBuilder("SHA256withRSA").build(owner.privateKey),
						JcaX509CertificateHolder(owner.certificate),
					)
			)
			addCertificates(JcaCertStore(chain))
		}.generate(CMSProcessableByteArray(PKCSObjectIdentifiers.id_ct_TSTInfo, info.encoded), true).encoded
	}

	/** [document] with a document timestamp that [source] gives, added [alone] or not, as [stamped] tells. */
	fun timestamped(document: ByteArray, source: TSPSource, alone: Boolean = false): ByteArray {
		val unstamped = InMemoryDocument(document)
		val parameters = PAdESTimestampParameters()
		val stamped = if (alone) {
			PAdESTimestampService(source, PdfBoxNativeObjectFactory().newArchiveTimestampService())
				.timestampDocument(unstamped, parameters)
		} else {
			PAdESService(lenientVerifier()).apply {
				setPdfObjFactory(PdfBoxNativeObjectFactory())
				setTspSource(source)
			}.timestamp(unstamped, parameters)
		}
		return stamped.openStream().use { it.readBytes() }
	}

	/** A trust store that holds [trusted], each as the given type. */
	private suspend fun storeOf(trusted: Array<out Pair<TestPki.Leaf, TrustedCertificateType>>): FileTrustStore {
		val store = FileTrustStore(newFolder().toPath())
		trusted.forEach { (leaf, type) -> store.add(TrustScope.Global, leaf.certificate.encoded, type).shouldBeRight() }
		return store
	}

	/** What extends and renews documents when the trust store holds [trusted], each as the given type. */
	suspend fun archiving(
		vararg trusted: Pair<TestPki.Leaf, TrustedCertificateType>,
		services: DssServiceFactory = factory,
		cache: RenewalCheckCache = mockk(relaxed = true) { every { this@mockk.get(any()) } returns null },
		config: ConfigRepository = mockk { coEvery { getCurrentConfig() } returns AppConfig() },
	): DssArchivingRepository {
		return DssArchivingRepository(
			config,
			services,
			DssWarningSanitizer(),
			TspErrorDetector(),
			RevocationErrorDetector(),
			DocumentInputErrorDetector(),
			storeOf(trusted),
			cache,
			SignatureSpaceErrorDetector(),
			DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		)
	}

	/**
	 * What DSS's own validator makes of the signatures in [pdf] at [time], by the names of their signers: the verdict
	 * and the level. It trusts [trusted], and has nothing to go by but the document and the revocation [lists] that
	 * are published at that time.
	 */
	fun verdictsAt(
		time: Date,
		pdf: ByteArray,
		trusted: List<TestPki.Leaf>,
		lists: List<ByteArray> = emptyList(),
	): Map<String, Pair<Indication, String>> {
		val anchors = CommonTrustedCertificateSource()
		trusted.forEach { anchors.addCertificate(CertificateToken(it.certificate)) }
		val report = PDFDocumentValidator(InMemoryDocument(pdf)).apply {
			val verifier = CommonCertificateVerifier(true).apply { setTrustedCertSources(anchors) }
			if (lists.isNotEmpty()) {
				verifier.crlSource = ExternalResourcesCRLSource(*lists.map { InMemoryDocument(it) }.toTypedArray())
			}
			setCertificateVerifier(verifier)
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			setValidationTime(time)
		}.validateDocument().simpleReport
		return report.signatureIdList
			.associate { report.getSignedBy(it) to (report.getIndication(it) to report.getSignatureFormat(it).name) }
	}

	/**
	 * The report on [pdf] when the trust store holds [trusted], each as the given type. It downloads revocation data
	 * only when it is [online].
	 *
	 * It fails where an OCSP answer counted while DSS looked for revocation data and not in the verdict, or
	 * the other way round (see [ResponderDecisions]).
	 */
	suspend fun validate(
		pdf: ByteArray,
		vararg trusted: Pair<TestPki.Leaf, TrustedCertificateType>,
		services: DssServiceFactory = factory,
		policy: String? = null,
		online: Boolean = true,
	): ValidationReport {
		val wanted = ValidationConfig(useEuLotl = false, checkRevocation = online)
		val config = ResolvedConfig.resolve(GlobalConfig(validation = wanted), null, null)
		val decisions = ResponderDecisions(trusted.map { (leaf, type) -> CertificateToken(leaf.certificate) to type })
		val listening = spyk(factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				services.buildValidationCertificateVerifier(firstArg(), secondArg(), thirdArg())
					.also { decisions.listenTo(it.verifier) }
			}
		}
		val repository =
			DssValidationRepository(listening, storeOf(trusted), DssWarningSanitizer(), DocumentInputErrorDetector())
		val parameters = ValidationParameters(
			inputBytes = pdf,
			inputName = "document.pdf",
			customPolicyPath = policy,
			resolvedConfig = config.shouldBeRight(),
		)
		return decisions.compareDuring { repository.validateDocument(parameters) }.shouldBeRight()
			.also {
				comparedAnswers += decisions.compared
				rounds = decisions.rounds
			}
	}
}

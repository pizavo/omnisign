package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.ExternalResourcesOCSPSource
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AccessDescription
import org.bouncycastle.asn1.x509.AuthorityInformationAccess
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLDistPoint
import org.bouncycastle.asn1.x509.CRLReason
import org.bouncycastle.asn1.x509.DistributionPoint
import org.bouncycastle.asn1.x509.DistributionPointName
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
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
import org.bouncycastle.cert.ocsp.RevokedStatus
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a certificate in the trust store vouches for what it issued only when it is a certificate
 * authority. The certificate of a person makes that person's own signatures and timestamps trusted, and no
 * others: [DssValidationRepository] gives a signature by a certificate the person issued the verdict it
 * gives when nobody trusts the person.
 *
 * Every document is a real one, and every certificate in it names a revocation list its issuer signed, so
 * that nothing but the missing trust can stand against a signature.
 */
class TrustedNonAuthorityTest : FunSpec({

	val password = "test1234"

	/** The time [days] days from now, or before now when negative. */
	fun day(days: Int) = Date(System.currentTimeMillis() + days * 86_400_000L)

	val published = ConcurrentHashMap<String, ByteArray>()
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			val crl = published[exchange.requestURI.path]
			exchange.sendResponseHeaders(if (crl == null) 404 else 200, crl?.size?.toLong() ?: -1)
			crl?.let { bytes -> exchange.responseBody.use { it.write(bytes) } }
			exchange.close()
		}
		start()
	}
	afterSpec { server.stop(0) }

	/** The address the revocation list of [issuer] is published at, once it is. */
	fun crlOf(issuer: TestPki.Leaf): String {
		val path = "/${issuer.certificate.serialNumber}"
		published.computeIfAbsent(path) {
			TestPki(issuer.certificate, issuer.privateKey)
				.buildCrl(day(0), day(30), expiredCertsOnCRL = day(-365)).encoded
		}
		return "http://127.0.0.1:${server.address.port}$path"
	}

	val authorityUsage = KeyUsage.keyCertSign or KeyUsage.cRLSign
	val personalUsage = KeyUsage.digitalSignature or KeyUsage.nonRepudiation or KeyUsage.cRLSign

	/** A new key pair. */
	fun newKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()

	/** [certificate] with the key of [key] and the certificates of [issuer] above it. */
	fun leaf(certificate: X509Certificate, key: KeyPair, issuer: TestPki.Leaf?): TestPki.Leaf {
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
	 * Its revocation list is published, unless an OCSP responder at [ocspUrl] answers for it. A certificate
	 * for [ocspSigning] needs no revocation data of its own.
	 */
	fun certificate(
		name: String,
		issuer: TestPki.Leaf? = null,
		constraints: BasicConstraints? = BasicConstraints(false),
		usage: Int? = personalUsage,
		timeStamping: Boolean = false,
		ocspSigning: Boolean = false,
		ocspUrl: String? = null,
		until: Date = day(300),
		key: KeyPair = newKey(),
	): TestPki.Leaf {
		val subject = X500Name("CN=$name")
		val builder = JcaX509v3CertificateBuilder(
			issuer?.let { JcaX509CertificateHolder(it.certificate).subject } ?: subject,
			BigInteger.valueOf(System.nanoTime()),
			day(-300),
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
		if (ocspSigning) builder.addExtension(OCSPObjectIdentifiers.id_pkix_ocsp_nocheck, false, DERNull.INSTANCE)
		ocspUrl?.let {
			val responder = GeneralName(GeneralName.uniformResourceIdentifier, it)
			val access = AuthorityInformationAccess(AccessDescription.id_ad_ocsp, responder)
			builder.addExtension(Extension.authorityInfoAccess, false, access)
		}
		issuer?.takeIf { ocspUrl == null }?.let {
			val address = GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, crlOf(it)))
			val point = DistributionPoint(DistributionPointName(address), null, null)
			builder.addExtension(Extension.cRLDistributionPoints, false, CRLDistPoint(arrayOf(point)))
		}
		val signer = JcaContentSignerBuilder("SHA256withRSA").build(issuer?.privateKey ?: key.private)
		return leaf(JcaX509CertificateConverter().getCertificate(builder.build(signer)), key, issuer)
	}

	/** [owner] with a key store that holds none of the certificates above its own. */
	fun withoutIssuers(owner: TestPki.Leaf): TestPki.Leaf =
		leaf(owner.certificate, KeyPair(owner.certificate.publicKey, owner.privateKey), null)

	/** A certificate authority called [name], issued by [issuer], or by itself without one. */
	fun authority(name: String, issuer: TestPki.Leaf? = null): TestPki.Leaf =
		certificate(name, issuer, BasicConstraints(true), authorityUsage)

	/** A certificate authority called [name] whose certificate is of version 1, which knows no extensions. */
	fun versionOneAuthority(name: String): TestPki.Leaf {
		val key = newKey()
		val subject = X500Name("CN=$name")
		val serialNumber = BigInteger.valueOf(System.nanoTime())
		val holder = JcaX509v1CertificateBuilder(subject, serialNumber, day(-300), day(300), subject, key.public)
			.build(JcaContentSignerBuilder("SHA256withRSA").build(key.private))
		return leaf(JcaX509CertificateConverter().getCertificate(holder), key, null)
	}

	/**
	 * What [responder] answers when asked about [subject], which [issuer] issued: that its certificate is good,
	 * or what [status] says. The answer comes with the certificates of the responder and of [alongside].
	 */
	fun ocspResponse(
		subject: TestPki.Leaf,
		issuer: TestPki.Leaf,
		responder: TestPki.Leaf,
		status: CertificateStatus? = CertificateStatus.GOOD,
		alongside: List<TestPki.Leaf> = emptyList(),
	): ByteArray {
		val digest = JcaDigestCalculatorProviderBuilder().build().get(CertificateID.HASH_SHA1)
		val id = CertificateID(digest, JcaX509CertificateHolder(issuer.certificate), subject.certificate.serialNumber)
		val certificates = (listOf(responder) + alongside).map { JcaX509CertificateHolder(it.certificate) }
		val contentSigner = JcaContentSignerBuilder("SHA256withRSA").build(responder.privateKey)
		val response = BasicOCSPRespBuilder(RespID(certificates.first().subject))
			.addResponse(id, status, day(0), day(30))
			.build(contentSigner, certificates.toTypedArray(), day(0))
		return OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, response).encoded
	}

	/** An unsigned document of one page. */
	fun blankPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/** [document] signed by [signer] [age] days ago, with a timestamp by [tsa] of that time when given. */
	fun signed(
		signer: TestPki.Leaf,
		tsa: TestPki.Leaf? = null,
		age: Int = 0,
		document: ByteArray = blankPdf(),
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
				}
				val verifier = CommonCertificateVerifier(true).apply {
					alertOnInvalidTimestamp = null
					alertOnExpiredCertificate = null
				}
				val service = PAdESService(verifier).apply {
					setPdfObjFactory(PdfBoxNativeObjectFactory())
					server?.let { setTspSource(OnlineTSPSource(it.url).apply { setDataLoader(TimestampDataLoader()) }) }
				}
				val unsigned = InMemoryDocument(document)
				val value = token.sign(service.getDataToSign(unsigned, parameters), parameters.digestAlgorithm, key)
				service.signDocument(unsigned, parameters, value).openStream().use { it.readBytes() }
			}
		}
	}

	/** A verifier with which DSS changes a document whatever it finds out about its certificates. */
	fun lenientVerifier() = CommonCertificateVerifier(true).apply {
		alertOnMissingRevocationData = null
		alertOnInvalidTimestamp = null
		alertOnRevokedCertificate = null
		alertOnExpiredCertificate = null
		alertOnUncoveredPOE = null
		alertOnNoRevocationAfterBestSignatureTime = null
	}

	/**
	 * [document], which has a signature timestamp, extended to B-LT with [revocationList] and the answer of an
	 * OCSP responder, [ocspResponse], when given, the only revocation data in it.
	 */
	fun withRevocationData(document: ByteArray, revocationList: ByteArray, ocspResponse: ByteArray? = null): ByteArray {
		val verifier = lenientVerifier().apply {
			crlSource = ExternalResourcesCRLSource(InMemoryDocument(revocationList))
			ocspResponse?.let { ocspSource = ExternalResourcesOCSPSource(InMemoryDocument(it)) }
			isCheckRevocationForUntrustedChains = true
		}
		val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT }
		val service = PAdESService(verifier).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			setTspSource(mockk<TSPSource>())
		}
		return service.extendDocument(InMemoryDocument(document), parameters).openStream().use { it.readBytes() }
	}

	/** [document] with a document timestamp by [tsa] that says it was made ten days ago. */
	fun stamped(document: ByteArray, tsa: TestPki.Leaf): ByteArray =
		LocalTestTsa.start(tsa.p12, password, genTime = { day(-10) }).use { server ->
			val service = PAdESService(lenientVerifier()).apply {
				setPdfObjFactory(PdfBoxNativeObjectFactory())
				setTspSource(OnlineTSPSource(server.url).apply { setDataLoader(TimestampDataLoader()) })
			}
			service.timestamp(InMemoryDocument(document), PAdESTimestampParameters())
				.openStream().use { it.readBytes() }
		}

	val factory = DssServiceFactory(mockk(relaxed = true))
	afterSpec { factory.shutdownTrustedSources() }

	/** The report on [pdf] when the trust store holds [trusted], each as the given type. */
	suspend fun validate(
		pdf: ByteArray,
		vararg trusted: Pair<TestPki.Leaf, TrustedCertificateType>,
		services: DssServiceFactory = factory,
	): ValidationReport {
		val store = FileTrustStore(tempdir().toPath())
		trusted.forEach { (leaf, type) -> store.add(TrustScope.Global, leaf.certificate.encoded, type).shouldBeRight() }
		val config = ResolvedConfig.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null)
		return DssValidationRepository(services, store, DssWarningSanitizer(), DocumentInputErrorDetector())
			.validateDocument(
				ValidationParameters(
					inputBytes = pdf,
					inputName = "document.pdf",
					resolvedConfig = config.shouldBeRight(),
				),
			).shouldBeRight()
	}

	/** What the report says of a signature: its indication and why. */
	fun SignatureValidationResult.verdict(): Pair<ValidationIndication, String?> = indication to subIndication

	val any = TrustedCertificateType.ANY
	val ca = TrustedCertificateType.CA
	val tsa = TrustedCertificateType.TSA
	val noAuthority = LocalizableText.of(MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY)
	val realCa = authority("Real CA")

	mapOf(
		"a self-signed certificate" to certificate("Self-signed person"),
		"a self-signed certificate without basic constraints" to certificate("Bare person", constraints = null),
		"a certificate an authority issued" to certificate("Issued person", realCa),
		"an authority's certificate that may not sign certificates" to
			certificate("Limited", constraints = BasicConstraints(true), usage = personalUsage),
	).forEach { (kind, person) ->
		test("$kind makes the signatures by it valid, and none by a certificate below it") {
			val own = signed(person)
			val issued = signed(certificate("Issued", person))
			val throughAuthority = signed(certificate("Nested", authority("Forged CA", person)))

			mapOf(any to ValidationResult.VALID, ca to ValidationResult.VALID, tsa to ValidationResult.INDETERMINATE)
				.forEach { (type, ownResult) ->
					validate(own, person to type).overallResult shouldBe ownResult
					listOf(issued, throughAuthority).forEach { pdf ->
						val report = validate(pdf, person to type)

						report.overallResult shouldBe ValidationResult.INDETERMINATE
						report.signatures.single().verdict() shouldBe validate(pdf).signatures.single().verdict()
						report.signatures.single().errors.first() shouldBe noAuthority
					}
				}
		}
	}

	test("an authority vouches for what it issued, also one whose certificate has no key usage or no extensions") {
		listOf(
			realCa,
			certificate("CA without key usage", constraints = BasicConstraints(true), usage = null),
			versionOneAuthority("CA of version 1"),
		).forEach { authority ->
			validate(signed(certificate("Issued", authority)), authority to ca).overallResult shouldBe
				ValidationResult.VALID
		}
	}

	test("a certificate that shares the key and the name of a trusted one cannot make it an authority") {
		val key = newKey()
		val person = certificate("Person", key = key)
		val forged = certificate("Person", constraints = BasicConstraints(true), usage = authorityUsage, key = key)
		val pdf = signed(certificate("Issued", forged))

		val report = validate(pdf, person to any)

		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.single().errors.first() shouldBe noAuthority
	}

	test("a certificate that shares the key and the name of a trusted authority has the authority's type") {
		val key = newKey()
		val trusted = certificate("CA", constraints = BasicConstraints(true), usage = authorityUsage, key = key)
		val renewed = certificate("CA", constraints = BasicConstraints(true), usage = authorityUsage, key = key)
		val pdf = signed(certificate("Issued", renewed))

		validate(pdf, trusted to ca).overallResult shouldBe ValidationResult.VALID
		validate(pdf, trusted to tsa).run {
			overallResult shouldBe ValidationResult.INDETERMINATE
			signatures.single().policyUntrusted shouldBe true
		}
	}

	test("each signature of a document is judged by its own certificate") {
		val person = certificate("Person")
		val pdf = signed(certificate("Issued", person), document = signed(person))

		val report = validate(pdf, person to any)

		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.associate { it.signedBy to it.indication } shouldBe mapOf(
			"Person" to ValidationIndication.TOTAL_PASSED,
			"Issued" to ValidationIndication.INDETERMINATE,
		)
	}

	test("a trusted list decides for itself which certificates vouch for others") {
		val person = certificate("Person")
		val listed = object : CommonTrustedCertificateSource() {
			override fun getCertificateSourceType(): CertificateSourceType = CertificateSourceType.TRUSTED_LIST
		}.apply { addCertificate(DSSUtils.loadCertificate(person.certificate.encoded)) }
		val withList = spyk(factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				callOriginal().also { it.verifier.addTrustedCertSources(listed) }
			}
		}

		validate(signed(certificate("Issued", person)), person to any, services = withList).overallResult shouldBe
			ValidationResult.VALID
	}

	test("a trusted timestamp certificate proves with its own timestamps, not with those by one it issued") {
		val signer = certificate("Signer", realCa, until = day(-1))
		val stamper = certificate("Stamper", timeStamping = true)
		val issuedStamper = certificate("Issued stamper", stamper, timeStamping = true)
		val nestedStamper = certificate("Nested stamper", authority("Forged CA", stamper), timeStamping = true)
		val own = signed(signer, stamper, age = 10)
		val issued = signed(signer, issuedStamper, age = 10)
		val nested = signed(signer, nestedStamper, age = 10)

		mapOf(any to ValidationResult.VALID, tsa to ValidationResult.VALID, ca to ValidationResult.INDETERMINATE)
			.forEach { (type, ownResult) ->
				validate(own, realCa to ca, stamper to type).overallResult shouldBe ownResult
				listOf(issued, nested).forEach { pdf ->
					val unknown = validate(pdf, realCa to ca).signatures.single()
					val signature = validate(pdf, realCa to ca, stamper to type).signatures.single()

					signature.verdict() shouldBe unknown.verdict()
					signature.errors.first() shouldBe
						LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)
					signature.timestamps.single().indication shouldBe unknown.timestamps.single().indication
					signature.timestamps.single().errors.first() shouldBe noAuthority
				}
			}
		validate(own, realCa to ca, issuedStamper to tsa).overallResult shouldBe ValidationResult.INDETERMINATE
		validate(issued, realCa to ca, issuedStamper to tsa).overallResult shouldBe ValidationResult.VALID
	}

	test("a timestamp by a certificate a person issued does not hide that the signer was revoked since") {
		val issuer = authority("Revoking CA")
		val signer = certificate("Signer", issuer)
		val stamper = certificate("Stamper")
		val stamped = signed(signer, certificate("Issued stamper", stamper, timeStamping = true), age = 10)
		val revocationLists = TestPki(issuer.certificate, issuer.privateKey)
		val pdf = withRevocationData(stamped, revocationLists.buildCrl(day(-9), day(30)).encoded)
		val revoked = mapOf(signer.certificate.serialNumber to day(-1))
		published["/${issuer.certificate.serialNumber}"] =
			revocationLists.buildCrl(day(0), day(30), revoked = revoked, reason = CRLReason.keyCompromise).encoded

		val unknown = validate(pdf, issuer to ca).signatures.single()
		val signature = validate(pdf, issuer to ca, stamper to any).signatures.single()

		unknown.indication shouldBe ValidationIndication.INDETERMINATE
		unknown.revocations.map { it.embedded }.toSet() shouldBe setOf(true, false)
		signature.verdict() shouldBe unknown.verdict()
		signature.revocations shouldBe unknown.revocations
	}

	val lateIssuer = authority("Late CA")
	val lateSigner = certificate("Late signer", lateIssuer, ocspUrl = "http://127.0.0.1:${server.address.port}/late")
	val latePerson = certificate("Late person")
	val lateStamper = certificate("Late stamper", latePerson, timeStamping = true)
	val lateRevocation = Date(day(-10).time + 43_200_000L)
	val trustedResponder = certificate("Trusted responder", lateIssuer, ocspSigning = true)

	/**
	 * The revocation list that says the signer's certificate was revoked half a day after the signatures by it
	 * were made. DSS is content with it as long as a timestamp proves that a signature is older than the list.
	 * Otherwise it needs newer revocation data and asks the responder.
	 */
	val lateRevocationList = TestPki(lateIssuer.certificate, lateIssuer.privateKey).buildCrl(
		day(-9),
		day(30),
		revoked = mapOf(lateSigner.certificate.serialNumber to lateRevocation),
		reason = CRLReason.keyCompromise,
	).encoded

	test("what a responder says that only the second validation asks counts for nothing when a person issued it")
		.config(timeout = 2.minutes, blockingTest = true) {
			val pdf = withRevocationData(signed(lateSigner, lateStamper, age = 10), lateRevocationList)
			val responder = certificate("Late responder", latePerson, ocspSigning = true)
			published["/late"] = ocspResponse(lateSigner, lateIssuer, responder)
			val unknown = validate(pdf, lateIssuer to ca).signatures.single()

			val signature = validate(pdf, lateIssuer to ca, latePerson to any).signatures.single()

			unknown.verdict() shouldBe (ValidationIndication.INDETERMINATE to "REVOKED_NO_POE")
			signature.verdict() shouldBe unknown.verdict()
			signature.revocations shouldBe unknown.revocations
			signature.revocations.associate { it.method to it.accepted } shouldBe mapOf("CRL" to true, "OCSP" to false)
			signature.errors.first() shouldBe LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)
		}

	mapOf("the person" to latePerson, "the signers' authority" to lateIssuer).forEach { (name, above) ->
		test("a timestamp under $name proves nothing when only the second validation learns who issued it")
			.config(timeout = 2.minutes, blockingTest = true) {
				val missing = authority("Missing issuer under $name", above)
				val issuer = withoutIssuers(authority("Issuer under $name", missing))
				val stamper = certificate("Stamper under $name", issuer, timeStamping = true)
				val responder = certificate("Responder under $name", issuer, ocspSigning = true)
				val pdf = stamped(
					withRevocationData(
						signed(lateSigner, stamper, age = 10),
						lateRevocationList,
						ocspResponse(stamper, issuer, trustedResponder),
					),
					lateStamper,
				)
				val revoked = RevokedStatus(lateRevocation, CRLReason.keyCompromise)
				published["/late"] = ocspResponse(lateSigner, lateIssuer, responder, revoked, listOf(issuer, missing))
				val unknown = validate(pdf, lateIssuer to ca).signatures.single()

				val signature = validate(pdf, lateIssuer to ca, latePerson to any).signatures.single()

				unknown.verdict() shouldBe (ValidationIndication.INDETERMINATE to "REVOKED_NO_POE")
				signature.verdict() shouldBe unknown.verdict()
				signature.timestamps.single().indication shouldBe ValidationIndication.INDETERMINATE
			}
	}

	test("a trusted certificate that is no authority cannot have another one confirm that a certificate is good") {
		val person = certificate("Person")
		val signer = certificate("Signer", realCa, ocspUrl = "http://127.0.0.1:${server.address.port}/ocsp")
		val responder = certificate("Responder", person, ocspSigning = true)
		published["/ocsp"] = ocspResponse(signer, realCa, responder)
		val pdf = signed(signer)

		val report = validate(pdf, realCa to ca, person to any)

		report.signatures.single().verdict() shouldBe validate(pdf, realCa to ca).signatures.single().verdict()
		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.single().errors.first() shouldBe noAuthority
	}
})

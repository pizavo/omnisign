package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.model.validation.json.JsonValidationSummary
import cz.pizavo.omnisign.domain.model.validation.json.toJsonReport
import cz.pizavo.omnisign.domain.repository.TrustStore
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
import eu.europa.esig.dss.simplereport.SimpleReport
import eu.europa.esig.dss.simplereport.SimpleReportFacade
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x509.CRLReason
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlin.text.RegexOption.DOT_MATCHES_ALL

/**
 * Verifies that a timestamp the trust settings reject, because the store trusts its authority for signers
 * only, proves nothing about a signature: [DssValidationRepository] gives every signature the verdict it
 * gives when nobody trusts that authority.
 *
 * Every document is a real one. It was signed ten days ago, under a certificate authority of its own, and
 * something its signature rests on has ended since: the certificate expired, the certificate was revoked,
 * or the hash algorithm stopped being acceptable. Only a timestamp from before that makes such a signature
 * valid. Two timestamp authorities stamp the documents, each under a certificate authority of its own, so
 * that a test can have one of them rejected and the other accepted.
 */
class RejectedTimestampVerdictTest : FunSpec({

	val password = "test1234"
	val day = 86_400_000L
	val now = System.currentTimeMillis()

	/** The time [days] days from now, or before now when negative. */
	fun day(days: Int) = Date(now + days * day)

	val published = ConcurrentHashMap<String, ByteArray>()
	val requests = ConcurrentHashMap<String, Int>()
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			requests.merge(exchange.requestURI.path, 1, Int::plus)
			val crl = published[exchange.requestURI.path]
			exchange.sendResponseHeaders(if (crl == null) 404 else 200, crl?.size?.toLong() ?: -1)
			crl?.let { bytes -> exchange.responseBody.use { it.write(bytes) } }
			exchange.close()
		}
		start()
	}
	afterSpec { server.stop(0) }

	/** The address the revocation list [name] is published at. */
	fun crlUrl(name: String) = "http://127.0.0.1:${server.address.port}/$name"

	val rootP12 = RejectedTimestampVerdictTest::class.java.getResourceAsStream("/e2e/ca.test.p12")!!
		.use { it.readBytes() }
	val rootStore = KeyStore.getInstance("PKCS12").apply { load(rootP12.inputStream(), password.toCharArray()) }
	val rootAlias = rootStore.aliases().nextElement()
	val rootCa = TestPki.Leaf(
		rootStore.getCertificate(rootAlias) as X509Certificate,
		rootStore.getKey(rootAlias, password.toCharArray()) as PrivateKey,
		rootP12,
	)
	val root = TestPki(rootCa.certificate, rootCa.privateKey)

	/** A certificate authority called [name], valid for over a year around now. */
	fun authority(name: String): TestPki.Leaf =
		root.issueLeaf(name, day(-400), day(400), certificateAuthority = true)

	val signerCa = authority("Signer CA")
	val firstTsaCa = authority("First TSA CA")
	val secondTsaCa = authority("Second TSA CA")
	val signers = TestPki(signerCa.certificate, signerCa.privateKey)
	val firstTsas = TestPki(firstTsaCa.certificate, firstTsaCa.privateKey)
	val secondTsas = TestPki(secondTsaCa.certificate, secondTsaCa.privateKey)

	val expiredSigner = signers.issueLeaf("Expired", day(-30), day(-1), crlDistributionPoint = crlUrl("signers"))
	val revokedSigner = signers.issueLeaf("Revoked", day(-30), day(300), crlDistributionPoint = crlUrl("revoked"))
	val validSigner = signers.issueLeaf("Valid", day(-30), day(300), crlDistributionPoint = crlUrl("signers"))

	/** The certificate of the timestamp authority [name], issued by [issuer] and checked against the list [crl]. */
	fun tsaLeaf(name: String, issuer: TestPki, crl: String): TestPki.Leaf =
		issuer.issueLeaf(name, day(-300), day(300), timeStamping = true, crlDistributionPoint = crlUrl(crl))

	val firstTsaLeaf = tsaLeaf("First TSA", firstTsas, "first")
	val secondTsaLeaf = tsaLeaf("Second TSA", secondTsas, "second")
	val revokedTsaLeaf = tsaLeaf("Revoked TSA", secondTsas, "revokedTsa")
	val rootTsaLeaf = tsaLeaf("Root TSA", root, "root")
	val signersTsaLeaf = tsaLeaf("Signers TSA", signers, "signers")

	/** The revocation lists that were current nine days ago and went into the documents then. */
	val archivedCrls = listOf(signers, firstTsas, secondTsas, root).map { issuer ->
		InMemoryDocument(issuer.buildCrl(day(-9), day(30), expiredCertsOnCRL = day(-365)).encoded)
	}

	/** The current revocation list of [issuer], on which [leaf] has been for a day, its key compromised. */
	fun crlRevoking(leaf: TestPki.Leaf, issuer: TestPki): ByteArray = issuer.buildCrl(
		day(0),
		day(30),
		revoked = mapOf(leaf.certificate.serialNumber to day(-1)),
		reason = CRLReason.keyCompromise,
	).encoded

	published["/signers"] = signers.buildCrl(day(0), day(30), expiredCertsOnCRL = day(-365)).encoded
	published["/revoked"] = crlRevoking(revokedSigner, signers)
	published["/first"] = firstTsas.buildCrl(day(0), day(30)).encoded
	published["/second"] = secondTsas.buildCrl(day(0), day(30)).encoded
	published["/revokedTsa"] = crlRevoking(revokedTsaLeaf, secondTsas)
	published["/root"] = root.buildCrl(day(0), day(30)).encoded

	var stampedAt = day(-10)
	val firstTsa = LocalTestTsa.start(firstTsaLeaf.p12, password, genTime = { stampedAt })
	val secondTsa = LocalTestTsa.start(secondTsaLeaf.p12, password, genTime = { stampedAt })
	val revokedTsa = LocalTestTsa.start(revokedTsaLeaf.p12, password, genTime = { stampedAt })
	val signersTsa = LocalTestTsa.start(signersTsaLeaf.p12, password, genTime = { stampedAt })
	val rootTsa = LocalTestTsa.start(rootTsaLeaf.p12, password, genTime = { stampedAt })
	afterSpec { listOf(firstTsa, secondTsa, revokedTsa, signersTsa, rootTsa).forEach { it.close() } }

	/** DSS's PAdES service, which stamps with [tsa] and reads the archived revocation lists. */
	fun service(tsa: LocalTestTsa): PAdESService {
		val verifier = CommonCertificateVerifier(true).apply {
			setTrustedCertSources(
				CommonTrustedCertificateSource().apply {
					listOf(signerCa, firstTsaCa, secondTsaCa, rootCa)
						.forEach { addCertificate(DSSUtils.loadCertificate(it.certificate.encoded)) }
				},
			)
			crlSource = ExternalResourcesCRLSource(*archivedCrls.toTypedArray())
			alertOnMissingRevocationData = null
			alertOnInvalidTimestamp = null
			alertOnRevokedCertificate = null
			alertOnExpiredCertificate = null
			alertOnNotYetValidCertificate = null
			alertOnUncoveredPOE = null
			alertOnNoRevocationAfterBestSignatureTime = null
		}
		return PAdESService(verifier).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			setTspSource(OnlineTSPSource(tsa.url).apply { setDataLoader(TimestampDataLoader()) })
		}
	}

	/** An unsigned document of one page. */
	fun blankPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/** [pdf] signed by [signer] ten days ago over [digest], with a signature timestamp by [tsa] at [time]: B-T. */
	fun signed(
		signer: TestPki.Leaf,
		tsa: LocalTestTsa,
		digest: DigestAlgorithm = DigestAlgorithm.SHA256,
		time: Date = day(-10),
		pdf: ByteArray = blankPdf(),
	): ByteArray {
		stampedAt = time
		return Pkcs12SignatureToken(signer.p12, KeyStore.PasswordProtection(password.toCharArray())).use { token ->
			val key = token.keys.single()
			val parameters = PAdESSignatureParameters().apply {
				signatureLevel = SignatureLevel.PAdES_BASELINE_T
				digestAlgorithm = digest
				signingCertificate = key.certificate
				certificateChain = key.certificateChain.toList()
				contentSize = 2 * contentSize
				bLevel().signingDate = day(-10)
			}
			val document = InMemoryDocument(pdf)
			val service = service(tsa)
			val value = token.sign(service.getDataToSign(document, parameters), parameters.digestAlgorithm, key)
			service.signDocument(document, parameters, value).openStream().use { it.readBytes() }
		}
	}

	/** [pdf] with a document timestamp by [tsa], nine days old. */
	fun stamped(pdf: ByteArray, tsa: LocalTestTsa): ByteArray {
		stampedAt = day(-9)
		return service(tsa).timestamp(InMemoryDocument(pdf), PAdESTimestampParameters())
			.openStream().use { it.readBytes() }
	}

	/** [pdf] extended to B-LTA, with an archive timestamp by [tsa] eight days old. */
	fun archived(pdf: ByteArray, tsa: LocalTestTsa): ByteArray {
		stampedAt = day(-8)
		val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LTA }
		return service(tsa).extendDocument(InMemoryDocument(pdf), parameters).openStream().use { it.readBytes() }
	}

	val factory = DssServiceFactory(mockk(relaxed = true))
	afterSpec { factory.shutdownTrustedSources() }

	/** A trust store that trusts the signers' authority as [signersAs] and [timestampAuthorities] as given. */
	suspend fun trusting(
		vararg timestampAuthorities: Pair<TestPki.Leaf, TrustedCertificateType>,
		signersAs: TrustedCertificateType = TrustedCertificateType.CA,
	): FileTrustStore = FileTrustStore(tempdir().toPath()).also { store ->
		(listOf(signerCa to signersAs) + timestampAuthorities).forEach { (authority, type) ->
			store.add(TrustScope.Global, authority.certificate.encoded, type).shouldBeRight()
		}
	}

	/** What DSS makes of each signature of the document without OmniSign's trust policy, from its raw report. */
	fun dssIndications(report: ValidationReport): Map<String, ValidationIndication> {
		val xml = report.rawReports.getValue(RawReportFormat.XML_SIMPLE)
		val dss = SimpleReport(SimpleReportFacade.newFacade().unmarshall(xml))
		return dss.signatureIdList.associateWith { ValidationIndication.valueOf(dss.getIndication(it).name) }
	}

	/**
	 * The report on [pdf] with the certificates [trust] holds, under [constraints] and the policy file
	 * [policy] when given, once it is certain that no signature got a more lenient verdict than DSS gives it.
	 */
	suspend fun validate(
		pdf: ByteArray,
		trust: TrustStore,
		constraints: AlgorithmConstraintsConfig = AlgorithmConstraintsConfig(),
		policy: String? = null,
		services: DssServiceFactory = factory,
	): ValidationReport {
		val validation = ValidationConfig(useEuLotl = false, algorithmConstraints = constraints)
		val config = ResolvedConfig.resolve(GlobalConfig(validation = validation), null, null).shouldBeRight()
		val report = DssValidationRepository(services, trust, DssWarningSanitizer(), DocumentInputErrorDetector())
			.validateDocument(
				ValidationParameters(
					inputBytes = pdf,
					inputName = "document.pdf",
					customPolicyPath = policy,
					resolvedConfig = config,
					rawReportFormats = setOf(RawReportFormat.XML_SIMPLE),
				),
			).shouldBeRight()
		val fromLenientToStrict = listOf(
			ValidationIndication.TOTAL_PASSED,
			ValidationIndication.INDETERMINATE,
			ValidationIndication.TOTAL_FAILED,
		)
		val dss = dssIndications(report)
		report.signatures.forEach { signature ->
			fromLenientToStrict.indexOf(signature.indication) shouldBeGreaterThanOrEqual
				fromLenientToStrict.indexOf(dss.getValue(signature.signatureId))
		}
		return report
	}

	/** What the report says of a signature: its indication and why. */
	fun SignatureValidationResult.verdict(): Pair<ValidationIndication, String?> = indication to subIndication

	/** Every timestamp of the report, those of its signatures included. */
	fun ValidationReport.allTimestamps(): List<TimestampValidationResult> =
		timestamps + signatures.flatMap { it.timestamps }

	val noProof = LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)

	/** The constraints under which SHA-384, which nothing but a signature uses here, expired five days ago. */
	val sha384Expired = AlgorithmConstraintsConfig(
		expirationLevel = AlgorithmConstraintLevel.FAIL,
		expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
		expirationDateOverrides = mapOf("SHA384" to day(-5).toInstant().toString().take(10)),
	)

	val causes = mapOf(
		"certificate expired since" to Triple(expiredSigner, DigestAlgorithm.SHA256, AlgorithmConstraintsConfig()),
		"certificate was revoked since" to Triple(revokedSigner, DigestAlgorithm.SHA256, AlgorithmConstraintsConfig()),
		"hash algorithm expired since" to Triple(validSigner, DigestAlgorithm.SHA384, sha384Expired),
	)

	causes.forEach { (cause, setting) ->
		val (signer, digest, constraints) = setting

		listOf("B-T", "B-LTA").forEach { level ->
			test("a $level signature whose $cause is not valid with only a rejected timestamp to prove it") {
				val pdf = signed(signer, firstTsa, digest).let { if (level == "B-LTA") archived(it, firstTsa) else it }

				val accepted = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.TSA), constraints)
				val unknown = validate(pdf, trusting(), constraints)
				val rejected = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA), constraints)

				accepted.overallResult shouldBe ValidationResult.VALID
				accepted.signatures.single().errors shouldNotContain noProof
				unknown.overallResult shouldBe ValidationResult.INDETERMINATE
				unknown.signatures.single().errors shouldNotContain noProof
				rejected.overallResult shouldBe ValidationResult.INDETERMINATE
				rejected.signatures.single().verdict() shouldBe unknown.signatures.single().verdict()
				rejected.signatures.single().errors shouldBe listOf(noProof) + unknown.signatures.single().errors
				rejected.signatures.single().revocations shouldBe unknown.signatures.single().revocations
				rejected.signatures.single().signatureTime!! shouldBeGreaterThan day(0).toKotlinInstant()
				rejected.allTimestamps().map { it.policyUntrusted }.toSet() shouldBe setOf(true)
				rejected.allTimestamps().map { it.timestampId to it.indication } shouldBe
					accepted.allTimestamps().map { it.timestampId to it.indication }
			}

			test("a $level signature whose $cause is valid when a timestamp beside the rejected one proves it") {
				val timestamped = signed(signer, firstTsa, digest)
				val pdf = if (level == "B-LTA") archived(timestamped, secondTsa) else stamped(timestamped, secondTsa)

				val report = validate(
					pdf,
					trusting(firstTsaCa to TrustedCertificateType.CA, secondTsaCa to TrustedCertificateType.TSA),
					constraints,
				)

				report.overallResult shouldBe ValidationResult.VALID
				report.signatures.single().errors.shouldBeEmpty()
				report.signatures.single().timestamps.single().policyUntrusted.shouldBeTrue()
				report.timestamps.single().policyUntrusted.shouldBeFalse()
				report.timestamps.single().indication shouldBe ValidationIndication.TOTAL_PASSED
			}
		}

		test("a B-LTA signature whose $cause is valid when only its archive timestamp is rejected") {
			val pdf = archived(signed(signer, secondTsa, digest), firstTsa)

			val report = validate(
				pdf,
				trusting(firstTsaCa to TrustedCertificateType.CA, secondTsaCa to TrustedCertificateType.TSA),
				constraints,
			)

			report.overallResult shouldBe ValidationResult.VALID
			report.timestamps.single().policyUntrusted.shouldBeTrue()
		}

		test("a B-LTA signature whose $cause is judged without a rejected timestamp that covers its accepted one") {
			val pdf = archived(signed(signer, revokedTsa, digest), firstTsa)
			val secondAccepted = secondTsaCa to TrustedCertificateType.TSA

			val firstAccepted = firstTsaCa to TrustedCertificateType.TSA
			val accepted = validate(pdf, trusting(firstAccepted, secondAccepted), constraints)
			val unknown = validate(pdf, trusting(secondAccepted), constraints)
			val rejected = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA, secondAccepted), constraints)

			accepted.overallResult shouldBe ValidationResult.VALID
			accepted.signatures.single().timestamps.single().indication shouldBe ValidationIndication.TOTAL_PASSED
			rejected.overallResult shouldBe unknown.overallResult
			rejected.signatures.single().verdict() shouldBe unknown.signatures.single().verdict()
			val covered = rejected.signatures.single().timestamps.single()
			covered shouldBe unknown.signatures.single().timestamps.single()
			covered.policyUntrusted.shouldBeFalse()
			covered.indication shouldBe ValidationIndication.INDETERMINATE
		}
	}

	test("a signature whose certificate is still valid needs no timestamp and stays valid with a rejected one") {
		val signature = signed(validSigner, firstTsa)
		listOf(signature, archived(signature, firstTsa)).forEach { pdf ->
			val report = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA))

			report.overallResult shouldBe ValidationResult.VALID
			report.signatures.single().errors.shouldBeEmpty()
			report.allTimestamps().map { it.policyUntrusted }.toSet() shouldBe setOf(true)
		}
	}

	test("each signature of a document is judged by the timestamps that count for it") {
		val firstExpired = signed(validSigner, secondTsa, pdf = signed(expiredSigner, firstTsa))
		val secondExpired = signed(expiredSigner, firstTsa, pdf = signed(validSigner, secondTsa))
		val secondAccepted = secondTsaCa to TrustedCertificateType.TSA

		listOf(firstExpired, secondExpired).forEach { pdf ->
			val unknown = validate(pdf, trusting(secondAccepted))
			val rejected = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA, secondAccepted))

			rejected.signatures shouldHaveSize 2
			rejected.signatures.map { it.signedBy to it.verdict() } shouldBe
				unknown.signatures.map { it.signedBy to it.verdict() }
			rejected.signatures.single { it.signedBy == "Valid" }.indication shouldBe ValidationIndication.TOTAL_PASSED
		}
		validate(secondExpired, trusting(firstTsaCa to TrustedCertificateType.CA, secondAccepted))
			.signatures.single { it.signedBy == "Expired" }.indication shouldBe ValidationIndication.INDETERMINATE
	}

	test("a rejected timestamp of the signer's own authority leaves that authority trusted for the signer") {
		val expired = signed(expiredSigner, signersTsa)
		val expected = validate(signed(expiredSigner, firstTsa), trusting()).signatures.single().verdict()

		validate(expired, trusting(signersAs = TrustedCertificateType.ANY)).overallResult shouldBe
			ValidationResult.VALID
		validate(expired, trusting()).signatures.single().verdict() shouldBe expected
		validate(signed(validSigner, signersTsa), trusting()).overallResult shouldBe ValidationResult.VALID
	}

	test("a timestamp whose authority a trusted list trusts proves a signature, whatever role the store gives it") {
		val listed = object : CommonTrustedCertificateSource() {
			override fun getCertificateSourceType(): CertificateSourceType = CertificateSourceType.TRUSTED_LIST
		}.apply { addCertificate(DSSUtils.loadCertificate(firstTsaCa.certificate.encoded)) }
		val withList = spyk(factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				callOriginal().also { it.verifier.addTrustedCertSources(listed) }
			}
		}

		val report = validate(
			signed(expiredSigner, firstTsa),
			trusting(firstTsaCa to TrustedCertificateType.CA),
			services = withList,
		)

		report.overallResult shouldBe ValidationResult.VALID
		report.allTimestamps().single().policyUntrusted.shouldBeFalse()
	}

	/** The path of a policy file that holds DSS's own policy as [edit] changes it. */
	fun policyFile(edit: (String) -> String): String = tempfile(suffix = ".xml").apply {
		writeText(edit(RejectedTimestampVerdictTest::class.java.getResource("/policy/constraint.xml")!!.readText()))
	}.path

	test("a rejected timestamp proves nothing under a policy that accepts timestamps of unknown authorities") {
		val lenient = policyFile { policy ->
			policy
				.replace(Regex("(<Timestamp>.*?<ProspectiveCertificateChain Level=\")FAIL", DOT_MATCHES_ALL), "$1WARN")
				.replace(Regex("(<Timestamp>.*?)<SigningCertificate>.*?</SigningCertificate>", DOT_MATCHES_ALL), "$1")
		}
		val signature = signed(expiredSigner, rootTsa)

		listOf(signature, archived(signature, rootTsa)).forEach { pdf ->
			validate(pdf, trusting(), policy = lenient).overallResult shouldBe ValidationResult.VALID
			val rejected = validate(pdf, trusting(rootCa to TrustedCertificateType.CA), policy = lenient)

			rejected.overallResult shouldBe ValidationResult.INDETERMINATE
			rejected.signatures.single().errors.first() shouldBe noProof
		}
	}

	test("a policy that wants every timestamp valid refuses a signature with a rejected one") {
		val demanding = policyFile { policy ->
			policy.replace(
				Regex("(<Timestamp>.*?<Coherence .*?/>)", DOT_MATCHES_ALL),
				"$1<TimestampValid Level=\"FAIL\" />",
			)
		}
		val pdf = signed(validSigner, firstTsa)

		val accepted = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.TSA), policy = demanding)
		val unknown = validate(pdf, trusting(), policy = demanding)
		val rejected = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA), policy = demanding)

		accepted.overallResult shouldBe ValidationResult.VALID
		unknown.overallResult shouldBe ValidationResult.INDETERMINATE
		rejected.overallResult shouldBe ValidationResult.INDETERMINATE
		rejected.signatures.single().verdict() shouldBe unknown.signatures.single().verdict()
	}

	test("what a rejected timestamp says against a signature still counts") {
		val pdf = signed(validSigner, firstTsa, time = day(-40))

		val accepted = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.TSA))
		val rejected = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA))

		validate(pdf, trusting()).overallResult shouldBe ValidationResult.VALID
		accepted.overallResult shouldBe ValidationResult.INVALID
		rejected.overallResult shouldBe ValidationResult.INVALID
		rejected.signatures.single().verdict() shouldBe accepted.signatures.single().verdict()
		rejected.signatures.single().errors shouldNotContain noProof
	}

	/** Whether the report on [pdf] calls the signer's revocation data in the document sealed, given who is trusted. */
	suspend fun sealed(pdf: ByteArray, vararg authorities: Pair<TestPki.Leaf, TrustedCertificateType>): Boolean =
		validate(pdf, trusting(*authorities)).signatures.single().revocations
			.single { it.embedded }.sealedByTimestamp

	test("revocation data is sealed only by a timestamp that passed and that the trust settings accept") {
		val archive = archived(signed(validSigner, secondTsa), firstTsa)
		val secondAccepted = secondTsaCa to TrustedCertificateType.TSA

		sealed(archive, firstTsaCa to TrustedCertificateType.TSA, secondAccepted).shouldBeTrue()
		sealed(archive, firstTsaCa to TrustedCertificateType.CA, secondAccepted).shouldBeFalse()
		sealed(archive, secondAccepted).shouldBeFalse()
		sealed(stamped(archive, secondTsa), firstTsaCa to TrustedCertificateType.CA, secondAccepted).shouldBeTrue()
	}

	test("a rejected timestamp seals no revocation data of a signature it speaks against") {
		val archive = archived(signed(validSigner, firstTsa, time = day(-40)), firstTsa)
		val rejected = validate(archive, trusting(firstTsaCa to TrustedCertificateType.CA))

		rejected.overallResult shouldBe ValidationResult.INVALID
		rejected.signatures.single().revocations.single { it.embedded }.sealedByTimestamp.shouldBeFalse()
		sealed(archive, firstTsaCa to TrustedCertificateType.TSA).shouldBeTrue()
	}

	test("the exported JSON report gives the verdict reached without the rejected timestamp") {
		val pdf = signed(expiredSigner, firstTsa)

		val json = validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA)).toJsonReport()

		json.overallResult shouldBe "INDETERMINATE"
		json.summary shouldBe
			JsonValidationSummary(total = 1, passed = 0, failed = 0, indeterminate = 1, policyUntrusted = 0)
		val signature = json.signatures.single()
		signature.indication shouldBe "INDETERMINATE"
		signature.errors.first() shouldBe noProof.english()
		signature.timestamps.single().indication shouldBe "TOTAL_PASSED"
		signature.timestamps.single().policyUntrusted.shouldBeTrue()
	}

	test("the raw reports keep what DSS makes of the whole document") {
		val report = validate(signed(expiredSigner, firstTsa), trusting(firstTsaCa to TrustedCertificateType.CA))

		dssIndications(report).values.single() shouldBe ValidationIndication.TOTAL_PASSED
	}

	test("a document is validated a second time only when it has a rejected timestamp") {
		val checks = mutableListOf<OcspResponderVerifier>()
		val watched = spyk(factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				callOriginal().also {
					it.verifier.revocationDataVerifier =
						spyk(it.verifier.revocationDataVerifier as OcspResponderVerifier).also(checks::add)
				}
			}
		}
		val pdf = signed(expiredSigner, firstTsa)

		validate(pdf, trusting(firstTsaCa to TrustedCertificateType.TSA), services = watched)
		validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA), services = watched)

		checks.zip(listOf(1, 2)).forEach { (check, times) ->
			verify(exactly = times) { check.checkAllResponders(any()) }
		}
	}

	test("judging a document twice downloads its revocation data once") {
		val pdf = signed(revokedSigner, firstTsa)
		requests.clear()

		validate(pdf, trusting(firstTsaCa to TrustedCertificateType.CA))

		requests.toMap() shouldBe mapOf("/revoked" to 1, "/first" to 1)
	}
})

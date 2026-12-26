package cz.pizavo.omnisign.e2e

import arrow.core.right
import cz.pizavo.omnisign.data.repository.*
import cz.pizavo.omnisign.data.repository.signingKeyCheckerAt
import cz.pizavo.omnisign.data.service.*
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.*
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.*
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.util.*

/**
 * End-to-end tests of the **renewal batch acting on real files**: the real [RenewBatchUseCase] over
 * a real [DssArchivingRepository], with the real on-disk lock, cache and run-record store, matching
 * documents by glob out of a temporary directory.
 *
 * Everything else in the suite verifies what the app *decides*. This verifies what it *does* — the
 * part where an archive is overwritten, and therefore the part where a mistake is expensive. The
 * decision tests can pass while the write path silently replaces a good document with a worse one,
 * which is exactly the failure the whole preservation rework exists to prevent.
 *
 * The PKI is minted per run by [TestPki] so the certificate dates are test parameters rather than
 * whatever was frozen into a committed fixture.
 */
class RenewalBatchE2ETest : FunSpec({

	val tmp = tempdir()
	val state = tempdir()
	val pass = "test1234"
	val now = System.currentTimeMillis()
	val day = 86_400_000L

	fun fixture(name: String): File {
		val bytes = RenewalBatchE2ETest::class.java.getResourceAsStream("/e2e/$name")?.readBytes()
			?: error("Missing test fixture /e2e/$name")
		return File(tmp, name).also { it.writeBytes(bytes) }
	}

	val caKeyStore = KeyStore.getInstance("PKCS12").apply {
		fixture("ca.test.p12").inputStream().use { load(it, pass.toCharArray()) }
	}
	val caAlias = caKeyStore.aliases().nextElement()
	val caKey = caKeyStore.getKey(caAlias, pass.toCharArray()) as PrivateKey
	val caCert = caKeyStore.getCertificate(caAlias) as X509Certificate
	val pki = TestPki(caCert, caKey)

	val validSigner = pki.issueLeaf("Batch Signer", Date(now - 365 * day), Date(now + 2 * 365 * day))
	val expiredSigner = pki.issueLeaf("Batch Expired Signer", Date(now - 3 * 365 * day), Date(now - 30 * day))

	/** Issues tokens dated an hour ago, so freshly fetched revocation data postdates the signature. */
	val tsaLeaf = pki.issueLeaf(
		"Batch TSA", Date(now - 365 * day), Date(now + 2 * 365 * day), timeStamping = true,
	)
	val tsa = LocalTestTsa.start(tsaLeaf.p12, pass, genTime = { Date(System.currentTimeMillis() - 3_600_000L) })

	/** Issues tokens dated three hours ago, before [tsa]'s, so one signature can be proven by timestamps of two ages. */
	val earlierTsa = LocalTestTsa.start(tsaLeaf.p12, pass, genTime = { Date(System.currentTimeMillis() - 3 * 3_600_000L) })

	/** Dates tokens two years back, inside [expiredSigner]'s validity, as a real archive would be. */
	val backdatedTsa = LocalTestTsa.start(tsaLeaf.p12, pass, genTime = { Date(now - 2 * 365 * day) })

	/** A TSA whose own certificate expires inside the renewal buffer, so its seals age out soon. */
	val expiringTsaLeaf = pki.issueLeaf(
		"Batch Expiring TSA", Date(now - 365 * day), Date(now + 30 * day), timeStamping = true,
	)
	val expiringTsa = LocalTestTsa.start(expiringTsaLeaf.p12, pass)

	/** A TSA whose certificate outlives [expiringTsa]'s by a month, but still expires inside the buffer. */
	val laterExpiringTsaLeaf = pki.issueLeaf(
		"Batch Later Expiring TSA", Date(now - 365 * day), Date(now + 60 * day), timeStamping = true,
	)
	val laterExpiringTsa = LocalTestTsa.start(laterExpiringTsaLeaf.p12, pass)

	afterSpec {
		tsa.close()
		earlierTsa.close()
		backdatedTsa.close()
		expiringTsa.close()
		laterExpiringTsa.close()
	}

	var crl: X509CRL = pki.buildCrl(thisUpdate = Date(now - 2 * 3_600_000L), nextUpdate = Date(now + 3650 * day))

	fun verifier(alert: StatusAlert?): CommonCertificateVerifier =
		CommonCertificateVerifier().apply {
			setTrustedCertSources(
				CommonTrustedCertificateSource().apply { addCertificate(DSSUtils.loadCertificate(caCert.encoded)) },
			)
			crlSource = ExternalResourcesCRLSource(InMemoryDocument(crl.encoded))
			isCheckRevocationForUntrustedChains = false
			alertOnUncoveredPOE = null
			alertOnInvalidTimestamp = null
			alertOnRevokedCertificate = null
			alertOnExpiredCertificate = null
			alertOnNotYetValidCertificate = null
			alertOnMissingRevocationData = alert
			alertOnNoRevocationAfterBestSignatureTime = alert
		}

	fun tokenFor(p12: File, certificate: X509Certificate): Pair<TokenInfo, CertificateEntry> {
		val token = TokenInfo(
			id = p12.name, name = p12.name, type = TokenType.FILE, path = p12.absolutePath, requiresPin = false,
		)
		val entry = CertificateEntry(
			alias = pkcs11CertAlias(certificate, token),
			subjectDN = certificate.subjectX500Principal.name,
			issuerDN = certificate.issuerX500Principal.name,
			serialNumber = certificate.serialNumber.toString(),
			validFrom = certificate.notBefore.toKotlinInstant(),
			validTo = certificate.notAfter.toKotlinInstant(),
			keyUsages = emptyList(),
			tokenInfo = token,
		)
		return token to entry
	}

	val validP12 = File(tmp, "batch-signer.p12").also { it.writeBytes(validSigner.p12) }
	val expiredP12 = File(tmp, "batch-expired.p12").also { it.writeBytes(expiredSigner.p12) }
	val (validToken, validEntry) = tokenFor(validP12, validSigner.certificate)
	val (expiredToken, expiredEntry) = tokenFor(expiredP12, expiredSigner.certificate)

	fun signingToken(p12: File): SigningToken {
		val token = Pkcs12SignatureToken(p12, KeyStore.PasswordProtection(pass.toCharArray()))
		return object : SigningToken {
			override fun getDssToken(): Any = token
			override fun close() = token.close()
		}
	}

	val tokenService = mockk<TokenService>()
	coEvery { tokenService.discoverTokens() } returns listOf(validToken, expiredToken).right()
	coEvery { tokenService.probeTokenPresent(any()) } returns true
	coEvery { tokenService.loadCertificatesSilent(any(), any()) } returns listOf(validEntry, expiredEntry).right()
	coEvery { tokenService.getSigningToken(any(), any()) } answers {
		signingToken(if (firstArg<TokenInfo>().id == expiredToken.id) expiredP12 else validP12).right()
	}
	coEvery { tokenService.openSigningToken(any(), any()) } answers {
		signingToken(if (firstArg<TokenInfo>().id == expiredToken.id) expiredP12 else validP12).right()
	}

	val configRepository = mockk<ConfigRepository>()
	coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
	coEvery { configRepository.loadConfig() } coAnswers { configRepository.getCurrentConfig().right() }

	val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
	every { dssServiceFactory.buildPdfObjectFactory() } returns PdfBoxNativeObjectFactory()
	every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(verifier(alert = null))
	}
	every { dssServiceFactory.buildExtendCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(verifier(arg<() -> StatusAlert>(2)()).withFactoryTrust(secondArg()))
	}
	every { dssServiceFactory.buildLevelInspectionVerifier(any(), any()) } answers {
		CertificateVerifierResult(verifier(alert = null).withFactoryTrust(secondArg()))
	}
	every { dssServiceFactory.buildTspSource(any()) } answers {
		OnlineTSPSource(firstArg<TimestampServerConfig>().url).apply { setDataLoader(TimestampDataLoader()) }
	}

	val signingRepository = DssSigningRepository(
		tokenService, configRepository, mockk<CredentialStore>(relaxed = true), dssServiceFactory,
		AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
	)
	val checkCache = FileRenewalCheckCache(File(state, "renewal-cache.json").toPath())
	val archivingRepository = DssArchivingRepository(
		configRepository, dssServiceFactory, DssWarningSanitizer(), TspErrorDetector(),
		RevocationErrorDetector(), DocumentInputErrorDetector(), FileTrustStore(tempdir().toPath()),
		checkCache, SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
	)

	val batch = RenewBatchUseCase(
		CheckArchivalRenewalUseCase(archivingRepository),
		ExtendDocumentUseCase(archivingRepository),
		configRepository,
		FileRenewalLock(File(state, "renewal.lock").toPath()),
		FileRenewalRunRecordStore(File(state, "renewal-run.json").toPath()),
		renewalCheckCache = checkCache,
	)

	fun plainPdf(): ByteArray {
		val out = ByteArrayOutputStream()
		org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
			doc.addPage(org.apache.pdfbox.pdmodel.PDPage())
			doc.save(out)
		}
		return out.toByteArray()
	}

	fun configWith(tsaUrl: String, allowExpired: Boolean = false): GlobalConfig = GlobalConfig(
		defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T,
		timestampServer = TimestampServerConfig(url = tsaUrl),
		validation = ValidationConfig(allowExpiredCertificate = allowExpired),
	)

	fun resolved(global: GlobalConfig): ResolvedConfig =
		ResolvedConfig.resolve(global = global, profile = null, operationOverrides = null).getOrNull()!!

	suspend fun signBaselineT(entry: CertificateEntry, global: GlobalConfig): ByteArray =
		signingRepository.signDocument(
			SigningParameters(
				inputBytes = plainPdf(),
				inputName = "input.pdf",
				certificateAlias = entry.alias,
				signatureLevel = SignatureLevel.PADES_BASELINE_T,
				addTimestamp = true,
				resolvedConfig = resolved(global),
			)
		).shouldBeRight().outputBytes

	/**
	 * A B-B document signed by [entry] under [global], with no timestamp, so an extension adds a
	 * document timestamp rather than a signature timestamp to prove when the signature existed.
	 */
	suspend fun signBaselineB(entry: CertificateEntry, global: GlobalConfig): ByteArray =
		signingRepository.signDocument(
			SigningParameters(
				inputBytes = plainPdf(),
				inputName = "input.pdf",
				certificateAlias = entry.alias,
				signatureLevel = SignatureLevel.PADES_BASELINE_B,
				addTimestamp = false,
				resolvedConfig = resolved(global),
			)
		).shouldBeRight().outputBytes

	/** Runs one batch over [dir], with the job's TSA at [tsaUrl] — the long-lived local authority by default. */
	suspend fun runBatchOver(dir: File, jobName: String = "j", tsaUrl: String = tsa.url) = run {
		val job = RenewalJob(
			name = jobName,
			globs = listOf(dir.absolutePath.replace('\\', '/') + "/*.pdf"),
			backupRetention = 3,
		)
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = configWith(tsaUrl, allowExpired = true),
			renewalJobs = mapOf(jobName to job),
		)
		batch()
	}

	/** A B-LTA document whose every timestamp, the archival seal included, comes from [tsaUrl]. */
	suspend fun sealedBy(tsaUrl: String): ByteArray =
		archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = signBaselineT(validEntry, configWith(tsaUrl)),
				inputName = "input.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LTA,
				resolvedConfig = resolved(configWith(tsaUrl)),
			)
		).shouldBeRight().outputBytes

	fun levelOf(file: File): SignatureLevel? =
		archivingRepository.let { repo ->
			kotlinx.coroutines.runBlocking { repo.getDocumentTimestampInfo(file.readBytes()) }
				.shouldBeRight().level
		}

	fun backupsBeside(file: File): Array<File> =
		file.parentFile.listFiles { f: File -> f.name.startsWith(file.name) && f.name.endsWith(".bak") } ?: emptyArray()

	test("a B-T document in a job is promoted to B-LTA in place, with a backup beside it") {
		val dir = File(tmp, "promote").also { it.mkdirs() }
		val target = File(dir, "b-t.pdf")
		val original = signBaselineT(validEntry, configWith(tsa.url))
		target.writeBytes(original)

		val result = runBatchOver(dir).shouldNotBeNull()

		result.renewed shouldBe 1
		result.errors shouldBe 0
		levelOf(target) shouldBe SignatureLevel.PADES_BASELINE_LTA
		backupsBeside(target) shouldHaveSize 1
		backupsBeside(target).first().readBytes() shouldBe original
		result.jobs.first().files.first().reason shouldBe RenewalReason.BELOW_LT
	}

	test("a stale B-LT document is refreshed and sealed within a single run") {
		val dir = File(tmp, "chain").also { it.mkdirs() }
		val target = File(dir, "stale-lt.pdf")

		crl = pki.buildCrl(thisUpdate = Date(now - 2 * 3_600_000L), nextUpdate = Date(now + 3650 * day))
		val staleLt = archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = signBaselineT(validEntry, configWith(tsa.url)),
				inputName = "input.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LT,
				resolvedConfig = resolved(configWith(tsa.url)),
			)
		).shouldBeRight().outputBytes
		target.writeBytes(staleLt)

		archivingRepository.needsArchivalRenewal(target.absolutePath).shouldBeRight()
			.reason shouldBe RenewalReason.LT_REFRESH_NEEDED

		crl = pki.buildCrl(thisUpdate = Date(System.currentTimeMillis()), nextUpdate = Date(now + 3650 * day))
		val result = runBatchOver(dir, jobName = "chain").shouldNotBeNull()

		result.renewed shouldBe 1
		result.errors shouldBe 0
		levelOf(target) shouldBe SignatureLevel.PADES_BASELINE_LTA
		result.jobs.first().files.first().reason shouldBe RenewalReason.LT_NOT_SEALED
	}

	test("a stale B-LT document extended from B-B is refreshed before it is sealed") {
		val dir = File(tmp, "chain-from-b").also { it.mkdirs() }
		val target = File(dir, "stale-lt-from-b.pdf")

		crl = pki.buildCrl(thisUpdate = Date(now - 2 * 3_600_000L), nextUpdate = Date(now + 3650 * day))
		val staleLt = archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = signBaselineB(validEntry, configWith(tsa.url)),
				inputName = "input.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LT,
				resolvedConfig = resolved(configWith(tsa.url)),
			)
		).shouldBeRight().outputBytes
		target.writeBytes(staleLt)

		archivingRepository.needsArchivalRenewal(target.absolutePath).shouldBeRight()
			.reason shouldBe RenewalReason.LT_REFRESH_NEEDED

		crl = pki.buildCrl(thisUpdate = Date(System.currentTimeMillis()), nextUpdate = Date(now + 3650 * day))
		val result = runBatchOver(dir, jobName = "chain-from-b").shouldNotBeNull()

		result.renewed shouldBe 1
		result.errors shouldBe 0
		levelOf(target) shouldBe SignatureLevel.PADES_BASELINE_LTA
		result.jobs.first().files.first().reason shouldBe RenewalReason.LT_NOT_SEALED
	}

	test("a B-LT document whose revocation data postdates its signature timestamp is sealed, though a later document timestamp is newer") {
		val dir = File(tmp, "earliest-proof").also { it.mkdirs() }
		val target = File(dir, "earliest-proof.pdf")
		val restamped = archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = signBaselineT(validEntry, configWith(earlierTsa.url)),
				inputName = "input.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
				resolvedConfig = resolved(configWith(tsa.url)),
			)
		).shouldBeRight().outputBytes

		crl = pki.buildCrl(
			thisUpdate = Date(System.currentTimeMillis() - 2 * 3_600_000L),
			nextUpdate = Date(now + 3650 * day),
		)
		val lt = archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = restamped,
				inputName = "input.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LT,
				resolvedConfig = resolved(configWith(tsa.url)),
			)
		).shouldBeRight().outputBytes
		target.writeBytes(lt)

		archivingRepository.needsArchivalRenewal(target.absolutePath).shouldBeRight()
			.reason shouldBe RenewalReason.LT_NOT_SEALED
	}

	test("a B-T document whose signing certificate expired is left untouched and reported once") {
		val dir = File(tmp, "terminal").also { it.mkdirs() }
		val target = File(dir, "expired.pdf")
		val original = signBaselineT(expiredEntry, configWith(backdatedTsa.url, allowExpired = true))
		target.writeBytes(original)

		val first = runBatchOver(dir, jobName = "terminal").shouldNotBeNull()

		first.unrecoverable shouldBe 1
		first.errors shouldBe 0
		first.renewed shouldBe 0
		first.success shouldBe true
		first.jobs.first().files.first().status shouldBe RenewFileStatus.Status.UNRECOVERABLE
		first.jobs.first().newlyUnrecoverable shouldBe 1
		target.readBytes() shouldBe original
		backupsBeside(target) shouldHaveSize 0

		val second = runBatchOver(dir, jobName = "terminal").shouldNotBeNull()

		second.unrecoverable shouldBe 1
		second.jobs.first().newlyUnrecoverable shouldBe 0
		target.readBytes() shouldBe original
	}

	test("a B-LTA document whose timestamp certificate expires inside the buffer is due for renewal") {
		val dir = File(tmp, "aging").also { it.mkdirs() }
		val target = File(dir, "aging-lta.pdf")

		crl = pki.buildCrl(thisUpdate = Date(System.currentTimeMillis()), nextUpdate = Date(now + 3650 * day))
		target.writeBytes(sealedBy(expiringTsa.url))

		val assessment = archivingRepository.needsArchivalRenewal(target.absolutePath).shouldBeRight()

		assessment.need shouldBe RenewalNeed.NEEDED
		assessment.reason shouldBe RenewalReason.TIMESTAMP_EXPIRING
		assessment.deadlineIsFinal shouldBe false
	}

	test("renewing through the server whose seals are already due is refused, and not attempted twice") {
		val dir = File(tmp, "due-on-issue").also { it.mkdirs() }
		crl = pki.buildCrl(thisUpdate = Date(System.currentTimeMillis()), nextUpdate = Date(now + 3650 * day))
		val documents = listOf("a.pdf", "b.pdf").map { name ->
			File(dir, name).also { it.writeBytes(sealedBy(expiringTsa.url)) }
		}
		val originals = documents.map { it.readBytes() }

		val result = runBatchOver(dir, jobName = "due-on-issue", tsaUrl = expiringTsa.url).shouldNotBeNull()

		result.renewed shouldBe 0
		result.errors shouldBe 2
		val messages = result.jobs.single().files.map { it.message.orEmpty() }
		messages[0] shouldContain "cannot extend the protection"
		messages[1] shouldContain "did not call it again"
		documents.zip(originals).forEach { (document, original) ->
			document.readBytes() shouldBe original
			backupsBeside(document) shouldHaveSize 0
		}
	}

	test("a renewal that extends the protection is kept although its own seal is already due") {
		val dir = File(tmp, "reaches-further").also { it.mkdirs() }
		val target = File(dir, "aging-lta.pdf")
		crl = pki.buildCrl(thisUpdate = Date(System.currentTimeMillis()), nextUpdate = Date(now + 3650 * day))
		val original = sealedBy(expiringTsa.url)
		target.writeBytes(original)

		val result = runBatchOver(dir, jobName = "reaches-further", tsaUrl = laterExpiringTsa.url).shouldNotBeNull()

		result.renewed shouldBe 1
		result.errors shouldBe 0
		val status = result.jobs.single().files.single()
		status.reason shouldBe RenewalReason.TIMESTAMP_EXPIRING
		status.warnings.single { it.contains("is itself due for renewal") } shouldContain laterExpiringTsa.url
		target.readBytes() shouldNotBe original
		levelOf(target) shouldBe SignatureLevel.PADES_BASELINE_LTA
		archivingRepository.needsArchivalRenewal(target.absolutePath).shouldBeRight()
			.dueAt shouldBe laterExpiringTsaLeaf.certificate.notAfter.toKotlinInstant()
	}

	test("a timestamp server that refuses connections is classified as unreachable, not as a generic failure") {
		val dead = "http://127.0.0.1:1/tsa"

		val error = archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = signBaselineT(validEntry, configWith(tsa.url)),
				inputName = "input.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LTA,
				resolvedConfig = resolved(configWith(dead, allowExpired = true)),
			)
		).leftOrNull().shouldNotBeNull()

		error.shouldBeInstanceOf<ArchivingError.TimestampFailed>()
		error.kind shouldBe TimestampFailureKind.UNREACHABLE
	}

	test("a dead timestamp server is dialled only until the breaker trips, on real documents") {
		val dir = File(tmp, "dead-tsa").also { it.mkdirs() }
		val dead = "http://127.0.0.1:1/tsa"
		val documents = (1..RenewBatchUseCase.TSA_FAILURE_LIMIT + 2).map { index ->
			File(dir, "doc-$index.pdf").also { it.writeBytes(signBaselineT(validEntry, configWith(tsa.url))) }
		}

		val job = RenewalJob(
			name = "dead",
			globs = listOf(dir.absolutePath.replace('\\', '/') + "/*.pdf"),
			backupRetention = 0,
		)
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = configWith(dead, allowExpired = true),
			renewalJobs = mapOf("dead" to job),
		)
		val result = batch().shouldNotBeNull()

		result.errors shouldBe documents.size
		result.renewed shouldBe 0
		val messages = result.jobs.single().files.map { it.message.orEmpty() }
		messages.count { it.contains("stopped calling it") } shouldBe 2
		documents.forEach { levelOf(it) shouldBe SignatureLevel.PADES_BASELINE_T }
	}
})

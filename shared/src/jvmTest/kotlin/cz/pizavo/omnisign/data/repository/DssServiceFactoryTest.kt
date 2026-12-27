package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.job.DownloadInfoRecord
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.model.tsl.LOTLInfo
import eu.europa.esig.dss.model.tsl.TLInfo
import eu.europa.esig.dss.model.tsl.TLParsingInfoRecord
import eu.europa.esig.dss.model.tsl.TLValidationJobSummary
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.validation.job.sync.SynchronizationStrategy
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AccessDescription
import org.bouncycastle.asn1.x509.AuthorityInformationAccess
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.slf4j.LoggerFactory
import java.io.File
import java.net.InetSocketAddress
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.path.Path
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * Verifies [DssServiceFactory] builds TSP sources, certificate verifiers,
 * and PDF object factories with expected configuration wiring.
 *
 * The timestamp source tests send a request to an HTTP server on the loopback interface, which asks for
 * a login and records the one it gets.
 *
 * The AIA tests ask each verifier's AIA source for the issuer of a certificate that points to a file
 * or to an HTTP server on the loopback interface, which stands in for any internal address.
 *
 * The trusted-list warning tests hand [DssServiceFactory.collectTlWarnings] a mocked job summary and
 * a strategy that keeps out the lists they name, as one does whose signature could not be verified,
 * and the download tests hand [DssServiceFactory.downloadedAnySource] and
 * [DssServiceFactory.undownloadedListHosts] such a summary.
 *
 * The trust anchor tests check that turning revocation checking off, or building without a config,
 * leaves out only the revocation sources. A custom list whose signing certificate cannot be read
 * stands for a configured list: its warning shows the list was composed, without reaching the
 * network or the trusted-list cache.
 */
class DssServiceFactoryTest : FunSpec({
	
	val credentialStore: CredentialStore = mockk(relaxed = true)
	val factory = DssServiceFactory(credentialStore)
	
	/** Run [block] and return the warnings [DssServiceFactory] logged meanwhile. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(DssServiceFactory::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}
	
	fun minimalConfig(checkRevocation: Boolean = true) = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(),
		crl = CrlConfig(),
		validation = ValidationConfig(checkRevocation = checkRevocation, useEuLotl = false),
	)
	
	val tsaLogins = CopyOnWriteArrayList<String?>()
	val loginTsa = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/tsa") { exchange ->
			tsaLogins += exchange.requestHeaders.getFirst("Authorization")
			exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"TSA\"")
			exchange.sendResponseHeaders(401, -1)
			exchange.close()
		}
		start()
	}
	val loginTsaUrl = "http://127.0.0.1:${loginTsa.address.port}/tsa"
	afterSpec { loginTsa.stop(0) }
	
	/**
	 * The logins that the timestamp source of [config] sends to [loginTsa], which asks each request for one and refuses
	 * every login. The first request carries none, and one that has a login is sent again with it.
	 */
	fun loginsSentBy(config: TimestampServerConfig, store: CredentialStore): List<String?> {
		tsaLogins.clear()
		shouldThrow<DSSException> {
			DssServiceFactory(store).buildTspSource(config).getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
		}
		return tsaLogins.toList()
	}
	
	/** The `Authorization` header that sends the timestamp server the username `user` and [password]. */
	fun basicLogin(password: String) = "Basic " + Base64.encode("user:$password".toByteArray())
	
	test("buildTspSource creates a source that asks the configured URL, without a login when it has none") {
		val store: CredentialStore = mockk()
		
		loginsSentBy(TimestampServerConfig(url = loginTsaUrl), store) shouldBe listOf(null)
		
		verify(exactly = 0) { store.getPassword(any(), any()) }
	}
	
	test("buildTspSource sends the runtime password and leaves the one in the credential store alone") {
		val store: CredentialStore = mockk { every { getPassword(any(), any()) } returns Sensitive("stored") }
		val config = TimestampServerConfig(
			url = loginTsaUrl,
			username = "user",
			credentialKey = "mykey",
			runtimePassword = Sensitive("runtime"),
		)
		
		loginsSentBy(config, store) shouldBe listOf(null, basicLogin("runtime"))
		
		verify(exactly = 0) { store.getPassword(any(), any()) }
	}
	
	test("buildTspSource sends the password saved under the credential key when there is no runtime password") {
		val store: CredentialStore = mockk {
			every { getPassword("omnisign-tsa", "mykey") } returns Sensitive("stored-pw")
		}
		val config = TimestampServerConfig(url = loginTsaUrl, username = "user", credentialKey = "mykey")
		
		loginsSentBy(config, store) shouldBe listOf(null, basicLogin("stored-pw"))
		
		verify(exactly = 1) { store.getPassword("omnisign-tsa", "mykey") }
	}
	
	test("buildTspSource warns once per key when the saved TSA password cannot be found") {
		val store: CredentialStore = mockk {
			every { getPassword("omnisign-tsa", "tsa-user") } returns null
			every { isPersistent } returns false
		}
		val freshFactory = DssServiceFactory(store)
		val tsConfig = TimestampServerConfig(
			url = "http://tsa.example.com",
			username = "tsa-user",
			credentialKey = "tsa-user",
		)
		
		val warnings = warningsLoggedDuring {
			freshFactory.buildTspSource(tsConfig)
			freshFactory.buildTspSource(tsConfig)
		}
		
		warnings.shouldHaveSize(1)
		warnings.single() shouldContain "'tsa-user'"
		warnings.single() shouldContain "No keyring service was found"
	}
	
	test("buildTspSource does not warn when the saved TSA password is found") {
		val store: CredentialStore = mockk {
			every { getPassword("omnisign-tsa", "tsa-user") } returns Sensitive("stored-pw")
		}
		
		val warnings = warningsLoggedDuring {
			DssServiceFactory(store).buildTspSource(
				TimestampServerConfig(url = "http://tsa.example.com", username = "tsa-user", credentialKey = "tsa-user")
			)
		}
		
		warnings.shouldBeEmpty()
	}
	
	test("applyTimestampHashAlgorithm sets every hash algorithm on each timestamp the parameters can ask for") {
		for (hash in HashAlgorithm.entries) {
			val parameters = PAdESSignatureParameters()
			factory.applyTimestampHashAlgorithm(parameters, hash)
			
			val expected = DigestAlgorithm.forName(hash.dssName)
			withClue(hash) {
				parameters.signatureTimestampParameters.digestAlgorithm shouldBe expected
				parameters.archiveTimestampParameters.digestAlgorithm shouldBe expected
				parameters.contentTimestampParameters.digestAlgorithm shouldBe expected
			}
		}
	}
	
	test("signing verifier with null config returns lenient verifier with suppressed alerts") {
		val result = factory.buildSigningCertificateVerifier(null)
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.verifier.alertOnUncoveredPOE shouldBe null
		result.verifier.alertOnInvalidTimestamp shouldBe null
		result.verifier.alertOnNoRevocationAfterBestSignatureTime shouldBe null
		result.verifier.alertOnRevokedCertificate shouldBe null
		result.tlWarnings.shouldBeEmpty()
	}
	
	test("signing verifier with revocation disabled returns suppressed alerts") {
		val result = factory.buildSigningCertificateVerifier(minimalConfig(checkRevocation = false))
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.tlWarnings.shouldBeEmpty()
	}
	
	test("signing verifier with revocation enabled returns wired verifier") {
		val result = factory.buildSigningCertificateVerifier(minimalConfig(checkRevocation = true))
		result.verifier.aiaSource shouldNotBe null
		result.verifier.ocspSource shouldNotBe null
		result.verifier.crlSource shouldNotBe null
		result.verifier.isCheckRevocationForUntrustedChains shouldBe false
	}
	
	test("signing verifier suppresses missing-revocation and fresh-revocation alerts") {
		val result = factory.buildSigningCertificateVerifier(minimalConfig(checkRevocation = true))
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.verifier.alertOnNoRevocationAfterBestSignatureTime shouldBe null
	}
	
	test("signing verifier keeps actionable alerts active") {
		val statusAlert = CollectingStatusAlert()
		val result = factory.buildSigningCertificateVerifier(minimalConfig()) { statusAlert }
		result.verifier.alertOnUncoveredPOE shouldBe statusAlert
		result.verifier.alertOnInvalidTimestamp shouldBe statusAlert
		result.verifier.alertOnRevokedCertificate shouldBe statusAlert
	}
	
	test("signing verifier keeps the expired-certificate alert by default") {
		val result = factory.buildSigningCertificateVerifier(minimalConfig())
		result.verifier.alertOnExpiredCertificate shouldNotBe null
	}

	test("signing verifier disables the expired-certificate alert when allowed") {
		val config = minimalConfig().copy(
			validation = minimalConfig().validation.copy(allowExpiredCertificate = true),
		)
		val result = factory.buildSigningCertificateVerifier(config)
		result.verifier.alertOnExpiredCertificate shouldBe null
	}

	test("signing verifier disables the expired-certificate alert even with revocation off") {
		val config = minimalConfig(checkRevocation = false).copy(
			validation = ValidationConfig(checkRevocation = false, useEuLotl = false, allowExpiredCertificate = true),
		)
		val result = factory.buildSigningCertificateVerifier(config)
		result.verifier.alertOnExpiredCertificate shouldBe null
	}

	test("validation verifier silences the expired-certificate alert, which DSS defaults to throwing") {
		val config = minimalConfig().copy(
			validation = minimalConfig().validation.copy(allowExpiredCertificate = true),
		)
		val result = factory.buildValidationCertificateVerifier(config)
		result.verifier.alertOnExpiredCertificate shouldBe null
		result.verifier.alertOnNotYetValidCertificate shouldBe null
	}

	test("extend verifier reports missing revocation data, unlike the signing verifier") {
		val statusAlert = CollectingStatusAlert()
		val result = factory.buildExtendCertificateVerifier(minimalConfig(checkRevocation = true)) { statusAlert }
		result.verifier.alertOnMissingRevocationData shouldBe statusAlert
		result.verifier.alertOnNoRevocationAfterBestSignatureTime shouldBe statusAlert
	}

	test("extend verifier keeps the signing verifier's other alerts and wiring") {
		val statusAlert = CollectingStatusAlert()
		val result = factory.buildExtendCertificateVerifier(minimalConfig(checkRevocation = true)) { statusAlert }
		result.verifier.alertOnUncoveredPOE shouldBe statusAlert
		result.verifier.alertOnInvalidTimestamp shouldBe statusAlert
		result.verifier.alertOnRevokedCertificate shouldBe statusAlert
		result.verifier.aiaSource shouldNotBe null
		result.verifier.ocspSource shouldNotBe null
		result.verifier.crlSource shouldNotBe null
		result.verifier.isCheckRevocationForUntrustedChains shouldBe false
	}

	test("no verifier that signs or extends stops at a signature with a higher level, whatever the configuration") {
		listOf(null, minimalConfig(checkRevocation = false), minimalConfig(checkRevocation = true)).forEach { config ->
			listOf(factory.buildSigningCertificateVerifier(config), factory.buildExtendCertificateVerifier(config))
				.forEach {
					it.verifier.augmentationAlertOnHigherSignatureLevel
						.shouldBeInstanceOf<EmbeddedEvidenceRecordAlert>()
				}
		}
	}

	test("extend verifier with revocation disabled suppresses every alert") {
		val result = factory.buildExtendCertificateVerifier(minimalConfig(checkRevocation = false))
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.verifier.alertOnNoRevocationAfterBestSignatureTime shouldBe null
		result.verifier.alertOnUncoveredPOE shouldBe null
		result.tlWarnings.shouldBeEmpty()
	}

	test("extend verifier with null config suppresses every alert") {
		val result = factory.buildExtendCertificateVerifier(null)
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.verifier.alertOnNoRevocationAfterBestSignatureTime shouldBe null
		result.tlWarnings.shouldBeEmpty()
	}

	test("extend verifier honours allowExpiredCertificate like the signing verifier") {
		val config = minimalConfig().copy(
			validation = minimalConfig().validation.copy(allowExpiredCertificate = true),
		)
		factory.buildExtendCertificateVerifier(config).verifier.alertOnExpiredCertificate shouldBe null
		factory.buildExtendCertificateVerifier(minimalConfig()).verifier.alertOnExpiredCertificate shouldNotBe null
	}

	test("validation verifier with null config returns suppressed alerts and empty warnings") {
		val result = factory.buildValidationCertificateVerifier(null)
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.tlWarnings.shouldBeEmpty()
	}
	
	test("validation verifier with revocation disabled returns suppressed alerts") {
		val result = factory.buildValidationCertificateVerifier(minimalConfig(checkRevocation = false))
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.tlWarnings.shouldBeEmpty()
	}
	
	test("validation verifier with revocation enabled but no TLs returns empty TL warnings") {
		val config = minimalConfig(checkRevocation = true).copy(
			validation = ValidationConfig(
				checkRevocation = true,
				useEuLotl = false,
				customTrustedLists = emptyList(),
			)
		)
		val result = factory.buildValidationCertificateVerifier(config)
		result.verifier.alertOnUncoveredPOE shouldNotBe null
		result.tlWarnings.shouldBeEmpty()
	}

	test("validation verifier fetches revocation data for trusted chains alone, whose addresses no document chooses") {
		val result = factory.buildValidationCertificateVerifier(minimalConfig(checkRevocation = true))
		result.verifier.isCheckRevocationForUntrustedChains shouldBe false
	}

	test("validation verifier reports only revocation coverage, leaving the report to say the rest") {
		val result = factory.buildValidationCertificateVerifier(minimalConfig(checkRevocation = true))
		result.verifier.alertOnUncoveredPOE shouldNotBe null
		result.verifier.alertOnNoRevocationAfterBestSignatureTime shouldNotBe null
		result.verifier.alertOnMissingRevocationData shouldBe null
		result.verifier.alertOnInvalidTimestamp shouldBe null
		result.verifier.alertOnRevokedCertificate shouldBe null
	}
	
	test("buildPdfObjectFactory returns a non-null PdfBox factory") {
		factory.buildPdfObjectFactory().shouldNotBeNull()
	}
	
	test("the trusted-list cache is under an absolute LOCALAPPDATA on Windows, and the home directory otherwise") {
		val home = tempdir().absolutePath
		val localAppData = tempdir().absolutePath

		DssServiceFactory.tlCacheDir("Windows 11", home) { if (it == "LOCALAPPDATA") localAppData else null } shouldBe
			Path(localAppData, "omnisign", "tl-cache").toFile()
		listOf(null, "", " ", "relative").forEach { value ->
			withClue("LOCALAPPDATA=$value") {
				DssServiceFactory.tlCacheDir("Windows 11", home) { if (it == "LOCALAPPDATA") value else null } shouldBe
					Path(home, "AppData", "Local", "omnisign", "tl-cache").toFile()
			}
		}
	}
	
	test("the trusted-list cache is under an absolute XDG_CACHE_HOME on Linux, and ~/.cache otherwise") {
		val home = tempdir().absolutePath
		val cacheHome = tempdir().absolutePath

		DssServiceFactory.tlCacheDir("Linux", home) { if (it == "XDG_CACHE_HOME") cacheHome else null } shouldBe
			Path(cacheHome, "omnisign", "tl-cache").toFile()
		listOf(null, "", " ", "relative").forEach { value ->
			withClue("XDG_CACHE_HOME=$value") {
				DssServiceFactory.tlCacheDir("Linux", home) { if (it == "XDG_CACHE_HOME") value else null } shouldBe
					Path(home, ".cache", "omnisign", "tl-cache").toFile()
			}
		}
	}
	
	test("the trusted-list cache on macOS is in the home directory's caches, whatever the environment holds") {
		val home = tempdir().absolutePath
		val elsewhere = tempdir().absolutePath

		DssServiceFactory.tlCacheDir("Mac OS X", home) { elsewhere } shouldBe
			Path(home, "Library", "Caches", "omnisign", "tl-cache").toFile()
	}
	
	test("EU LOTL URL points to the EC trusted list endpoint") {
		DssServiceFactory.EU_LOTL_URL shouldContain "ec.europa.eu"
		DssServiceFactory.EU_LOTL_URL shouldContain "lotl"
	}
	
	test("signing verifier with direct anchors has wired trusted source") {
		val selfSigned = generateSelfSignedCert()
		val anchor = cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor(
			fingerprint = "sha256-test",
			type = TrustedCertificateType.ANY,
			der = selfSigned.encoded,
		)
		val config = minimalConfig().copy(validation = ValidationConfig(useEuLotl = false))
		val result = factory.buildSigningCertificateVerifier(config, directAnchors = listOf(anchor))
		result.verifier.trustedCertSources.shouldNotBeNull()
		result.verifier.trustedCertSources.numberOfCertificates shouldBe 1
	}

	/** A directly-trusted certificate, as the trust store resolves one. */
	fun directAnchor() = ResolvedTrustAnchor(
		fingerprint = "sha256-direct",
		type = TrustedCertificateType.ANY,
		der = generateSelfSignedCert().encoded,
	)

	/** The signing, extension and validation verifiers built for [config] and [anchors], by name. */
	fun chainVerifiers(
		config: ResolvedConfig?,
		anchors: List<ResolvedTrustAnchor> = emptyList(),
	): Map<String, CertificateVerifierResult> = mapOf(
		"signing" to factory.buildSigningCertificateVerifier(config, anchors),
		"extension" to factory.buildExtendCertificateVerifier(config, anchors),
		"validation" to factory.buildValidationCertificateVerifier(config, anchors),
	)

	test("with revocation checking off, the verifiers keep the directly-trusted certificates and fetch no revocation data") {
		chainVerifiers(minimalConfig(checkRevocation = false), listOf(directAnchor())).forEach { (name, result) ->
			withClue(name) {
				result.verifier.trustedCertSources.numberOfCertificates shouldBe 1
				result.verifier.ocspSource shouldBe null
				result.verifier.crlSource shouldBe null
			}
		}
	}

	test("without a config, the verifiers keep the directly-trusted certificates and fetch no revocation data") {
		chainVerifiers(null, listOf(directAnchor())).forEach { (name, result) ->
			withClue(name) {
				result.verifier.trustedCertSources.numberOfCertificates shouldBe 1
				result.verifier.ocspSource shouldBe null
				result.verifier.crlSource shouldBe null
				result.tlWarnings.shouldBeEmpty()
			}
		}
	}

	test("with revocation checking off, the verifiers still load the configured trusted lists") {
		val missing = File(tempdir(), "missing.cer").path
		val config = minimalConfig(checkRevocation = false).copy(
			validation = ValidationConfig(
				checkRevocation = false,
				useEuLotl = false,
				customTrustedLists = listOf(
					CustomTrustedListConfig(
						name = "broken-tl",
						source = "https://tl.omnisign.test/tl.xml",
						signingCertPath = missing,
					),
				),
			),
		)

		chainVerifiers(config).forEach { (name, result) ->
			withClue(name) {
				result.tlWarnings shouldBe listOf(
					LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE, "broken-tl", missing)
				)
			}
		}
	}

	val issuerDer = generateSelfSignedCert().encoded
	val issuerRequests = AtomicInteger()
	val missingIssuerRequests = CopyOnWriteArrayList<String>()
	val issuerServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/issuer.cer") { exchange ->
			issuerRequests.incrementAndGet()
			exchange.sendResponseHeaders(200, issuerDer.size.toLong())
			exchange.responseBody.use { it.write(issuerDer) }
		}
		createContext("/missing/") { exchange ->
			missingIssuerRequests += "${exchange.requestURI}"
			exchange.sendResponseHeaders(404, -1)
			exchange.close()
		}
		start()
	}
	val loopbackIssuerUrl = "http://127.0.0.1:${issuerServer.address.port}/issuer.cer"
	afterSpec { issuerServer.stop(0) }

	/** Every kind of verifier [factory] builds, by a name for the test titles. */
	fun everyVerifier(factory: DssServiceFactory): Map<String, CommonCertificateVerifier> = mapOf(
		"signing" to factory.buildSigningCertificateVerifier(minimalConfig()).verifier,
		"signing without a config" to factory.buildSigningCertificateVerifier(null).verifier,
		"extension without revocation" to
			factory.buildExtendCertificateVerifier(minimalConfig(checkRevocation = false)).verifier,
		"validation" to factory.buildValidationCertificateVerifier(minimalConfig()).verifier,
		"validation without revocation" to
			factory.buildValidationCertificateVerifier(minimalConfig(checkRevocation = false)).verifier,
		"validation without a config" to factory.buildValidationCertificateVerifier(null).verifier,
		"level inspection" to factory.buildLevelInspectionVerifier(minimalConfig()).verifier,
		"level inspection without a config" to factory.buildLevelInspectionVerifier(null).verifier,
	)

	test("no verifier follows a file URL to an issuer") {
		val issuerFile = tempfile(suffix = ".cer").apply { writeBytes(issuerDer) }
		val leaf = certificateWithCaIssuers(issuerFile.toURI().toString())

		everyVerifier(DssServiceFactory(credentialStore, aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = true)))
			.forEach { (name, verifier) ->
				withClue(name) { verifier.aiaSource.getCertificatesByAIA(leaf).shouldBeEmpty() }
			}
	}

	test("no verifier downloads an issuer from an internal address by default") {
		val leaf = certificateWithCaIssuers(loopbackIssuerUrl)
		val before = issuerRequests.get()

		everyVerifier(DssServiceFactory(credentialStore)).forEach { (name, verifier) ->
			withClue(name) { verifier.aiaSource.getCertificatesByAIA(leaf).shouldBeEmpty() }
		}
		issuerRequests.get() shouldBe before
	}

	test("every verifier downloads an issuer from an internal address when the policy allows it") {
		val leaf = certificateWithCaIssuers(loopbackIssuerUrl)

		everyVerifier(DssServiceFactory(credentialStore, aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = true)))
			.forEach { (name, verifier) ->
				withClue(name) { verifier.aiaSource.getCertificatesByAIA(leaf) shouldHaveSize 1 }
			}
	}

	test("every verifier asks only the first addresses of a certificate, and does so anew in each operation") {
		val server = "http://127.0.0.1:${issuerServer.address.port}"
		val leaf = certificateWithCaIssuers(*Array(7) { "$server/missing/$it.cer" })

		everyVerifier(DssServiceFactory(credentialStore, aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = true)))
			.forEach { (name, verifier) ->
				missingIssuerRequests.clear()
				withClue(name) {
					repeat(2) { verifier.aiaSource.getCertificatesByAIA(leaf).shouldBeEmpty() }
					missingIssuerRequests shouldContainExactly List(5) { "/missing/$it.cer" }
				}
			}
	}

	test("the search for the issuers of timestamp servers asks at most twenty addresses of its own") {
		val server = "http://127.0.0.1:${issuerServer.address.port}"
		val allowing = DssServiceFactory(credentialStore, aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = true))
		val verifier = allowing.buildLevelInspectionVerifier(minimalConfig()).verifier
		val search = allowing.buildSearchAiaSource(minimalConfig())
		missingIssuerRequests.clear()

		repeat(25) { search.getCertificatesByAIA(certificateWithCaIssuers("$server/missing/$it.cer")).shouldBeEmpty() }

		missingIssuerRequests shouldContainExactly List(20) { "/missing/$it.cer" }
		val leaf = certificateWithCaIssuers(loopbackIssuerUrl)
		search.getCertificatesByAIA(leaf).shouldBeEmpty()
		listOf(verifier.aiaSource, allowing.buildSearchAiaSource(minimalConfig())).forEach {
			it.getCertificatesByAIA(leaf) shouldHaveSize 1
		}
	}

	test("the search for the issuers of timestamp servers asks no internal address by default") {
		val before = issuerRequests.get()

		DssServiceFactory(credentialStore).buildSearchAiaSource(minimalConfig())
			.getCertificatesByAIA(certificateWithCaIssuers(loopbackIssuerUrl)).shouldBeEmpty()

		issuerRequests.get() shouldBe before
	}

	/** A download record of a list that was [downloaded], or that could not be. */
	fun downloadRecord(downloaded: Boolean): DownloadInfoRecord = mockk {
		every { isError } returns !downloaded
		every { isResultExist } returns downloaded
	}

	/** A record of a list that DSS [read] as a trusted list, or could not. */
	fun parsingRecord(read: Boolean): TLParsingInfoRecord = mockk { every { isResultExist } returns read }

	/**
	 * A trusted list at [address] that was [downloaded], or that could not be, and whose content DSS [read] as
	 * a trusted list, or could not, or has not tried to read when that is `null`.
	 */
	fun trustedList(address: String, downloaded: Boolean = true, read: Boolean? = true): TLInfo {
		val record = downloadRecord(downloaded)
		val content = read?.let { parsingRecord(it) }
		return mockk {
			every { url } returns address
			every { downloadCacheInfo } returns record
			every { parsingCacheInfo } returns content
		}
	}

	/**
	 * A list of trusted lists at [address] that points to [members], was [downloaded], or could not be, and whose
	 * content DSS [read], or could not.
	 */
	fun listOfTrustedLists(
		address: String,
		vararg members: TLInfo,
		downloaded: Boolean = true,
		read: Boolean = true,
	): LOTLInfo {
		val record = downloadRecord(downloaded)
		val content = parsingRecord(read)
		return mockk {
			every { url } returns address
			every { downloadCacheInfo } returns record
			every { parsingCacheInfo } returns content
			every { tlInfos } returns members.toList()
		}
	}

	/** A job summary of [lotls] and of the standalone lists [others]. */
	fun summaryOf(lotls: List<LOTLInfo>, others: List<TLInfo>): TLValidationJobSummary = mockk {
		every { lotlInfos } returns lotls
		every { otherTLInfos } returns others
	}

	/** A strategy that keeps out the lists at [rejected], as it keeps out one whose signature could not be verified. */
	fun rejecting(vararg rejected: String) = object : SynchronizationStrategy<TLInfo, LOTLInfo> {
		override fun canBeSynchronized(document: TLInfo): Boolean = document.url !in rejected

		override fun canBeSynchronized(documentList: LOTLInfo): Boolean = documentList.url !in rejected
	}

	test("downloadedAnySource tells a refresh that downloaded a list it was given from one that downloaded none") {
		val offline = trustedList("https://offline.omnisign.test/tl.xml", downloaded = false)
		val lotlWithUnreachableMember = listOfTrustedLists(
			"https://lotl.omnisign.test/lotl.xml",
			trustedList("https://unreachable.omnisign.test/tl.xml", downloaded = false),
		)

		DssServiceFactory.downloadedAnySource(
			summaryOf(listOf(listOfTrustedLists("https://lotl.omnisign.test/lotl.xml", downloaded = false)), listOf(offline))
		) shouldBe false
		DssServiceFactory.downloadedAnySource(
			summaryOf(listOf(lotlWithUnreachableMember), listOf(offline))
		) shouldBe true
		DssServiceFactory.downloadedAnySource(
			summaryOf(emptyList(), listOf(offline, trustedList("https://sound.omnisign.test/tl.xml")))
		) shouldBe true
	}

	test("downloadedAnySource does not count the lists a list of trusted lists that could not be downloaded points to") {
		val unreachableLotl = listOfTrustedLists(
			"https://lotl.omnisign.test/lotl.xml",
			trustedList("https://member.omnisign.test/tl.xml"),
			downloaded = false,
		)

		DssServiceFactory.downloadedAnySource(summaryOf(listOf(unreachableLotl), emptyList())) shouldBe false
	}

	test("collectTlWarnings names a list of trusted lists and its lists that could not be downloaded") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://member.omnisign.test/tl.xml"),
					trustedList("https://unreachable.omnisign.test/tl.xml", downloaded = false),
					downloaded = false,
				),
			),
			others = emptyList(),
		)

		DssServiceFactory.collectTlWarnings(summary, rejecting()) shouldBe listOf(
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE,
				"2 trusted lists",
				"lotl.omnisign.test, unreachable.omnisign.test",
			),
		)
	}

	test("collectTlWarnings names a list by its host, or by its URL without the credentials when none can be read") {
		val twoAts = "https://user:se@cret@tl.omnisign.test/tl.xml"
		val space = "https://tl.omnisign.test/a list.xml?token=secret"
		val slash = "https://AAAA/ZZZZ==@tl.omnisign.test/tl.xml"
		val summary = summaryOf(
			lotls = emptyList(),
			others = listOf(
				trustedList(twoAts, downloaded = false),
				trustedList(slash, downloaded = false),
				trustedList(space, read = false),
			),
		)

		DssServiceFactory.collectTlWarnings(summary, rejecting()) shouldBe listOf(
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE,
				"2 trusted lists",
				"tl.omnisign.test, https://...",
			),
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,
				"1 trusted list",
				"https://tl.omnisign.test/a list.xml?...",
			),
		)
		DssServiceFactory.undownloadedListHosts(summary, rejecting()) shouldBe
			listOf("tl.omnisign.test", "https://...")
	}

	test("collectTlWarnings tells the lists that could not be downloaded from those whose signature could not be verified") {
		val summary = summaryOf(
			lotls = emptyList(),
			others = listOf(
				trustedList("https://offline.omnisign.test/tl.xml", downloaded = false),
				trustedList("https://forged.omnisign.test/tl.xml"),
				trustedList("https://sound.omnisign.test/tl.xml"),
			),
		)

		DssServiceFactory.collectTlWarnings(summary, rejecting("https://forged.omnisign.test/tl.xml")) shouldBe listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "1 trusted list", "offline.omnisign.test"),
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED, "1 trusted list", "forged.omnisign.test"),
		)
	}

	test("collectTlWarnings names a list of trusted lists that is kept out alone, not the lists it points to") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://member.omnisign.test/tl.xml"),
					trustedList("https://unreachable.omnisign.test/tl.xml", downloaded = false),
				),
			),
			others = emptyList(),
		)

		DssServiceFactory.collectTlWarnings(summary, rejecting("https://lotl.omnisign.test/lotl.xml")) shouldBe listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED, "1 trusted list", "lotl.omnisign.test"),
		)
	}

	test("collectTlWarnings names the lists a list of trusted lists in use points to that are kept out") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://forged-a.omnisign.test/tl.xml"),
					trustedList("https://forged-b.omnisign.test/tl.xml"),
					trustedList("https://sound.omnisign.test/tl.xml"),
				),
			),
			others = emptyList(),
		)

		val rejected = rejecting("https://forged-a.omnisign.test/tl.xml", "https://forged-b.omnisign.test/tl.xml")
		DssServiceFactory.collectTlWarnings(summary, rejected) shouldBe listOf(
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,
				"2 trusted lists",
				"forged-a.omnisign.test, forged-b.omnisign.test",
			),
		)
	}

	test("collectTlWarnings names the lists in use whose content could not be read, and no other for that reason") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://garbled-member.omnisign.test/tl.xml", read = false),
					trustedList("https://sound-member.omnisign.test/tl.xml"),
				),
				listOfTrustedLists("https://garbled-lotl.omnisign.test/lotl.xml", read = false),
			),
			others = listOf(
				trustedList("https://garbled.omnisign.test/tl.xml", read = false),
				trustedList("https://unread.omnisign.test/tl.xml", read = null),
				trustedList("https://offline.omnisign.test/tl.xml", downloaded = false, read = false),
				trustedList("https://forged.omnisign.test/tl.xml", read = false),
				trustedList("https://sound.omnisign.test/tl.xml"),
			),
		)

		DssServiceFactory.collectTlWarnings(summary, rejecting("https://forged.omnisign.test/tl.xml")) shouldBe listOf(
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE,
				"1 trusted list",
				"offline.omnisign.test",
			),
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,
				"1 trusted list",
				"forged.omnisign.test",
			),
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,
				"4 trusted lists",
				"garbled-lotl.omnisign.test, garbled-member.omnisign.test, garbled.omnisign.test, unread.omnisign.test",
			),
		)
	}

	test("undownloadedListHosts names the lists a list of trusted lists in use points to that could not be downloaded") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://member.omnisign.test/tl.xml"),
					trustedList("https://unreachable.omnisign.test/tl.xml", downloaded = false),
				),
			),
			others = listOf(trustedList("https://offline.omnisign.test/tl.xml", downloaded = false)),
		)

		DssServiceFactory.undownloadedListHosts(summary, rejecting()) shouldBe
			listOf("unreachable.omnisign.test", "offline.omnisign.test")
	}

	test("undownloadedListHosts names a list of trusted lists that could not be downloaded, then its lists") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://unreachable.omnisign.test/tl.xml", downloaded = false),
					downloaded = false,
				),
			),
			others = emptyList(),
		)

		DssServiceFactory.undownloadedListHosts(summary, rejecting()) shouldBe
			listOf("lotl.omnisign.test", "unreachable.omnisign.test")
	}

	test("undownloadedListHosts leaves out the lists a list of trusted lists that is kept out points to") {
		val summary = summaryOf(
			lotls = listOf(
				listOfTrustedLists(
					"https://lotl.omnisign.test/lotl.xml",
					trustedList("https://unreachable.omnisign.test/tl.xml", downloaded = false),
				),
			),
			others = emptyList(),
		)

		val keptOut = rejecting("https://lotl.omnisign.test/lotl.xml")
		DssServiceFactory.undownloadedListHosts(summary, keptOut).shouldBeEmpty()
	}
}) {
	companion object {
		/**
		 * Generate a self-signed X.509 certificate for testing purposes.
		 */
		fun generateSelfSignedCert(): java.security.cert.X509Certificate {
			val keyPairGen = java.security.KeyPairGenerator.getInstance("RSA")
			keyPairGen.initialize(2048)
			val keyPair = keyPairGen.generateKeyPair()
			
			val subject = org.bouncycastle.asn1.x500.X500Name("CN=Test")
			val serial = java.math.BigInteger.valueOf(System.currentTimeMillis())
			val now = Clock.System.now()
			val notBefore = Date.from(now.toJavaInstant())
			val notAfter = Date.from((now + 365.days).toJavaInstant())
			
			val builder = org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
				subject, serial, notBefore, notAfter, subject, keyPair.public
			)
			val signer = org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256WithRSA")
				.build(keyPair.private)
			val holder = builder.build(signer)
			
			return org.bouncycastle.cert.jcajce.JcaX509CertificateConverter()
				.getCertificate(holder)
		}

		/**
		 * A certificate whose issuer is nowhere to be found, with an Authority Information Access
		 * extension pointing DSS to [caIssuerUrls] for it.
		 */
		fun certificateWithCaIssuers(vararg caIssuerUrls: String): CertificateToken {
			val keyPair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
			val now = Clock.System.now()
			val builder = org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
				X500Name("CN=Missing Issuer"),
				java.math.BigInteger.valueOf(System.nanoTime()),
				Date.from(now.toJavaInstant()),
				Date.from((now + 365.days).toJavaInstant()),
				X500Name("CN=Leaf"),
				keyPair.public,
			).addExtension(
				Extension.authorityInfoAccess,
				false,
				AuthorityInformationAccess(
					caIssuerUrls.map { url ->
						AccessDescription(
							AccessDescription.id_ad_caIssuers,
							GeneralName(GeneralName.uniformResourceIdentifier, url),
						)
					}.toTypedArray()
				),
			)
			val signer = org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256WithRSA")
				.build(keyPair.private)
			return CertificateToken(
				org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(builder.build(signer))
			)
		}
	}
}


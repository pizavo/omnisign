package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.service.TrustedListCompiler
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.enumerations.SignaturePackaging
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.SignatureValue
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.tsl.job.TLValidationJob
import eu.europa.esig.dss.tsl.source.LOTLSource
import eu.europa.esig.dss.tsl.source.TLSource
import eu.europa.esig.dss.xades.XAdESSignatureParameters
import eu.europa.esig.dss.xades.signature.XAdESService
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.inspectors.forAtLeastOne
import io.kotest.inspectors.forOne
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaInstant
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel

/**
 * Verifies the network-free invariants of [TrustedSourceRegistry]: the
 * direct-trusted-anchor composition contract, per-call isolation (no trust
 * bleed between configurations sharing one registry), and that the warmup /
 * refresh / shutdown entry points are safe no-ops — recording neither success
 * nor failure on the refresh signal — when no trusted lists are configured. The
 * EU LOTL itself is not loaded, as that needs network access; where a test needs a
 * source of several lists, as the EU LOTL's is, two lists of its own stand in for
 * those the EU LOTL points to.
 *
 * It also verifies that a custom list whose signing certificate cannot be read fails on its own:
 * composition goes on with the other sources and says why, warm-up and both refreshes count the
 * list as failed instead of throwing, and the reason is logged. No job is built for such a list, so
 * these tests reach neither the network nor the trusted-list cache.
 *
 * It verifies that the reason a source could not be refreshed, be it the answer of a server, the cache, the
 * signature, the content or the signing certificate, is logged in one line at WARN once for each refresh that
 * fails, is what the hard refresh returns with the list's name, and holds no credentials. The warm-up that
 * precedes a manual hard refresh logs it at DEBUG, so the log says it once.
 *
 * It verifies that a custom list configured with a signing certificate supplies trust only while
 * its signature verifies against that certificate, that the warning and the log say so when it
 * does not, and that a list configured without one is used whatever its signature, unless its content
 * is no trusted list at all, which the warning and the log say too. Such content does not take the place of
 * a trusted list downloaded before, whose copy goes on supplying its trust, at a later start too, while the
 * list is reported as not refreshed. A list left out
 * supplies trust again once the reason is gone, even when its copy has not changed, and after a hard
 * refresh the scheduled refresh carries on from the copies the hard refresh loaded, reading them
 * from the cache again. A hard refresh that downloads no list keeps the job that loaded the list;
 * the test tells that job from the hard refresh's own by the signing certificate each read when it
 * was built. Content that is no trusted list is not cached either where no list was downloaded before, so
 * a start or a scheduled refresh soon afterwards asks the address again.
 *
 * Last, it verifies how a list is loaded from the cache: a copy older than the refresh
 * interval is replaced when its source can be read and still served, with a warning, when it
 * cannot. A younger copy of a list downloaded from the network, as the lists standing in for the
 * EU LOTL's are, is served without reading the source until a scheduled refresh finds it older
 * than an interval lowered since, while a custom list kept in a local file is read again however
 * young its copy, at a start and at a scheduled refresh; an address is taken for a local file
 * unless it names a network protocol, in any case. Trust served from a copy that
 * could not be refreshed, at a start or by a scheduled refresh, counts as incomplete until a
 * refresh downloads the list, so the refresh scheduler tries again soon. A start, a scheduled refresh
 * or a hard refresh that cannot download a list reports it as not refreshed and leaves the time of
 * the last refresh as it was, though an older copy still supplies its trust, until a refresh downloads
 * it again; nor does a scheduled refresh count a list it downloaded but cannot verify. A hard refresh that cannot
 * download one of a source's lists while it downloads the others keeps the trust that list supplied,
 * from its cached copy, and says the list could not be refreshed. A start, a scheduled refresh or a
 * hard refresh that refreshes the EU LOTL's source but cannot download one of its lists names that
 * list as not downloaded without reporting a failure, a refresh that fails keeps naming it, and the
 * next refresh of the source that downloads it stops. One it downloads but cannot use is reported in the
 * same way, with the reason, and logged at WARN once, unless a manual refresh, which shows it, found it.
 * A warm-up lets go of the sources the
 * configuration no longer uses, the EU LOTL among them with the lists it named, and keeps those it
 * still uses without loading them again, and shutdown stops the refresh threads even once every
 * source has been let go of.
 *
 * And it verifies which addresses a list is read from: a custom list from any DSS can read, a file among them,
 * and over `http` also where the address has capital letters in its scheme or blanks around it, but a list of the EU
 * LOTL's never from a file. A list that is larger than DSS takes in counts as not refreshed, and its copy goes on
 * supplying its trust.
 *
 * These lists are compiled by [TrustedListCompiler], signed or left unsigned by the test, read from `file:` URLs,
 * or from a server on the loopback interface where they stand in for those of the EU LOTL or the test is about the
 * address, and cached in directories of the spec's own, so they reach no network either, and every registry that
 * loads one is shut down after its test.
 */
class TrustedSourceRegistryTest : FunSpec({

	val registry = TrustedSourceRegistry()

	fun configWith(validation: ValidationConfig) = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(),
		crl = CrlConfig(),
		validation = validation,
	)

	fun anchor(): ResolvedTrustAnchor =
		ResolvedTrustAnchor(
			fingerprint = "sha256-test",
			type = TrustedCertificateType.ANY,
			der = generateSelfSignedCert().encoded,
		)

	test("composeInto wires nothing and returns no warnings when no TL and no direct anchors") {
		val cv = CommonCertificateVerifier()
		val warnings = registry.composeInto(
			cv,
			configWith(ValidationConfig(useEuLotl = false))
		)
		warnings.shouldBeEmpty()
		cv.trustedCertSources.numberOfCertificates shouldBe 0
	}

	test("composeInto wires only direct trusted anchors and returns no TL warnings") {
		val cv = CommonCertificateVerifier()
		val warnings = registry.composeInto(
			cv,
			configWith(ValidationConfig(useEuLotl = false)),
			directAnchors = listOf(anchor()),
		)
		warnings.shouldBeEmpty()
		cv.trustedCertSources.numberOfCertificates shouldBe 1
	}

	test("composeInto keeps configurations isolated across one shared registry") {
		val cvA = CommonCertificateVerifier()
		registry.composeInto(
			cvA,
			configWith(ValidationConfig(useEuLotl = false)),
			directAnchors = listOf(anchor()),
		)

		val cvB = CommonCertificateVerifier()
		registry.composeInto(
			cvB,
			configWith(ValidationConfig(useEuLotl = false)),
			directAnchors = listOf(anchor(), anchor()),
		)

		cvA.trustedCertSources.numberOfCertificates shouldBe 1
		cvB.trustedCertSources.numberOfCertificates shouldBe 2
	}

	test("cacheExpirationMillis defaults to the shared TL cache expiration constant") {
		TrustedSourceRegistry().cacheExpirationMillis shouldBe DssServiceFactory.TL_CACHE_EXPIRATION_MS
	}

	test("warmUp, refreshAll, forceRefreshAll and shutdown are safe no-ops when no trusted lists are used") {
		registry.warmUp(useEuLotl = false, customTls = emptyList())
		registry.refreshAll()
		registry.forceRefreshAll()
		registry.shutdown()
	}

	test("refreshAll and forceRefreshAll stamp and report neither success nor failure when no sources are retained") {
		val signal = TrustedListRefreshSignal()
		val emptyRegistry = TrustedSourceRegistry(signal)

		emptyRegistry.warmUp(useEuLotl = false, customTls = emptyList())
		emptyRegistry.refreshAll()
		emptyRegistry.forceRefreshAll() shouldBe null

		signal.lastRefreshAt.value shouldBe null
		signal.lastFailure.value shouldBe null
	}

	test("health queries report no trust when no sources are retained") {
		val emptyRegistry = TrustedSourceRegistry()
		emptyRegistry.hasIncompleteTrust() shouldBe false
		emptyRegistry.euLotlTrustLoaded() shouldBe false
	}

	val certDir = tempdir()

	fun listWithSigningCert(path: String) = CustomTrustedListConfig(
		name = "broken-tl",
		source = "https://tl.omnisign.test/tl.xml",
		signingCertPath = path,
	)

	fun unreadableSigningCertWarning(path: String) =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE, "broken-tl", path)

	/** Run [block] and return every event the registry's logger emitted meanwhile, down to DEBUG. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.repository.TrustedSourceRegistry") as Logger
		val previousLevel = logbackLogger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		logbackLogger.level = Level.DEBUG
		try {
			block()
		} finally {
			logbackLogger.level = previousLevel
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.toList()
	}

	test("composeInto goes on without a list whose signing certificate is missing, and says why") {
		val missing = File(certDir, "missing.cer").path
		val cv = CommonCertificateVerifier()

		val warnings = TrustedSourceRegistry().composeInto(
			cv,
			configWith(ValidationConfig(useEuLotl = false, customTrustedLists = listOf(listWithSigningCert(missing)))),
			directAnchors = listOf(anchor()),
		)

		warnings shouldBe listOf(unreadableSigningCertWarning(missing))
		cv.trustedCertSources.numberOfCertificates shouldBe 1
	}

	test("a list without a name is called by its URL in the warning, without the credentials in it") {
		val missing = File(certDir, "missing.cer").path
		val unnamed = CustomTrustedListConfig(
			name = " ",
			source = "https://user:secret@tl.omnisign.test/tl.xml?token=secret",
			signingCertPath = missing,
		)

		TrustedSourceRegistry().composeInto(
			CommonCertificateVerifier(),
			configWith(ValidationConfig(useEuLotl = false, customTrustedLists = listOf(unnamed))),
		) shouldBe listOf(
			LocalizableText.of(
				MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE,
				"https://...@tl.omnisign.test/tl.xml?...",
				missing,
			),
		)
	}

	test("a signing certificate file that holds no certificate cannot be read either") {
		val notACertificate = File(certDir, "not-a-certificate.cer").apply { writeText("not a certificate") }.path

		val warnings = TrustedSourceRegistry().composeInto(
			CommonCertificateVerifier(),
			configWith(ValidationConfig(useEuLotl = false, customTrustedLists = listOf(listWithSigningCert(notACertificate)))),
		)

		warnings shouldBe listOf(unreadableSigningCertWarning(notACertificate))
	}

	test("warmUp reports a list whose signing certificate cannot be read as failed and takes no trust from it") {
		val signal = TrustedListRefreshSignal()
		val registry = TrustedSourceRegistry(signal)

		registry.warmUp(useEuLotl = false, customTls = listOf(listWithSigningCert(File(certDir, "missing.cer").path)))

		signal.lastFailure.value.shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe "broken-tl"
		signal.lastRefreshAt.value shouldBe null
		registry.hasIncompleteTrust() shouldBe true
	}

	test("the hard and the scheduled refresh count that list as failed instead of throwing") {
		val signal = TrustedListRefreshSignal()
		val registry = TrustedSourceRegistry(signal)
		registry.warmUp(useEuLotl = false, customTls = listOf(listWithSigningCert(File(certDir, "missing.cer").path)))

		registry.forceRefreshAll().shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe "broken-tl"
		registry.refreshAll()

		signal.lastRefreshAt.value shouldBe null
		registry.hasIncompleteTrust() shouldBe true
	}

	/** The lines among [events] that say why a source could not be refreshed. */
	fun failureLines(events: List<ILoggingEvent>): List<ILoggingEvent> =
		events.filter { it.formattedMessage.startsWith("Could not refresh ") }

	/** The reason [failure] gives for the one custom list it reports, failing the test unless it reports one. */
	fun failureReason(failure: TrustedListRefreshFailure?): String =
		failure.shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().reason

	test("every refresh that fails logs the reason in one line at WARN, and the hard refresh returns it") {
		val missing = File(certDir, "missing.cer").path
		val registry = TrustedSourceRegistry()
		var failure: TrustedListRefreshFailure? = null

		val events = eventsLoggedDuring {
			registry.warmUp(useEuLotl = false, customTls = listOf(listWithSigningCert(missing)))
			failure = registry.forceRefreshAll()
			registry.refreshAll()
		}

		val reason = failureReason(failure)
		reason shouldContain "its signing certificate $missing cannot be read: "
		val lines = failureLines(events)
		lines.map { it.level } shouldBe listOf(Level.WARN, Level.WARN, Level.WARN)
		lines.forAll {
			it.formattedMessage shouldBe "Could not refresh 'broken-tl' (https://tl.omnisign.test/tl.xml): $reason"
			it.throwableProxy shouldBe null
		}
	}

	test("a warm-up before a hard refresh leaves it to that refresh to log the reason at WARN") {
		val missing = File(certDir, "missing.cer").path
		val registry = TrustedSourceRegistry()

		val events = eventsLoggedDuring {
			registry.warmUp(
				useEuLotl = false,
				customTls = listOf(listWithSigningCert(missing)),
				beforeHardRefresh = true,
			)
			registry.forceRefreshAll()
		}

		failureLines(events).map { it.level } shouldBe listOf(Level.DEBUG, Level.WARN)
		events.count { it.level == Level.WARN } shouldBe 1
	}

	val listDir = tempdir()
	val listCacheDir = tempdir()

	/** The registries that loaded lists in the test that runs, whose refresh threads end with it. */
	val opened = mutableListOf<TrustedSourceRegistry>()

	afterTest {
		opened.forEach { it.shutdown() }
		opened.clear()
	}

	/**
	 * A registry that reports to [signal], caches the lists it loads in [cacheDir], points its EU LOTL source
	 * at the lists [euLotlLists] names, none by default, and is shut down after the test.
	 */
	fun registryOver(
		cacheDir: File,
		signal: TrustedListRefreshSignal = TrustedListRefreshSignal(),
		euLotlLists: (TLValidationJob) -> Unit = {},
	): TrustedSourceRegistry =
		TrustedSourceRegistry(signal, cacheDirectory = { cacheDir }, euLotlLists = euLotlLists).also { opened += it }

	/** A registry that caches the lists it loads in a directory of this spec's own. */
	fun isolatedRegistry(signal: TrustedListRefreshSignal = TrustedListRefreshSignal()) =
		registryOver(listCacheDir, signal)

	/** Write [certificate] to a DER file named [fileName] and return its path. */
	fun derFile(fileName: String, certificate: X509Certificate): String =
		File(listDir, fileName).apply { writeBytes(certificate.encoded) }.path

	/** A trusted list, compiled as `config tl build` compiles one, that names [listed] as a granted CA. */
	fun compiledList(listed: X509Certificate): String {
		val address = TrustedListAddress(
			streetAddress = "Technicka 2",
			locality = "Praha",
			countryName = "CZ",
			postalCode = "16000",
			electronicAddress = "mailto:tl@omnisign.test",
		)
		val service = TrustServiceDraft(
			name = "Registry Test CA",
			typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
			status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
			certificatePath = derFile("listed-${listed.serialNumber}.der", listed),
		)
		val provider = TrustServiceProviderDraft(
			name = "OmniSign Test TSP",
			address = address,
			infoUrl = "https://tsp.omnisign.test",
			services = listOf(service),
		)
		return TrustedListCompiler().compile(
			CustomTrustedListDraft(
				name = "Registry test list",
				territory = "CZ",
				schemeOperatorName = "OmniSign Test Operator",
				schemeOperatorAddress = address,
				schemeName = "OmniSign registry test anchors",
				schemeInformationUri = "https://omnisign.test/tl/about",
				trustServiceProviders = listOf(provider),
			)
		)
	}

	/** Sign [xml] as a trusted list is signed, enveloped in XAdES-BASELINE-B, with [keyPair] and its [certificate]. */
	fun signed(xml: String, keyPair: KeyPair, certificate: X509Certificate): String {
		val service = XAdESService(CommonCertificateVerifier())
		val parameters = XAdESSignatureParameters().apply {
			signatureLevel = DssSignatureLevel.XAdES_BASELINE_B
			signaturePackaging = SignaturePackaging.ENVELOPED
			digestAlgorithm = DigestAlgorithm.SHA256
			signingCertificate = CertificateToken(certificate)
		}
		val document = InMemoryDocument(xml.encodeToByteArray())
		val dataToSign = service.getDataToSign(document, parameters)
		val value = Signature.getInstance("SHA256withRSA").run {
			initSign(keyPair.private)
			update(dataToSign.bytes)
			sign()
		}
		return service.signDocument(document, parameters, SignatureValue(SignatureAlgorithm.RSA_SHA256, value))
			.openStream().use { it.readBytes().decodeToString() }
	}

	/** Write [xml] to a file named [fileName] and return the file's `file:` URL. */
	fun listUrl(fileName: String, xml: String): String =
		File(listDir, fileName).apply { writeText(xml) }.toURI().toString()

	/** Serves the files in [listDir], as a list that is downloaded has to come from a server. */
	val listServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			val content = File(listDir, exchange.requestURI.path.removePrefix("/")).takeIf { it.isFile }?.readBytes()
			exchange.sendResponseHeaders(if (content == null) 404 else 200, content?.size?.toLong() ?: -1)
			content?.let { exchange.responseBody.write(it) }
			exchange.close()
		}
		start()
	}
	afterSpec { listServer.stop(0) }

	/** The address at which the [listServer], named by [host], serves [file], which lies in [listDir]. */
	fun servedUrl(file: File, host: String = "127.0.0.1"): String =
		"http://$host:${listServer.address.port}/${file.name}"

	/** A configuration that uses only the custom list [name] at [url], verified against [signingCertPath] if given. */
	fun customListConfig(name: String, url: String, signingCertPath: String?) = configWith(
		ValidationConfig(useEuLotl = false, customTrustedLists = listOf(CustomTrustedListConfig(name, url, signingCertPath)))
	)

	/** The warning that the list at [url] is not used because its signature could not be verified. */
	fun unverifiedSignatureWarning(url: String) =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED, "1 trusted list", url)

	test("a custom list signed with its configured signing certificate supplies trust without a warning") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val url = listUrl("signed.xml", signed(compiledList(listed), signer, signerCertificate))
		val cv = CommonCertificateVerifier()

		val warnings = isolatedRegistry().composeInto(
			cv,
			customListConfig("signed-tl", url, derFile("signed-signer.der", signerCertificate)),
		)

		warnings.shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
	}

	test("a custom list signed with another key supplies no trust, and the warning says why") {
		val impostor = generateKeyPair()
		val url = listUrl(
			"impostor.xml",
			signed(compiledList(generateSelfSignedCert()), impostor, selfSignedCertificate(impostor, "Impostor")),
		)
		val signal = TrustedListRefreshSignal()
		val registry = isolatedRegistry(signal)
		val cv = CommonCertificateVerifier()

		val warnings = registry.composeInto(
			cv,
			customListConfig("impostor-tl", url, derFile("impostor-signer.der", generateSelfSignedCert())),
		)

		warnings shouldBe listOf(unverifiedSignatureWarning(url))
		cv.trustedCertSources.numberOfCertificates shouldBe 0
		signal.lastFailure.value.shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe "impostor-tl"
		registry.hasIncompleteTrust() shouldBe true
	}

	test("an unsigned custom list supplies no trust when a signing certificate is configured") {
		val url = listUrl("unsigned-checked.xml", compiledList(generateSelfSignedCert()))
		val cv = CommonCertificateVerifier()

		val warnings = isolatedRegistry().composeInto(
			cv,
			customListConfig("unsigned-tl", url, derFile("unsigned-signer.der", generateSelfSignedCert())),
		)

		warnings shouldBe listOf(unverifiedSignatureWarning(url))
		cv.trustedCertSources.numberOfCertificates shouldBe 0
	}

	test("a custom list configured without a signing certificate is used whatever its signature") {
		val listed = generateSelfSignedCert()
		val url = listUrl("unsigned-unchecked.xml", compiledList(listed))
		val cv = CommonCertificateVerifier()

		val warnings = isolatedRegistry().composeInto(cv, customListConfig("unchecked-tl", url, null))

		warnings.shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
	}

	/** The warning that the list at [url] is not used because its content is no trusted list. */
	fun unreadableContentWarning(url: String) =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE, "1 trusted list", url)

	test("a list without a signing certificate whose content is no trusted list supplies no trust, and says so") {
		/** Expect the list that holds [content] to supply no trust, with a warning of [key] alone. */
		fun expectWarning(key: MessageKey, content: String) {
			val url = listUrl("no-list.xml", content)
			val cv = CommonCertificateVerifier()

			withClue(content) {
				isolatedRegistry().composeInto(cv, customListConfig("no-list-tl", url, null)) shouldBe
					listOf(LocalizableText.of(key, "1 trusted list", url))
				cv.trustedCertSources.numberOfCertificates shouldBe 0
			}
		}

		expectWarning(MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE, "<html><body>Moved</body></html>")
		expectWarning(MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE, "<Error><Code>NoSuchKey</Code></Error>")
		expectWarning(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "<html><body>Moved<br></body></html>")
		expectWarning(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "not XML at all")
	}

	test("content that is no trusted list is the reason that is logged, and supplies no trust until it is one") {
		val listed = generateSelfSignedCert()
		val url = listUrl("never-a-list.xml", "<html/>")
		val config = customListConfig("never-a-list-tl", url, null)
		val registry = isolatedRegistry()
		val without = CommonCertificateVerifier()

		val events = eventsLoggedDuring {
			registry.composeInto(without, config) shouldBe listOf(unreadableContentWarning(url))
			registry.refreshAll()
			registry.forceRefreshAll().shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe
				"never-a-list-tl"
		}
		without.trustedCertSources.numberOfCertificates shouldBe 0
		val aboutContent = events.filter { it.formattedMessage.contains("could not be read as a trusted list") }
		aboutContent.map { it.level } shouldBe listOf(Level.WARN, Level.WARN, Level.WARN)
		aboutContent shouldBe failureLines(events)

		listUrl("never-a-list.xml", compiledList(listed))
		registry.forceRefreshAll().shouldBeNull()
		val mended = CommonCertificateVerifier()
		registry.composeInto(mended, config).shouldBeEmpty()
		mended.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
	}

	test("a list whose content breaks keeps the trust of its last good copy, and is reported as not refreshed") {
		val listed = generateSelfSignedCert()
		val renewed = generateSelfSignedCert()
		val good = compiledList(listed)

		listOf("<html/>", "<html><body>Sign in<br></body></html>", "Bad Gateway", good.dropLast(99)).forEach { broken ->
			withClue(broken.take(80)) {
				val url = listUrl("breaking.xml", good)
				val config = customListConfig("breaking-tl", url, null)
				val notRefreshed = listOf(
					LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "1 trusted list", url)
				)
				val signal = TrustedListRefreshSignal()
				val registry = isolatedRegistry(signal)
				registry.composeInto(CommonCertificateVerifier(), config).shouldBeEmpty()

				listUrl("breaking.xml", broken)
				registry.refreshAll()
				signal.lastFailure.value.shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe
					"breaking-tl"
				registry.forceRefreshAll().shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe
					"breaking-tl"

				listOf(registry, isolatedRegistry()).forEach { runningOrStartedLater ->
					val cv = CommonCertificateVerifier()
					runningOrStartedLater.composeInto(cv, config) shouldBe notRefreshed
					cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
					runningOrStartedLater.hasIncompleteTrust() shouldBe true
				}

				listUrl("breaking.xml", compiledList(renewed))
				registry.forceRefreshAll().shouldBeNull()
				val mended = CommonCertificateVerifier()
				registry.composeInto(mended, config).shouldBeEmpty()
				mended.trustedCertSources.certificates shouldBe listOf(CertificateToken(renewed))
			}
		}
	}

	test("a hard refresh drops the trust of a list whose listed certificate was swapped after it was signed") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val signedXml = signed(compiledList(listed), signer, signerCertificate)
		val listedBase64 = Base64.encode(listed.encoded)
		signedXml shouldContain listedBase64
		val file = File(listDir, "swapped.xml").apply { writeText(signedXml) }
		val url = file.toURI().toString()
		val config = customListConfig("swapped-tl", url, derFile("swapped-signer.der", signerCertificate))
		val registry = isolatedRegistry()
		registry.composeInto(CommonCertificateVerifier(), config).shouldBeEmpty()

		file.writeText(signedXml.replace(listedBase64, Base64.encode(generateSelfSignedCert().encoded)))
		val failure = registry.forceRefreshAll()

		failure.shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name shouldBe "swapped-tl"
		val cv = CommonCertificateVerifier()
		registry.composeInto(cv, config) shouldBe listOf(unverifiedSignatureWarning(url))
		cv.trustedCertSources.numberOfCertificates shouldBe 0
	}

	test("a custom list whose signature cannot be verified has that as the reason that is logged") {
		val impostor = generateKeyPair()
		val url = listUrl(
			"logged.xml",
			signed(compiledList(generateSelfSignedCert()), impostor, selfSignedCertificate(impostor, "Impostor")),
		)
		val list = CustomTrustedListConfig("logged-tl", url, derFile("logged-signer.der", generateSelfSignedCert()))
		val registry = isolatedRegistry()
		var failure: TrustedListRefreshFailure? = null

		val events = eventsLoggedDuring {
			registry.warmUp(useEuLotl = false, customTls = listOf(list))
			registry.refreshAll()
			failure = registry.forceRefreshAll()
		}

		val aboutSignature = events.filter { it.formattedMessage.contains("signature could not be verified") }
		aboutSignature.map { it.level } shouldBe listOf(Level.WARN, Level.WARN, Level.WARN)
		aboutSignature shouldBe failureLines(events)
		aboutSignature.first().formattedMessage shouldContain url
		failureReason(failure) shouldStartWith "its signature could not be verified (INDETERMINATE"
	}

	test("a list that is not signed at all has another reason than one signed with another key") {
		val url = listUrl("logged-unsigned.xml", compiledList(generateSelfSignedCert()))
		val list = CustomTrustedListConfig("unsigned-tl", url, derFile("logged-any.der", generateSelfSignedCert()))
		val registry = isolatedRegistry()
		registry.warmUp(useEuLotl = false, customTls = listOf(list))

		failureReason(registry.forceRefreshAll()) shouldBe
			"its signature could not be verified (Number of signatures must be equal to 1 (currently : 0))"
	}

	/** Run [block] with the port of a server on the loopback interface that answers with [status], and stop it. */
	fun whileServerAnswers(status: Int, block: (Int) -> Unit) {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
			createContext("/") { exchange ->
				exchange.sendResponseHeaders(status, -1)
				exchange.close()
			}
			start()
		}
		try {
			block(server.address.port)
		} finally {
			server.stop(0)
		}
	}

	test("the answer of a server that refuses a list is the reason, without the access key in its address") {
		whileServerAnswers(404) { port ->
			val list = CustomTrustedListConfig("gone-tl", "http://127.0.0.1:$port/tl.xml?key=token", null)
			val registry = isolatedRegistry()
			var failure: TrustedListRefreshFailure? = null

			val events = eventsLoggedDuring {
				registry.warmUp(useEuLotl = false, customTls = listOf(list), beforeHardRefresh = true)
				failure = registry.forceRefreshAll()
			}

			val reason = failureReason(failure)
			reason shouldContain "404"
			reason shouldContain "http://127.0.0.1:$port/tl.xml?..."
			events.filter { it.level == Level.WARN }.map { it.formattedMessage } shouldBe
				listOf("Could not refresh 'gone-tl' (http://127.0.0.1:$port/tl.xml?...): $reason")
			events.forAll { it.formattedMessage shouldNotContain "token" }
		}
	}

	test("each of several lists that could not be refreshed has a reason of its own") {
		whileServerAnswers(503) { port ->
			val missing = File(certDir, "missing.cer").path
			val refused = CustomTrustedListConfig("refused-tl", "http://127.0.0.1:$port/tl.xml", null)
			val registry = isolatedRegistry()
			registry.warmUp(useEuLotl = false, customTls = listOf(refused, listWithSigningCert(missing)))

			val lists = registry.forceRefreshAll().shouldBeInstanceOf<TrustedListRefreshFailure.Multiple>().lists

			lists.map { it.name } shouldContainExactlyInAnyOrder listOf("refused-tl", "broken-tl")
			lists.single { it.name == "refused-tl" }.reason shouldContain "503"
			lists.single { it.name == "broken-tl" }.reason shouldContain missing
		}
	}

	test("an address that answers with no trusted list any more is the reason, though the last copy is used") {
		val url = listUrl("replaced.xml", compiledList(generateSelfSignedCert()))
		val registry = isolatedRegistry()
		registry.warmUp(useEuLotl = false, customTls = listOf(CustomTrustedListConfig("replaced-tl", url, null)))

		listUrl("replaced.xml", "<html/>")

		failureReason(registry.forceRefreshAll()) shouldBe
			"What was downloaded is no trusted list, so the last copy of the list is kept: $url"
	}

	/** The certificates [registry] supplies to an operation that uses [config]. */
	fun certificatesUsed(registry: TrustedSourceRegistry, config: ResolvedConfig): List<CertificateToken> =
		CommonCertificateVerifier().also { registry.composeInto(it, config) }.trustedCertSources.certificates

	test("a list left out for its signing certificate supplies trust once that certificate file is corrected") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val url = listUrl("corrected.xml", signed(compiledList(listed), signer, signerCertificate))
		val certificatePath = derFile("corrected-signer.der", generateSelfSignedCert())
		val config = customListConfig("corrected-tl", url, certificatePath)
		val registry = isolatedRegistry()
		registry.composeInto(CommonCertificateVerifier(), config) shouldBe listOf(unverifiedSignatureWarning(url))

		File(certificatePath).writeBytes(signerCertificate.encoded)
		registry.refreshAll()

		val cv = CommonCertificateVerifier()
		registry.composeInto(cv, config).shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
	}

	test("a list a scheduled refresh still left out supplies trust once its certificate file is corrected") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val url = listUrl("corrected-later.xml", signed(compiledList(listed), signer, signerCertificate))
		val certificatePath = derFile("corrected-later-signer.der", generateSelfSignedCert())
		val config = customListConfig("corrected-later-tl", url, certificatePath)
		val registry = isolatedRegistry()
		registry.composeInto(CommonCertificateVerifier(), config) shouldBe listOf(unverifiedSignatureWarning(url))
		registry.refreshAll()

		File(certificatePath).writeBytes(signerCertificate.encoded)
		registry.refreshAll()

		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))
	}

	test("a hard refresh that downloads no list keeps the job that loaded it") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val signedXml = signed(compiledList(listed), signer, signerCertificate)
		val file = File(listDir, "unreachable-hard.xml").apply { writeText(signedXml) }
		val certificatePath = derFile("unreachable-hard-signer.der", signerCertificate)
		val config = customListConfig("unreachable-hard-tl", file.toURI().toString(), certificatePath)
		val registry = isolatedRegistry().apply { cacheExpirationMillis = 0 }
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))

		file.delete()
		File(certificatePath).writeBytes(generateSelfSignedCert().encoded)
		registry.forceRefreshAll()
		file.writeText(signedXml)
		registry.refreshAll()

		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))
	}

	test("a list a hard refresh could not verify supplies trust again from the next refresh that can") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val signedXml = signed(compiledList(listed), signer, signerCertificate)
		val listedBase64 = Base64.encode(listed.encoded)
		val file = File(listDir, "restored.xml").apply { writeText(signedXml) }
		val config = customListConfig("restored-tl", file.toURI().toString(), derFile("restored-signer.der", signerCertificate))
		val registry = isolatedRegistry().apply { cacheExpirationMillis = 0 }
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))

		file.writeText(signedXml.replace(listedBase64, Base64.encode(generateSelfSignedCert().encoded)))
		registry.forceRefreshAll().shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>()
		file.writeText(signedXml)
		registry.refreshAll()

		val cv = CommonCertificateVerifier()
		registry.composeInto(cv, config).shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
	}

	test("after a hard refresh, the scheduled refresh notices the list going back to the copy loaded before it") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val first = generateSelfSignedCert()
		val second = generateSelfSignedCert()
		val firstXml = signed(compiledList(first), signer, signerCertificate)
		val file = File(listDir, "reverted.xml").apply { writeText(firstXml) }
		val config = customListConfig("reverted-tl", file.toURI().toString(), derFile("reverted-signer.der", signerCertificate))
		val registry = isolatedRegistry().apply { cacheExpirationMillis = 0 }
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(first))

		file.writeText(signed(compiledList(second), signer, signerCertificate))
		registry.forceRefreshAll() shouldBe null
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(second))
		file.writeText(firstXml)
		registry.refreshAll()

		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(first))
	}

	val cacheRoot = tempdir()

	/** An empty cache directory named [name], for a test that needs a cache of its own. */
	fun cacheDirNamed(name: String): File = File(cacheRoot, name).apply { mkdirs() }

	/** Make every copy cached in [cacheDir] [age] old, as if it had been downloaded that long ago. */
	fun ageCachedCopies(cacheDir: File, age: Duration) {
		val modified = (Clock.System.now() - age).toEpochMilliseconds()
		cacheDir.listFiles().orEmpty().forEach { it.setLastModified(modified) }
	}

	/** The name of the custom list [failure] reports, failing the test unless it reports one custom list. */
	fun failedListName(failure: TrustedListRefreshFailure?): String =
		failure.shouldBeInstanceOf<TrustedListRefreshFailure.CustomList>().name

	/**
	 * A registry that caches its lists in [cacheDir] and reports to [signal], and whose EU LOTL source has the lists at
	 * [addresses] in place of those the EU LOTL points to, each of which has to be signed with [signerCertificate].
	 * Unlike a custom list kept in a local file, these lists are read from their cached copies while those are younger
	 * than the refresh interval, as lists downloaded from the network are.
	 */
	fun euLotlStandInAt(
		cacheDir: File,
		signerCertificate: X509Certificate,
		addresses: List<String>,
		signal: TrustedListRefreshSignal = TrustedListRefreshSignal(),
	) =
		registryOver(cacheDir, signal) { job ->
			job.setTrustedListSources(
				*addresses.map { address ->
					TLSource().apply {
						url = address
						certificateSource = CommonTrustedCertificateSource().apply {
							addCertificate(CertificateToken(signerCertificate))
						}
					}
				}.toTypedArray()
			)
		}

	/** The name of the server of every list but the first that [euLotlStandIn] is given. */
	val otherListsHost = "localhost"

	/**
	 * The registry [euLotlStandInAt] gives for the addresses at which the [listServer] serves [lists]. The first
	 * has the server's IP address in its URL and the others have [otherListsHost], as a list that was not
	 * downloaded or cannot be used is named by its server alone.
	 */
	fun euLotlStandIn(
		cacheDir: File,
		signerCertificate: X509Certificate,
		vararg lists: File,
		signal: TrustedListRefreshSignal = TrustedListRefreshSignal(),
	) = euLotlStandInAt(
		cacheDir,
		signerCertificate,
		lists.mapIndexed { index, list -> if (index == 0) servedUrl(list) else servedUrl(list, otherListsHost) },
		signal,
	)

	/** A configuration that uses the EU LOTL alone, which [euLotlStandIn] stands in for. */
	val euLotlConfig = configWith(ValidationConfig(useEuLotl = true))

	test("after a hard refresh, the scheduled refresh reads the lists from the cache again") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val hardRefreshed = generateSelfSignedCert()
		val file = File(listDir, "recached.xml").apply {
			writeText(signed(compiledList(generateSelfSignedCert()), signer, signerCertificate))
		}
		val registry = euLotlStandIn(cacheDirNamed("recached"), signerCertificate, file)
		registry.composeInto(CommonCertificateVerifier(), euLotlConfig).shouldBeEmpty()

		file.writeText(signed(compiledList(hardRefreshed), signer, signerCertificate))
		registry.forceRefreshAll() shouldBe null
		file.writeText(signed(compiledList(generateSelfSignedCert()), signer, signerCertificate))
		registry.refreshAll()

		certificatesUsed(registry, euLotlConfig) shouldBe listOf(CertificateToken(hardRefreshed))
	}

	test("a list whose source cannot be reached is served from a cached copy older than the refresh interval") {
		val cacheDir = cacheDirNamed("unreachable")
		val listed = generateSelfSignedCert()
		val source = File(listDir, "cached-unreachable.xml").apply { writeText(compiledList(listed)) }
		val url = source.toURI().toString()
		val config = customListConfig("unreachable-tl", url, null)
		registryOver(cacheDir).composeInto(CommonCertificateVerifier(), config)
		source.delete()
		ageCachedCopies(cacheDir, 5.hours)
		val cv = CommonCertificateVerifier()

		val warnings = registryOver(cacheDir).composeInto(cv, config)

		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
		warnings shouldBe listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "1 trusted list", url)
		)
	}

	test("a cached copy older than the refresh interval is replaced by the list its source now holds") {
		val cacheDir = cacheDirNamed("changed")
		val before = generateSelfSignedCert()
		val after = generateSelfSignedCert()
		val source = File(listDir, "cached-changed.xml").apply { writeText(compiledList(before)) }
		val config = customListConfig("changed-tl", source.toURI().toString(), null)
		registryOver(cacheDir).composeInto(CommonCertificateVerifier(), config)
		source.writeText(compiledList(after))
		ageCachedCopies(cacheDir, 5.hours)
		val cv = CommonCertificateVerifier()

		val warnings = registryOver(cacheDir).composeInto(cv, config)

		warnings.shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(after))
	}

	/**
	 * Run [block] while no new file can take the place of [copy], which can still be read. Windows refuses that while
	 * a program has the file open without sharing its deletion; elsewhere its directory takes no new file meanwhile.
	 */
	fun whileIrreplaceable(copy: File, block: () -> Unit) {
		if (System.getProperty("os.name").startsWith("Windows")) return FileInputStream(copy).use { block() }
		copy.parentFile.setWritable(false)
		try {
			block()
		} finally {
			copy.parentFile.setWritable(true)
		}
	}

	test("a list that cannot be cached counts as not refreshed, and its copy stays in use until it can be").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val first = generateSelfSignedCert()
		val second = generateSelfSignedCert()
		val url = listUrl("uncached.xml", compiledList(first))
		val config = customListConfig("uncached-tl", url, null)
		val cacheDir = cacheDirNamed("uncached")
		val registry = registryOver(cacheDir)
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(first))

		listUrl("uncached.xml", compiledList(second))
		whileIrreplaceable(cacheDir.listFiles().orEmpty().single()) {
			val failure = registry.forceRefreshAll()
			failedListName(failure) shouldBe "uncached-tl"
			failureReason(failure) shouldStartWith "The new trusted list could not be cached ("
			registry.refreshAll()
		}
		val cv = CommonCertificateVerifier()
		registry.composeInto(cv, config) shouldBe listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "1 trusted list", url)
		)
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(first))
		registry.hasIncompleteTrust() shouldBe true

		registry.refreshAll()
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(second))
		registry.hasIncompleteTrust() shouldBe false
	}

	test("a cached copy younger than the refresh interval is served without reading the source") {
		val cacheDir = cacheDirNamed("fresh")
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val source = File(listDir, "cached-fresh.xml").apply {
			writeText(signed(compiledList(listed), signer, signerCertificate))
		}
		euLotlStandIn(cacheDir, signerCertificate, source).composeInto(CommonCertificateVerifier(), euLotlConfig)
		source.delete()
		val cv = CommonCertificateVerifier()

		val warnings = euLotlStandIn(cacheDir, signerCertificate, source).composeInto(cv, euLotlConfig)

		warnings.shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
	}

	test("a list whose address first supplied a page is asked for again by the next start and the next refresh") {
		val cacheDir = cacheDirNamed("page-first")
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val source = File(listDir, "page-first.xml").apply { writeText("<html><body>Sign in</body></html>") }
		val running = euLotlStandIn(cacheDir, signerCertificate, source)
		certificatesUsed(running, euLotlConfig).shouldBeEmpty()

		source.writeText(signed(compiledList(listed), signer, signerCertificate))
		val restarted = euLotlStandIn(cacheDir, signerCertificate, source)
		cacheDir.listFiles().orEmpty().toList().shouldBeEmpty()
		running.refreshAll()

		listOf(running, restarted).forEach {
			certificatesUsed(it, euLotlConfig) shouldBe listOf(CertificateToken(listed))
		}
	}

	test("a scheduled refresh downloads again the copies older than an interval lowered since the lists were loaded") {
		val cacheDir = cacheDirNamed("lowered")
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val renewed = generateSelfSignedCert()
		val source = File(listDir, "lowered.xml").apply {
			writeText(signed(compiledList(generateSelfSignedCert()), signer, signerCertificate))
		}
		val registry = euLotlStandIn(cacheDir, signerCertificate, source)
		registry.cacheExpirationMillis = 24.hours.inWholeMilliseconds
		registry.composeInto(CommonCertificateVerifier(), euLotlConfig).shouldBeEmpty()
		source.writeText(signed(compiledList(renewed), signer, signerCertificate))
		ageCachedCopies(cacheDir, 2.hours)

		registry.cacheExpirationMillis = 1.hours.inWholeMilliseconds
		registry.refreshAll()

		certificatesUsed(registry, euLotlConfig) shouldBe listOf(CertificateToken(renewed))
	}

	test("a scheduled refresh reads a list kept in a local file again, however young its cached copy") {
		val first = generateSelfSignedCert()
		val second = generateSelfSignedCert()
		val file = File(listDir, "recompiled.xml").apply { writeText(compiledList(first)) }
		val config = customListConfig("recompiled-tl", file.toURI().toString(), null)
		val registry = isolatedRegistry()
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(first))

		file.writeText(compiledList(second))
		registry.refreshAll()

		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(second))
	}

	test("a start reads a list kept in a local file again, however young its cached copy") {
		val cacheDir = cacheDirNamed("recompiled-start")
		val second = generateSelfSignedCert()
		val file = File(listDir, "recompiled-start.xml").apply { writeText(compiledList(generateSelfSignedCert())) }
		val config = customListConfig("recompiled-start-tl", file.toURI().toString(), null)
		certificatesUsed(registryOver(cacheDir), config).shouldNotBeEmpty()
		file.writeText(compiledList(second))

		val used = certificatesUsed(registryOver(cacheDir), config)

		used shouldBe listOf(CertificateToken(second))
	}

	test("a list is read from the local file system unless its address names a network protocol, in any case") {
		listOf("file:/C:/tl/corp.xml", "file:///srv/tl/corp.xml", "C:/tl/corp.xml").forAll {
			TrustedSourceRegistry.isLocalAddress(it) shouldBe true
		}
		listOf(
			"https://tl.example/tl.xml",
			" HTTP://tl.example/tl.xml",
			"ldap://dir.example/tl",
			"FTP://tl.example/tl.xml",
		).forAll { TrustedSourceRegistry.isLocalAddress(it) shouldBe false }
	}

	test("a list in a file is read for a custom list alone, never for the EU LOTL") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val listed = generateSelfSignedCert()
		val url = listUrl("local-member.xml", signed(compiledList(listed), signer, signerCertificate))
		val signal = TrustedListRefreshSignal()
		val member = euLotlStandInAt(cacheDirNamed("local-member"), signerCertificate, listOf(url), signal)
		val custom = registryOver(cacheDirNamed("local-custom"))

		certificatesUsed(member, euLotlConfig).shouldBeEmpty()
		member.forceRefreshAll().shouldBeInstanceOf<TrustedListRefreshFailure.EuLotl>()
			.reason shouldContain "is not supported"
		certificatesUsed(custom, customListConfig("local-tl", url, null)) shouldBe listOf(CertificateToken(listed))
		custom.forceRefreshAll() shouldBe null
	}

	test("a list is downloaded from an http address with capital letters in its scheme or blanks around it") {
		val listed = generateSelfSignedCert()
		val url = servedUrl(File(listDir, "written.xml").apply { writeText(compiledList(listed)) })
		val capital = url.replace("http:", "HTTP:")

		listOf(capital, " $url", "$url ", "\t$capital\n").forEachIndexed { index, written ->
			withClue("'$written'") {
				val registry = registryOver(cacheDirNamed("written-$index"))
				val cv = CommonCertificateVerifier()

				registry.composeInto(cv, customListConfig("written-tl", written, null)).shouldBeEmpty()

				cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
				registry.forceRefreshAll() shouldBe null
			}
		}
	}

	test("a list is asked for over LDAP and FTP too") {
		listOf("ldap" to "cn=tl", "ftp" to "tl.xml").forEach { (scheme, path) ->
			withClue(scheme) {
				ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
					val asked = CompletableFuture<Unit>()
					thread(isDaemon = true) {
						while (!server.isClosed) {
							runCatching { server.accept().close() }.onSuccess { asked.complete(Unit) }
						}
					}
					val url = "$scheme://127.0.0.1:${server.localPort}/$path"

					registryOver(cacheDirNamed("asked-$scheme"))
						.warmUp(useEuLotl = false, customTls = listOf(CustomTrustedListConfig("$scheme-tl", url, null)))

					asked.get(5, TimeUnit.SECONDS)
				}
			}
		}
	}

	test("a list larger than DSS takes in counts as not refreshed, and its copy goes on supplying its trust") {
		val listed = generateSelfSignedCert()
		val file = File(listDir, "grown.xml").apply { writeText(compiledList(listed)) }
		val cacheDir = cacheDirNamed("grown")
		val config = customListConfig("grown-tl", servedUrl(file), null)
		val registry = registryOver(cacheDir)
		registry.composeInto(CommonCertificateVerifier(), config).shouldBeEmpty()

		file.writeText(compiledList(generateSelfSignedCert()) + " ".repeat(20 * 1024 * 1024))

		failureReason(registry.forceRefreshAll()) shouldContain "exceeded the maximum allowed size"
		registry.hasIncompleteTrust() shouldBe true
		listOf(registry, registryOver(cacheDir)).forEach {
			certificatesUsed(it, config) shouldBe listOf(CertificateToken(listed))
		}
	}

	test("trust served from a cached copy a start could not refresh is incomplete until a refresh downloads the list") {
		val cacheDir = cacheDirNamed("stale-start")
		val compiled = compiledList(generateSelfSignedCert())
		val source = File(listDir, "cached-stale-start.xml").apply { writeText(compiled) }
		val config = customListConfig("stale-start-tl", source.toURI().toString(), null)
		registryOver(cacheDir).composeInto(CommonCertificateVerifier(), config)
		source.delete()
		ageCachedCopies(cacheDir, 5.hours)
		val registry = registryOver(cacheDir)

		registry.composeInto(CommonCertificateVerifier(), config)
		registry.hasIncompleteTrust() shouldBe true

		source.writeText(compiled)
		registry.refreshAll()
		registry.hasIncompleteTrust() shouldBe false
	}

	test("a scheduled refresh that cannot download a list leaves trust incomplete, though the list still supplies it") {
		val cacheDir = cacheDirNamed("stale-refresh")
		val listed = generateSelfSignedCert()
		val compiled = compiledList(listed)
		val source = File(listDir, "cached-stale-refresh.xml").apply { writeText(compiled) }
		val config = customListConfig("stale-refresh-tl", source.toURI().toString(), null)
		val registry = registryOver(cacheDir)
		registry.composeInto(CommonCertificateVerifier(), config)
		registry.hasIncompleteTrust() shouldBe false
		source.delete()
		ageCachedCopies(cacheDir, 5.hours)

		registry.refreshAll()

		registry.hasIncompleteTrust() shouldBe true
		val cv = CommonCertificateVerifier()
		registry.composeInto(cv, config)
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))

		source.writeText(compiled)
		registry.refreshAll()
		registry.hasIncompleteTrust() shouldBe false
	}

	test("a start that cannot download a list reports it as not refreshed, though an older copy supplies its trust") {
		val cacheDir = cacheDirNamed("offline-start")
		val listed = generateSelfSignedCert()
		val source = File(listDir, "offline-start.xml").apply { writeText(compiledList(listed)) }
		val config = customListConfig("offline-start-tl", source.toURI().toString(), null)
		registryOver(cacheDir).composeInto(CommonCertificateVerifier(), config)
		source.delete()
		ageCachedCopies(cacheDir, 5.hours)
		val signal = TrustedListRefreshSignal()

		val used = certificatesUsed(registryOver(cacheDir, signal), config)

		used shouldBe listOf(CertificateToken(listed))
		failedListName(signal.lastFailure.value) shouldBe "offline-start-tl"
		signal.lastRefreshAt.value shouldBe null
	}

	test("a scheduled refresh that cannot download a list reports it as not refreshed and keeps the last refresh time") {
		val cacheDir = cacheDirNamed("offline-refresh")
		val listed = generateSelfSignedCert()
		val source = File(listDir, "offline-refresh.xml").apply { writeText(compiledList(listed)) }
		val config = customListConfig("offline-refresh-tl", source.toURI().toString(), null)
		val signal = TrustedListRefreshSignal()
		val registry = registryOver(cacheDir, signal)
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))
		val loadedAt = signal.lastRefreshAt.value.shouldNotBeNull()
		signal.lastFailure.value shouldBe null
		source.delete()
		ageCachedCopies(cacheDir, 5.hours)

		registry.refreshAll()

		failedListName(signal.lastFailure.value) shouldBe "offline-refresh-tl"
		signal.undownloadedLists.value.shouldBeEmpty()
		signal.lastRefreshAt.value shouldBe loadedAt
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))

		source.writeText(compiledList(listed))
		registry.refreshAll()
		signal.lastRefreshAt.value.shouldNotBeNull() shouldBeGreaterThan loadedAt
	}

	test("a scheduled refresh that downloads a list it cannot verify does not count it as refreshed") {
		val impostor = generateKeyPair()
		val url = listUrl(
			"impostor-refresh.xml",
			signed(compiledList(generateSelfSignedCert()), impostor, selfSignedCertificate(impostor, "Impostor")),
		)
		val signingCertPath = derFile("impostor-refresh.der", generateSelfSignedCert())
		val list = CustomTrustedListConfig("impostor-refresh-tl", url, signingCertPath)
		val signal = TrustedListRefreshSignal()
		val registry = isolatedRegistry(signal)
		registry.warmUp(useEuLotl = false, customTls = listOf(list))

		registry.refreshAll()

		signal.lastRefreshAt.value shouldBe null
	}

	test("a hard refresh that cannot download a list reports it as not refreshed, though it still supplies trust") {
		val listed = generateSelfSignedCert()
		val source = File(listDir, "offline-hard.xml").apply { writeText(compiledList(listed)) }
		val config = customListConfig("offline-hard-tl", source.toURI().toString(), null)
		val signal = TrustedListRefreshSignal()
		val registry = isolatedRegistry(signal)
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))
		val loadedAt = signal.lastRefreshAt.value.shouldNotBeNull()
		source.delete()

		failedListName(registry.forceRefreshAll()) shouldBe "offline-hard-tl"

		failedListName(signal.lastFailure.value) shouldBe "offline-hard-tl"
		signal.lastRefreshAt.value shouldBe loadedAt
		certificatesUsed(registry, config) shouldBe listOf(CertificateToken(listed))

		source.writeText(compiledList(listed))
		registry.forceRefreshAll() shouldBe null
		signal.lastRefreshAt.value.shouldNotBeNull() shouldBeGreaterThan loadedAt
	}

	test("a hard refresh that cannot download one of the EU LOTL's lists keeps the trust it supplied and names it") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val first = generateSelfSignedCert()
		val second = generateSelfSignedCert()
		val renewed = generateSelfSignedCert()
		val firstFile = File(listDir, "member-first.xml").apply {
			writeText(signed(compiledList(first), signer, signerCertificate))
		}
		val secondFile = File(listDir, "member-second.xml").apply {
			writeText(signed(compiledList(second), signer, signerCertificate))
		}
		val signal = TrustedListRefreshSignal()
		val cacheDir = cacheDirNamed("member-lists")
		val registry = euLotlStandIn(cacheDir, signerCertificate, firstFile, secondFile, signal = signal)
		val config = configWith(ValidationConfig(useEuLotl = true))
		certificatesUsed(registry, config) shouldContainExactlyInAnyOrder
			listOf(CertificateToken(first), CertificateToken(second))
		signal.undownloadedLists.value.shouldBeEmpty()

		secondFile.delete()
		firstFile.writeText(signed(compiledList(renewed), signer, signerCertificate))
		registry.forceRefreshAll() shouldBe null

		signal.undownloadedLists.value shouldBe listOf(otherListsHost)
		signal.lastFailure.value shouldBe null
		val cv = CommonCertificateVerifier()
		registry.composeInto(cv, config) shouldBe listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "1 trusted list", otherListsHost)
		)
		cv.trustedCertSources.certificates shouldContainExactlyInAnyOrder
			listOf(CertificateToken(renewed), CertificateToken(second))
		registry.hasIncompleteTrust() shouldBe true
	}

	test("a scheduled refresh names one of the EU LOTL's lists it cannot download, until a refresh of the source can") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val firstXml = signed(compiledList(generateSelfSignedCert()), signer, signerCertificate)
		val secondXml = signed(compiledList(generateSelfSignedCert()), signer, signerCertificate)
		val firstFile = File(listDir, "scheduled-member-first.xml").apply { writeText(firstXml) }
		val secondFile = File(listDir, "scheduled-member-second.xml").apply { writeText(secondXml) }
		val cacheDir = cacheDirNamed("scheduled-members")
		val signal = TrustedListRefreshSignal()
		val registry = euLotlStandIn(cacheDir, signerCertificate, firstFile, secondFile, signal = signal)
		registry.warmUp(useEuLotl = true, customTls = emptyList())
		val loadedAt = signal.lastRefreshAt.value.shouldNotBeNull()
		secondFile.delete()
		ageCachedCopies(cacheDir, 5.hours)

		registry.refreshAll()

		signal.undownloadedLists.value shouldBe listOf(otherListsHost)
		signal.lastFailure.value shouldBe null
		signal.lastRefreshAt.value.shouldNotBeNull() shouldBeGreaterThan loadedAt

		firstFile.delete()
		ageCachedCopies(cacheDir, 5.hours)
		registry.refreshAll()
		signal.lastFailure.value.shouldBeInstanceOf<TrustedListRefreshFailure.EuLotl>()
		signal.undownloadedLists.value shouldBe listOf(otherListsHost)

		firstFile.writeText(firstXml)
		secondFile.writeText(secondXml)
		registry.refreshAll()
		signal.undownloadedLists.value.shouldBeEmpty()
	}

	test("a web page in place of one of the EU LOTL's lists leaves that list its trust, and the refresh names it") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val first = generateSelfSignedCert()
		val second = generateSelfSignedCert()
		val firstFile = File(listDir, "page-member-first.xml").apply {
			writeText(signed(compiledList(first), signer, signerCertificate))
		}
		val secondFile = File(listDir, "page-member-second.xml").apply {
			writeText(signed(compiledList(second), signer, signerCertificate))
		}
		val cacheDir = cacheDirNamed("page-members")
		val signal = TrustedListRefreshSignal()
		val registry = euLotlStandIn(cacheDir, signerCertificate, firstFile, secondFile, signal = signal)
		registry.warmUp(useEuLotl = true, customTls = emptyList())
		secondFile.writeText("<html><body>Moved</body></html>")
		ageCachedCopies(cacheDir, 5.hours)

		registry.refreshAll()

		signal.undownloadedLists.value shouldBe listOf(otherListsHost)
		signal.lastFailure.value shouldBe null
		listOf(registry, euLotlStandIn(cacheDir, signerCertificate, firstFile, secondFile)).forEach {
			certificatesUsed(it, euLotlConfig) shouldContainExactlyInAnyOrder
				listOf(CertificateToken(first), CertificateToken(second))
		}
	}

	test("a start names one of the EU LOTL's lists it cannot download, though an older copy supplies its trust") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val first = generateSelfSignedCert()
		val second = generateSelfSignedCert()
		val firstFile = File(listDir, "start-member-first.xml").apply {
			writeText(signed(compiledList(first), signer, signerCertificate))
		}
		val secondFile = File(listDir, "start-member-second.xml").apply {
			writeText(signed(compiledList(second), signer, signerCertificate))
		}
		val cacheDir = cacheDirNamed("start-members")
		euLotlStandIn(cacheDir, signerCertificate, firstFile, secondFile).warmUp(true, emptyList())
		secondFile.delete()
		ageCachedCopies(cacheDir, 5.hours)
		val signal = TrustedListRefreshSignal()
		val restarted = euLotlStandIn(cacheDir, signerCertificate, firstFile, secondFile, signal = signal)

		val used = certificatesUsed(restarted, euLotlConfig)

		used shouldContainExactlyInAnyOrder listOf(CertificateToken(first), CertificateToken(second))
		signal.undownloadedLists.value shouldBe listOf(otherListsHost)
		signal.lastFailure.value shouldBe null
	}

	/** The lines among [events] that say a list was downloaded but could not be used. */
	fun unusableLines(events: List<ILoggingEvent>): List<ILoggingEvent> =
		events.filter { it.formattedMessage.startsWith("Could not use ") }

	test("a refresh names the EU LOTL's lists it downloaded but could not use, until a refresh of the source can") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val otherSigner = generateKeyPair()
		val good = generateSelfSignedCert()
		val usableXml = signed(compiledList(good), signer, signerCertificate)
		val usable = File(listDir, "used-member.xml").apply { writeText(usableXml) }
		val unverified = File(listDir, "unverified-member.xml").apply {
			writeText(
				signed(
					compiledList(generateSelfSignedCert()),
					otherSigner,
					selfSignedCertificate(otherSigner, "Another Signer"),
				)
			)
		}
		val unreadable = File(listDir, "unreadable-member.xml").apply {
			writeText(signed("<notice><text>Moved</text></notice>", signer, signerCertificate))
		}
		val unusable = listOf(
			unverifiedSignatureWarning(otherListsHost),
			unreadableContentWarning(otherListsHost),
		)
		val cacheDir = cacheDirNamed("unusable-members")
		val signal = TrustedListRefreshSignal()
		val registry =
			euLotlStandIn(cacheDir, signerCertificate, usable, unverified, unreadable, signal = signal)

		val events = eventsLoggedDuring {
			registry.warmUp(useEuLotl = true, customTls = emptyList())
			signal.unusableLists.value shouldBe unusable
			ageCachedCopies(cacheDir, 5.hours)
			registry.refreshAll()
		}

		signal.unusableLists.value shouldBe unusable
		signal.undownloadedLists.value.shouldBeEmpty()
		signal.lastFailure.value shouldBe null
		certificatesUsed(registry, euLotlConfig) shouldBe listOf(CertificateToken(good))
		unusableLines(events).map { it.level } shouldBe listOf(Level.WARN, Level.WARN, Level.DEBUG, Level.DEBUG)

		listOf(usable, unverified, unreadable).forEach { it.delete() }
		ageCachedCopies(cacheDir, 5.hours)
		registry.refreshAll()
		signal.lastFailure.value.shouldBeInstanceOf<TrustedListRefreshFailure.EuLotl>()
		signal.unusableLists.value shouldBe unusable

		listOf(usable, unverified, unreadable).forEach { it.writeText(usableXml) }
		registry.refreshAll()
		signal.unusableLists.value.shouldBeEmpty()
	}

	test("a hard refresh reports the EU LOTL's lists it could not use, and leaves saying so to who asked for it") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val usable = File(listDir, "hard-used-member.xml").apply {
			writeText(signed(compiledList(generateSelfSignedCert()), signer, signerCertificate))
		}
		val unverified = File(listDir, "hard-unverified-member.xml").apply {
			writeText(compiledList(generateSelfSignedCert()))
		}
		val signal = TrustedListRefreshSignal()
		val registry =
			euLotlStandIn(cacheDirNamed("hard-unusable"), signerCertificate, usable, unverified, signal = signal)

		val events = eventsLoggedDuring {
			registry.warmUp(useEuLotl = true, customTls = emptyList(), beforeHardRefresh = true)
			registry.forceRefreshAll() shouldBe null
		}

		signal.unusableLists.value shouldBe listOf(unverifiedSignatureWarning(otherListsHost))
		unusableLines(events).map { it.level } shouldBe listOf(Level.DEBUG, Level.DEBUG)
		events.filter { it.level.isGreaterOrEqual(Level.WARN) }.shouldBeEmpty()
	}

	test("a warm-up lets go of a list the configuration no longer uses, so it is neither refreshed nor reported") {
		val registry = isolatedRegistry()
		registry.warmUp(useEuLotl = false, customTls = listOf(listWithSigningCert(File(certDir, "let-go.cer").path)))
		registry.hasIncompleteTrust() shouldBe true

		val events = eventsLoggedDuring { registry.warmUp(useEuLotl = false, customTls = emptyList()) }

		events.single { it.level == Level.INFO }.formattedMessage shouldContain "https://tl.omnisign.test/tl.xml"
		registry.hasIncompleteTrust() shouldBe false
		registry.forceRefreshAll() shouldBe null
	}

	test("the log names a list by its name and its address, without the credentials in the address") {
		val registry = isolatedRegistry()
		val withCredentials =
			CustomTrustedListConfig("shared-tl", "http://user:secret@127.0.0.1:1/path?key=token#x", null)
		val plain = CustomTrustedListConfig("plain-tl", "http://127.0.0.1:1/path", null)

		val events = eventsLoggedDuring {
			registry.warmUp(useEuLotl = false, customTls = listOf(withCredentials, plain))
			registry.forceRefreshAll()
			registry.warmUp(useEuLotl = false, customTls = emptyList())
		}

		val logged = events.map { it.formattedMessage }
		for (label in listOf("'shared-tl' (http://...@127.0.0.1:1/path?...)", "'plain-tl' (http://127.0.0.1:1/path)")) {
			logged.forOne { it shouldContain "Hard-refreshing $label" }
			logged.forAtLeastOne { it shouldContain "onlineRefresh of $label took" }
			logged.forOne {
				it shouldContain "the configuration no longer uses"
				it shouldContain label
			}
		}
		events.forAll { event ->
			listOf("secret", "token", "user:", "#x").forEach { event.formattedMessage shouldNotContain it }
		}
	}

	test("a list is downloaded from the whole of its address, the query included") {
		val listed = generateSelfSignedCert()
		val content = compiledList(listed).encodeToByteArray()
		val asked = CopyOnWriteArrayList<String>()
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
			createContext("/") { exchange ->
				asked += "${exchange.requestURI}"
				exchange.sendResponseHeaders(200, content.size.toLong())
				exchange.responseBody.use { it.write(content) }
			}
			start()
		}
		val url = "http://127.0.0.1:${server.address.port}/lists/tl.xml?key=token"
		val registry = isolatedRegistry()
		val cv = CommonCertificateVerifier()

		val warnings = try {
			registry.composeInto(cv, customListConfig("keyed-tl", url, null)).also { registry.forceRefreshAll() }
		} finally {
			server.stop(0)
		}

		warnings.shouldBeEmpty()
		cv.trustedCertSources.certificates shouldBe listOf(CertificateToken(listed))
		asked.distinct() shouldBe listOf("/lists/tl.xml?key=token")
	}

	test("a warm-up keeps a list the configuration still uses as it is, without loading it again") {
		val listed = generateSelfSignedCert()
		val url = listUrl("kept.xml", compiledList(listed))
		val kept = CustomTrustedListConfig("kept-tl", url, null)
		val signal = TrustedListRefreshSignal()
		val registry = isolatedRegistry(signal)
		val dropped = listWithSigningCert(File(certDir, "dropped.cer").path)
		registry.warmUp(useEuLotl = false, customTls = listOf(kept, dropped))
		val loadedAt = signal.lastRefreshAt.value.shouldNotBeNull()

		registry.warmUp(useEuLotl = false, customTls = listOf(kept))

		signal.lastRefreshAt.value shouldBe loadedAt
		registry.hasIncompleteTrust() shouldBe false
		certificatesUsed(registry, customListConfig("kept-tl", url, null)) shouldBe listOf(CertificateToken(listed))
	}

	test("a warm-up lets go of the EU LOTL the configuration no longer uses, with the lists it could not download") {
		val signer = generateKeyPair()
		val signerCertificate = selfSignedCertificate(signer, "TL Signer")
		val member = File(listDir, "let-go-member.xml").apply {
			writeText(signed(compiledList(generateSelfSignedCert()), signer, signerCertificate))
		}
		val missing = File(listDir, "let-go-missing.xml")
		val signal = TrustedListRefreshSignal()
		val registry = euLotlStandIn(cacheDirNamed("let-go-lotl"), signerCertificate, member, missing, signal = signal)
		registry.warmUp(useEuLotl = true, customTls = emptyList())
		registry.euLotlTrustLoaded() shouldBe true
		signal.undownloadedLists.value shouldBe listOf(otherListsHost)

		registry.warmUp(useEuLotl = false, customTls = emptyList())

		registry.euLotlTrustLoaded() shouldBe false
		signal.undownloadedLists.value.shouldBeEmpty()
	}

	/** The threads that run trusted-list jobs, those of every registry in this JVM. */
	fun refreshThreads(): Set<Thread> =
		Thread.getAllStackTraces().keys.filterTo(mutableSetOf()) { it.name == "omnisign-tl-refresh" }

	test("shutdown stops the refresh threads even once every source has been let go of") {
		val before = refreshThreads()
		val registry = isolatedRegistry()
		val url = listUrl("threads.xml", compiledList(generateSelfSignedCert()))
		registry.warmUp(useEuLotl = false, customTls = listOf(CustomTrustedListConfig("threads-tl", url, null)))
		val started = refreshThreads() - before
		started.shouldNotBeEmpty()
		registry.warmUp(useEuLotl = false, customTls = emptyList())

		registry.shutdown()

		started.forEach { it.join(5_000) }
		started.filter { it.isAlive }.shouldBeEmpty()
	}

	test("points the EU LOTL's source at the EU LOTL, with the Official Journal certificates and pivots") {
		var sources = emptyList<LOTLSource>()
		val job = object : TLValidationJob() {
			override fun setListOfTrustedListSources(vararg listOfTrustedListSources: LOTLSource) {
				sources = listOfTrustedListSources.toList()
			}
		}

		TrustedSourceRegistry.pointAtEuLotl(job)

		val source = sources.single()
		source.url shouldBe DssServiceFactory.EU_LOTL_URL
		source.isPivotSupport shouldBe true
		source.certificateSource.certificates.shouldNotBeEmpty()
	}
}) {
	companion object {
		/** Generate a throwaway self-signed X.509 certificate for direct-trust tests. */
		fun generateSelfSignedCert(): X509Certificate = selfSignedCertificate(generateKeyPair())

		/** Generate a throwaway 2048-bit RSA key pair. */
		fun generateKeyPair(): KeyPair =
			KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

		/**
		 * Issue a self-signed X.509 certificate named [commonName] for [keyPair]. It is valid from a
		 * day ago for a year, so a signature made with the key now falls within its validity.
		 */
		fun selfSignedCertificate(keyPair: KeyPair, commonName: String = "Registry Test"): X509Certificate {
			val subject = X500Name("CN=$commonName")
			val now = Clock.System.now()
			val builder = JcaX509v3CertificateBuilder(
				subject,
				BigInteger.valueOf(System.nanoTime()),
				Date.from((now - 1.days).toJavaInstant()),
				Date.from((now + 365.days).toJavaInstant()),
				subject,
				keyPair.public,
			)
			val signer = JcaContentSignerBuilder("SHA256WithRSA").build(keyPair.private)
			return JcaX509CertificateConverter().getCertificate(builder.build(signer))
		}
	}
}

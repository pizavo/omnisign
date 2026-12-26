package cz.pizavo.omnisign.data.repository

import arrow.core.right
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TEST_KEY_SIZE
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x509.CRLReason
import org.bouncycastle.cert.ocsp.CertificateStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * A set-up in which [DssSigningRepository] signs for real, with the verifiers [DssServiceFactory]
 * builds and a [FileTrustStore], so that a spec can decide what the signer finds: which certificates
 * are trusted and whose CRL can be fetched.
 *
 * Two authorities are minted off the committed end-to-end CA, one for signers and one for the
 * timestamp server, so that each can be trusted without the other. Their CRLs and the timestamps
 * come from servers on the loopback interface, so nothing reaches the network.
 *
 * @property directory Where the PKCS#12 files and the trust stores are written; a temporary one.
 */
internal class LoopbackSigning(private val directory: File) : AutoCloseable {

	private val now = System.currentTimeMillis()

	private val root = KeyStore.getInstance("PKCS12").run {
		LoopbackSigning::class.java.getResourceAsStream("/e2e/ca.test.p12")!!.use { load(it, PASSWORD.toCharArray()) }
		val alias = aliases().nextElement()
		TestPki(getCertificate(alias) as X509Certificate, getKey(alias, PASSWORD.toCharArray()) as PrivateKey)
	}
	private val signers = authority("OmniSign Test Signer CA")
	private val timestamps = authority("OmniSign Test Timestamp CA")

	/** The certificate that issues a signer of [signer] unless it names another authority. */
	val signerCa: X509Certificate = signers.certificate

	/** An authority of signers beside [signerCa], none of whose certificates a CRL served here covers. */
	val unpublishedAuthority: TestPki.Leaf = authority("OmniSign Test CA Without A CRL")

	/** The authority that issues the certificate of [tsa], whose CRL is published at [TIMESTAMP_CRL]. */
	val timestampAuthority: TestPki.Leaf = timestamps

	/** The certificate that issues the certificate of [tsa]. */
	val timestampCa: X509Certificate = timestamps.certificate

	/** When the first CRLs of both authorities were issued: an hour before this set-up was made. */
	val crlsIssued: Instant = Instant.fromEpochMilliseconds(now) - 1.hours

	/** The times the next timestamps of [tsa] state, in this order. After them, each states when it was asked for. */
	val timestampTimes = ConcurrentLinkedQueue<Instant>()

	private val published = ConcurrentHashMap<String, ByteArray>()

	init {
		publish(SIGNER_CRL, signers)
		publish(TIMESTAMP_CRL, timestamps)
	}

	/** Serves what is in [published], and answers any other address, such as [MISSING_CRL], with 404. */
	private val crlServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			val crl = published[exchange.requestURI.path]
			exchange.sendResponseHeaders(if (crl == null) 404 else 200, crl?.size?.toLong() ?: -1)
			crl?.let { bytes -> exchange.responseBody.use { it.write(bytes) } }
			exchange.close()
		}
		start()
	}

	/** The certificate and key of [tsa]: [timestampCa] issued it, and its CRL can be fetched at [TIMESTAMP_CRL]. */
	val timestampServer: TestPki.Leaf = TestPki(timestamps.certificate, timestamps.privateKey).issueLeaf(
		"OmniSign Test Timestamp Server", daysFromNow(-3), daysFromNow(365),
		timeStamping = true, crlDistributionPoint = crlAddress(TIMESTAMP_CRL),
	)

	/** The timestamp server, which signs with [timestampServer]. */
	val tsa: LocalTestTsa = timestamping(timestampServer)

	/** The timestamp servers [tsaOf] has made. */
	private val otherServers = mutableListOf<LocalTestTsa>()

	/** The factory OmniSign builds its verifiers with, its trusted lists left unloaded. */
	val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))

	/** How many times a repository of [signing] has opened a token to sign with a key on it. */
	val tokensOpened = AtomicInteger()

	override fun close() {
		factory.shutdownTrustedSources()
		tsa.close()
		otherServers.forEach { it.close() }
		crlServer.stop(0)
	}

	/**
	 * A timestamp server beside [tsa], which states the [timestampTimes] too. [authority] issued its certificate,
	 * which is valid for [validForDays] days from now and whose CRL is published at [crl].
	 */
	fun tsaOf(authority: TestPki.Leaf, crl: String, validForDays: Int = 365): LocalTestTsa {
		publish(crl, authority)
		val server = TestPki(authority.certificate, authority.privateKey).issueLeaf(
			"OmniSign Other Timestamp Server", daysFromNow(-3), daysFromNow(validForDays),
			timeStamping = true, crlDistributionPoint = crlAddress(crl),
		)
		return timestamping(server).also { otherServers += it }
	}

	/** A timestamp server that signs with [server] and states the next of the [timestampTimes]. */
	private fun timestamping(server: TestPki.Leaf): LocalTestTsa = LocalTestTsa.start(
		server.p12,
		PASSWORD,
		genTime = { Date(timestampTimes.poll()?.toEpochMilliseconds() ?: System.currentTimeMillis()) },
	)

	/**
	 * Publish at [path], in place of what is there, a CRL of [authority] that was produced [age] ago and names
	 * a time [validFor] after that for the next one. It lists no certificate but that of [suspended], if there
	 * is one, as on hold since then.
	 */
	fun publish(
		path: String,
		authority: TestPki.Leaf,
		age: Duration = 1.hours,
		validFor: Duration = 31.days,
		suspended: TestPki.Leaf? = null,
	) {
		val producedAt = Clock.System.now() - age
		val thisUpdate = Date(producedAt.toEpochMilliseconds())
		published[path] = TestPki(authority.certificate, authority.privateKey).buildCrl(
			thisUpdate, Date((producedAt + validFor).toEpochMilliseconds()),
			revoked = listOfNotNull(suspended).associate { it.certificate.serialNumber to thisUpdate },
			reason = CRLReason.certificateHold,
		).encoded
	}

	/**
	 * Answer, at the OCSP address [path], that the certificate of [leaf] is good as of now, in a response that
	 * [responder] signs for the [authority] that issued both, or is. With [since] it states that it answers for the
	 * certificates that have expired since then too.
	 */
	fun answerOcsp(
		path: String,
		leaf: TestPki.Leaf,
		authority: TestPki.Leaf,
		responder: TestPki.Leaf,
		since: Instant? = null,
	) {
		published[path] = TestPki(authority.certificate, authority.privateKey).buildOcspResponse(
			leaf.certificate, CertificateStatus.GOOD, Date(), daysFromNow(5), responder,
			archiveCutoff = since?.let { Date(it.toEpochMilliseconds()) },
		)
	}

	/** Publish nothing at [path] any more, so that whoever asks for what was there gets a 404. */
	fun withdraw(path: String) {
		published.remove(path)
	}

	/**
	 * A signer named [commonName] with an RSA key of [keySize] bits, issued by [authority], whose certificate
	 * names the CRL at [crl] and is valid for [validForDays] days from now, or has expired when that is negative,
	 * unless [validTo] gives the end of its validity to the second. With [ocsp] it also names an OCSP responder
	 * at that path, which answers with 404 until [answerOcsp] gives it an answer. With [ocspSigning] it may sign
	 * such answers itself.
	 */
	fun signer(
		commonName: String,
		crl: String = SIGNER_CRL,
		authority: TestPki.Leaf = signers,
		keySize: Int = TEST_KEY_SIZE,
		validForDays: Int = 365,
		validTo: Date = daysFromNow(validForDays),
		ocsp: String? = null,
		ocspSigning: Boolean = false,
	): TestPki.Leaf =
		TestPki(authority.certificate, authority.privateKey).issueLeaf(
			commonName, daysFromNow(-3), validTo,
			crlDistributionPoint = crlAddress(crl), keySize = keySize,
			ocspResponder = ocsp?.let(::crlAddress), ocspSigning = ocspSigning,
		)

	/** The directory of a new trust store, which trusts [authorities] for every profile. */
	suspend fun trustStoreDirectory(vararg authorities: X509Certificate): File {
		val target = File(directory, "trust-${System.nanoTime()}").apply { mkdirs() }
		val store = FileTrustStore(target.toPath())
		authorities.forEach { check(store.add(TrustScope.Global, it.encoded, TrustedCertificateType.CA).isRight()) }
		return target
	}

	/** A new trust store, which trusts [authorities] for every profile. */
	suspend fun trusting(vararg authorities: X509Certificate): TrustStore =
		FileTrustStore(trustStoreDirectory(*authorities).toPath())

	/**
	 * A repository whose only token holds [leaf], which trusts what [trustStore] holds, judges the key
	 * of [leaf] by the expiration dates as they stand at [keyJudgedAt] and asks [detector] about the documents.
	 */
	fun signing(
		leaf: TestPki.Leaf,
		trustStore: TrustStore,
		keyJudgedAt: Instant = Instant.parse("2026-06-01T00:00:00Z"),
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
	): DssSigningRepository {
		val token = tokenOf(leaf)
		val entry = CertificateEntry(
			alias = aliasOf(leaf),
			subjectDN = leaf.certificate.subjectX500Principal.name,
			issuerDN = leaf.certificate.issuerX500Principal.name,
			serialNumber = leaf.certificate.serialNumber.toString(),
			validFrom = leaf.certificate.notBefore.toKotlinInstant(),
			validTo = leaf.certificate.notAfter.toKotlinInstant(),
			keyUsages = emptyList(),
			tokenInfo = token,
		)
		/** The token, opened anew and counted in [tokensOpened]. */
		fun signingToken(): SigningToken {
			tokensOpened.incrementAndGet()
			val dssToken = Pkcs12SignatureToken(File(token.path!!), KeyStore.PasswordProtection(PASSWORD.toCharArray()))
			return object : SigningToken {
				override fun getDssToken(): Any = dssToken
				override fun close() = dssToken.close()
			}
		}

		val tokenService = mockk<TokenService>()
		coEvery { tokenService.discoverTokens() } returns listOf(token).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.loadCertificatesSilent(any(), any()) } returns listOf(entry).right()
		coEvery { tokenService.getSigningToken(any(), any()) } answers { signingToken().right() }
		coEvery { tokenService.openSigningToken(any(), any()) } answers { signingToken().right() }

		return DssSigningRepository(
			tokenService, configRepository(), mockk<CredentialStore>(relaxed = true), factory,
			AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			trustStore, detector, Pkcs11SessionCache(),
			SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(),
			signingKeyCheckerAt(keyJudgedAt),
		)
	}

	/**
	 * A repository that extends and inspects documents, trusts what [trustStore] holds, caches in [cache],
	 * reads the configuration it is not given from [configuration] and asks [detector] about the documents.
	 */
	fun archiving(
		trustStore: TrustStore,
		cache: RenewalCheckCache = mockk(relaxed = true) { every { this@mockk.get(any()) } returns null },
		configuration: ConfigRepository = configRepository(),
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
	): DssArchivingRepository = DssArchivingRepository(
		configuration, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
		detector, trustStore, cache, SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
	)

	/**
	 * The renewal of the document in [file] by a job that has no other, and that brings up documents below B-LT
	 * only if it [promotes] them. It uses the repository [archiving] makes with the configuration it is given, which
	 * checks certificates as [validation] says.
	 */
	fun renewing(
		file: File,
		promotes: Boolean = true,
		validation: ValidationConfig = ValidationConfig(),
		archiving: (ConfigRepository) -> DssArchivingRepository,
	): RenewBatchUseCase {
		val kept = File(directory, "renewal-${System.nanoTime()}").apply { mkdirs() }
		val job = RenewalJob("archive", listOf(literalRenewalGlob(file.absolutePath)), promoteBelowLt = promotes)
		val configured = AppConfig(global = global(validation = validation), renewalJobs = mapOf(job.name to job))
		val configuration = mockk<ConfigRepository>()
		coEvery { configuration.getCurrentConfig() } returns configured
		coEvery { configuration.loadConfig() } returns configured.right()
		val repository = archiving(configuration)
		return RenewBatchUseCase(
			CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
			FileRenewalLock(File(kept, "renewal.lock").toPath()),
			FileRenewalRunRecordStore(File(kept, "renewal-run.json").toPath()),
		)
	}

	/** A configuration repository whose configuration is [global] alone. */
	fun configRepository(global: GlobalConfig = global()): ConfigRepository = mockk<ConfigRepository>().also {
		coEvery { it.getCurrentConfig() } returns AppConfig(global = global)
	}

	/** A configuration that signs at [level] with timestamps from [tsa], and uses no trusted list. */
	fun global(
		level: SignatureLevel = SignatureLevel.PADES_BASELINE_B,
		validation: ValidationConfig = ValidationConfig(),
	): GlobalConfig = GlobalConfig(
		defaultSignatureLevel = level,
		timestampServer = TimestampServerConfig(url = tsa.url),
		validation = validation.copy(useEuLotl = false),
	)

	/** The parameters that sign [input] with [leaf] under [config], at [level] or else at the configuration's. */
	fun parameters(
		leaf: TestPki.Leaf,
		level: SignatureLevel?,
		input: ByteArray = plainPdf(),
		config: ResolvedConfig = ResolvedConfig.resolve(global(), null, null).getOrNull()!!,
	) = SigningParameters(
		inputBytes = input,
		inputName = "contract.pdf",
		certificateAlias = aliasOf(leaf),
		signatureLevel = level,
		resolvedConfig = config,
	)

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/** The alias under which a repository of [signing] lists the certificate of [leaf]. */
	private fun aliasOf(leaf: TestPki.Leaf): String = pkcs11CertAlias(leaf.certificate, tokenOf(leaf))

	/** The PKCS#12 token [leaf] is found on, its file written to [directory]. */
	private fun tokenOf(leaf: TestPki.Leaf): TokenInfo {
		val file = File(directory, "${leaf.certificate.serialNumber}.p12").apply { if (!exists()) writeBytes(leaf.p12) }
		return TokenInfo(
			id = "file-${leaf.certificate.serialNumber}", name = file.name, type = TokenType.FILE,
			path = file.absolutePath, requiresPin = false,
		)
	}

	/** An authority named [commonName], issued by the committed end-to-end CA, whose CRL is not published. */
	fun authority(commonName: String): TestPki.Leaf =
		root.issueLeaf(commonName, daysFromNow(-3), daysFromNow(365), certificateAuthority = true)

	/** The address [crlServer] answers for [path]. */
	private fun crlAddress(path: String): String = "http://127.0.0.1:${crlServer.address.port}$path"

	/** The time [days] days after this set-up was made, or before it when they are negative. */
	private fun daysFromNow(days: Int): Date = Date(now + days * 86_400_000L)

	companion object {
		private const val PASSWORD = "test1234"

		/** The path at which the CRL of the timestamp server's authority is published. */
		const val TIMESTAMP_CRL = "/timestamps.crl"

		/** The path at which the CRL of the signers' authority is published. */
		const val SIGNER_CRL = "/signers.crl"

		/** The path of a CRL that cannot be fetched: the server answers it with 404. */
		const val MISSING_CRL = "/missing.crl"

		/** The path of an OCSP responder that never answers with anything but 404. */
		const val MISSING_OCSP = "/missing.ocsp"
	}
}

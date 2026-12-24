package cz.pizavo.omnisign.data.repository

import arrow.core.right
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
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
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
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

	/** The certificate that issues the certificate of [tsa]. */
	val timestampCa: X509Certificate = timestamps.certificate

	private val published = mapOf(
		SIGNER_CRL to TestPki(signers.certificate, signers.privateKey).crl(),
		TIMESTAMP_CRL to TestPki(timestamps.certificate, timestamps.privateKey).crl(),
	)

	/** Publishes the CRLs of both authorities, and answers any other address, such as [MISSING_CRL], with 404. */
	private val crlServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			val crl = published[exchange.requestURI.path]
			exchange.sendResponseHeaders(if (crl == null) 404 else 200, crl?.size?.toLong() ?: -1)
			crl?.let { bytes -> exchange.responseBody.use { it.write(bytes) } }
			exchange.close()
		}
		start()
	}

	/** The timestamp server, whose certificate [timestampCa] issued and whose CRL can be fetched. */
	val tsa: LocalTestTsa = LocalTestTsa.start(
		TestPki(timestamps.certificate, timestamps.privateKey).issueLeaf(
			"OmniSign Test Timestamp Server", daysFromNow(-3), daysFromNow(365),
			timeStamping = true, crlDistributionPoint = crlAddress(TIMESTAMP_CRL),
		).p12,
		PASSWORD,
	)

	/** The factory OmniSign builds its verifiers with, its trusted lists left unloaded. */
	val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))

	/** How many times a repository of [signing] has opened a token to sign with a key on it. */
	val tokensOpened = AtomicInteger()

	override fun close() {
		factory.shutdownTrustedSources()
		tsa.close()
		crlServer.stop(0)
	}

	/**
	 * A signer named [commonName] with an RSA key of [keySize] bits, issued by [authority], whose certificate
	 * names the CRL at [crl] and is valid for [validForDays] days from now, or has expired when that is negative.
	 */
	fun signer(
		commonName: String,
		crl: String = SIGNER_CRL,
		authority: TestPki.Leaf = signers,
		keySize: Int = 4096,
		validForDays: Int = 365,
	): TestPki.Leaf =
		TestPki(authority.certificate, authority.privateKey).issueLeaf(
			commonName, daysFromNow(-3), daysFromNow(validForDays),
			crlDistributionPoint = crlAddress(crl), keySize = keySize,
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
	 * A repository whose only token holds [leaf], which trusts what [trustStore] holds and judges the key
	 * of [leaf] by the expiration dates as they stand at [keyJudgedAt].
	 */
	fun signing(
		leaf: TestPki.Leaf,
		trustStore: TrustStore,
		keyJudgedAt: Instant = Instant.parse("2026-06-01T00:00:00Z"),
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
			trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(),
			SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(),
			signingKeyCheckerAt(keyJudgedAt),
		)
	}

	/**
	 * A repository that extends and inspects documents, trusts what [trustStore] holds, caches in [cache] and
	 * reads the configuration it is not given from [configuration].
	 */
	fun archiving(
		trustStore: TrustStore,
		cache: RenewalCheckCache = mockk(relaxed = true) { every { this@mockk.get(any()) } returns null },
		configuration: ConfigRepository = configRepository(),
	): DssArchivingRepository = DssArchivingRepository(
		configuration, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
		DocumentInputErrorDetector(), trustStore, cache, SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
	)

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

	/** An authority named [commonName], issued by the committed end-to-end CA. */
	private fun authority(commonName: String): TestPki.Leaf =
		root.issueLeaf(commonName, daysFromNow(-3), daysFromNow(365), certificateAuthority = true)

	/** An encoded CRL of this authority that lists no certificate, produced an hour ago. */
	private fun TestPki.crl(): ByteArray = buildCrl(Date(now - 3_600_000L), daysFromNow(30)).encoded

	/** The address [crlServer] answers for [path]. */
	private fun crlAddress(path: String): String = "http://127.0.0.1:${crlServer.address.port}$path"

	/** The time [days] days after this set-up was made, or before it when they are negative. */
	private fun daysFromNow(days: Int): Date = Date(now + days * 86_400_000L)

	companion object {
		private const val PASSWORD = "test1234"
		private const val TIMESTAMP_CRL = "/timestamps.crl"

		/** The path at which the CRL of the signers' authority is published. */
		const val SIGNER_CRL = "/signers.crl"

		/** The path of a CRL that cannot be fetched: the server answers it with 404. */
		const val MISSING_CRL = "/missing.crl"
	}
}

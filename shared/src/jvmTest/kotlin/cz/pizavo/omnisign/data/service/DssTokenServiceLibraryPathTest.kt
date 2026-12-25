package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.TokenInfo
import eu.europa.esig.dss.token.PasswordInputCallback
import eu.europa.esig.dss.token.Pkcs11SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.reflect.InvocationTargetException
import kotlin.io.path.Path
import kotlin.io.path.deleteExisting

/**
 * Verifies that the token [DssTokenService] opens has the JDK load the library at exactly the path of the token's
 * [TokenInfo], and that DSS configures it in every other respect as a token of its own. A library whose path the JDK
 * cannot hand to Windows is loaded by its short path ([SunPkcs11LibraryNames]), and a token whose library has none is
 * refused, however it is opened, with nothing asked of the user.
 *
 * Only the text of the configuration is read, by the JDK's own parser ([libraryReadBySunPkcs11]). The tokens' keys are
 * never read, so no PKCS#11 library is loaded, and the discovery and the probes are mocks, so no process is started.
 */
class DssTokenServiceLibraryPathTest : FunSpec({

	/** A token service that looks up the names of libraries in [libraryNames]. */
	fun service(libraryNames: SunPkcs11LibraryNames) = DssTokenService(
		mockk(),
		pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
		probeCache = mockk(),
		candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
		prober = mockk(),
		libraryNames = libraryNames,
	)

	val service = service(SunPkcs11LibraryNames(onWindows = false))
	val buildConfig = Pkcs11SignatureToken::class.java.getDeclaredMethod("buildConfig").apply { isAccessible = true }

	/** The SunPKCS#11 configuration of [token], which DSS hands to the JDK behind a `--`. */
	fun configurationOf(token: Any): String = buildConfig.invoke(token) as String

	/** The token whose library lies at [path]. */
	fun cardWith(path: String?) = TokenInfo(
		id = "pkcs11-PATH", name = "Card", type = TokenType.PKCS11,
		path = path, requiresPin = true, pkcs11SlotId = 5L,
	)

	/** The SunPKCS#11 configuration of the token that [service] opens for the library at [path]. */
	suspend fun configurationFor(path: String?, service: DssTokenService): String =
		configurationOf(service.openSigningToken(cardWith(path), "1234".sensitive()).shouldBeRight().getDssToken())

	/** A token service on a Czech Windows, which gives each file [shortPath] as its short path. */
	fun serviceOnCzechWindows(shortPath: String?) = service(
		SunPkcs11LibraryNames(onWindows = true, ansiCodePage = { 1250 }, shortPath = { shortPath }),
	)

	/** An empty file standing in for a library, in a folder with letters outside ASCII. */
	fun libraryOutsideAscii(): String =
		tempdir().resolve("Jiří").apply { mkdirs() }.resolve("token.dll").apply { writeText("") }.path

	for (path in listOf(
		"C:\\Program Files\\nCipher\\nfast\\toolkits\\pkcs11\\cknfast-64.dll",
		"\\\\server\\share\\new.dll",
		"C:\\Program Files (x86)\\Tomáš #1; 100 %\\\${user.home}\\token.dll",
		"/opt/a \"new\" card/\$ISA/back\\new.so",
	)) {
		test("a token is opened with the library at $path") {
			libraryReadBySunPkcs11("--" + configurationFor(path, service)) shouldBe path
		}
	}

	test("a token whose library the JDK cannot name to Windows is opened with the library at its short path") {
		val service = serviceOnCzechWindows("C:\\new\\JI10BB~1\\token.dll")

		val configuration = configurationFor(libraryOutsideAscii(), service)

		libraryReadBySunPkcs11("--$configuration") shouldBe "C:\\new\\JI10BB~1\\token.dll"
	}

	for (moved in listOf(false, true)) {
		test("a token is not configured with the full path of a library that lost its short one, moved: $moved") {
			var shortPath: String? = "C:\\JI10BB~1\\token.dll"
			val service = service(
				SunPkcs11LibraryNames(onWindows = true, ansiCodePage = { 1250 }, shortPath = { shortPath }),
			)
			val card = cardWith(libraryOutsideAscii())
			val token = service.openSigningToken(card, "1234".sensitive()).shouldBeRight().getDssToken()
			shortPath = null
			if (moved) Path(card.path.orEmpty()).deleteExisting()

			shouldThrow<InvocationTargetException> { configurationOf(token) }.targetException
				.shouldBeInstanceOf<IllegalStateException>().message shouldBe "The PKCS#11 library '${card.path}' " +
				"can no longer be loaded: it is gone, or Windows keeps no short name for it"
		}
	}

	for ((access, open) in listOf<Pair<String, suspend DssTokenService.(TokenInfo) -> OperationResult<Any>>>(
		"signed with" to { openSigningToken(it, "1234".sensitive()) },
		"listed with a stored PIN" to { loadCertificatesSilent(it, "1234".sensitive()) },
		"unlocked" to { loadCertificates(it, null) },
	)) {
		test("a token whose library the JDK can load by no name says so when it is $access, and no PIN is asked for") {
			val card = cardWith(libraryOutsideAscii())

			serviceOnCzechWindows(shortPath = null).open(card).shouldBeLeft() shouldBe
				SigningError.libraryNotLoadable(card.name)
		}
	}

	test("a token is configured as DSS configures its own, under a provider name no other token has") {
		val providerName = Regex("name = SmartCard[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

		for (path in listOf("/no/such/token.so", null)) {
			val opened = configurationFor(path, service)
			val dssOwn = configurationOf(Pkcs11SignatureToken(path, null as PasswordInputCallback?, 5, -1, null))

			opened.lines().first() shouldMatch providerName
			opened.lines().drop(1) shouldBe dssOwn.lines().drop(1)
			opened.lines().first() shouldNotBe configurationFor(path, service).lines().first()
		}
	}
})

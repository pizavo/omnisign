package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.TokenInfo
import eu.europa.esig.dss.token.PasswordInputCallback
import eu.europa.esig.dss.token.Pkcs11SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Verifies that the token [DssTokenService] opens has the JDK load the library at exactly the path of the token's
 * [TokenInfo], and that DSS configures it in every other respect as a token of its own.
 *
 * Only the text of the configuration is read, by the JDK's own parser ([libraryReadBySunPkcs11]). The tokens' keys are
 * never read, so no PKCS#11 library is loaded, and the discovery and the probes are mocks, so no process is started.
 */
class DssTokenServiceLibraryPathTest : FunSpec({

	val service = DssTokenService(
		mockk(),
		pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
		probeCache = mockk(),
		candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
		prober = mockk(),
	)
	val buildConfig = Pkcs11SignatureToken::class.java.getDeclaredMethod("buildConfig").apply { isAccessible = true }

	/** The SunPKCS#11 configuration of [token], which DSS hands to the JDK behind a `--`. */
	fun configurationOf(token: Any): String = buildConfig.invoke(token) as String

	/** The SunPKCS#11 configuration of the token the service opens for the library at [path]. */
	suspend fun configurationFor(path: String?): String {
		val card = TokenInfo(
			id = "pkcs11-PATH", name = "Card", type = TokenType.PKCS11,
			path = path, requiresPin = true, pkcs11SlotId = 5L,
		)
		return configurationOf(service.openSigningToken(card, "1234".sensitive()).shouldBeRight().getDssToken())
	}

	for (path in listOf(
		"C:\\Program Files\\nCipher\\nfast\\toolkits\\pkcs11\\cknfast-64.dll",
		"\\\\server\\share\\new.dll",
		"C:\\Program Files (x86)\\Tomáš #1; 100 %\\\${user.home}\\token.dll",
		"/opt/a \"new\" card/\$ISA/back\\new.so",
	)) {
		test("a token is opened with the library at $path") {
			libraryReadBySunPkcs11("--" + configurationFor(path)) shouldBe path
		}
	}

	test("a token is configured as DSS configures its own, under a provider name no other token has") {
		val providerName = Regex("name = SmartCard[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

		for (path in listOf("/no/such/token.so", null)) {
			val opened = configurationFor(path)
			val dssOwn = configurationOf(Pkcs11SignatureToken(path, null as PasswordInputCallback?, 5, -1, null))

			opened.lines().first() shouldMatch providerName
			opened.lines().drop(1) shouldBe dssOwn.lines().drop(1)
			opened.lines().first() shouldNotBe configurationFor(path).lines().first()
		}
	}
})

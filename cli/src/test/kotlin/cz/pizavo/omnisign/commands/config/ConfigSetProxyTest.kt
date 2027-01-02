package cz.pizavo.omnisign.commands.config

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.koin.dsl.module

/**
 * Behavioural tests for the proxy options of the [ConfigSet] command: the proxy they save, the
 * password they store in the keyring under a key naming the username, the host and the port, and
 * never in the configuration, the stored password kept while the proxy and the username stay the
 * same and left behind, with a warning, when either changes, the password asked for before the
 * timestamp server's is stored, and the options they refuse, with nothing saved, nothing stored and
 * no password asked for. The options go onto the proxy as it is stored when they are saved.
 */
class ConfigSetProxyTest : FunSpec({

	val configRepository: ConfigRepository = mockk()
	val setGlobalConfig: SetGlobalConfigUseCase = mockk()
	val credentialStore: CredentialStore = mockk(relaxed = true)
	val passwordCallback: PasswordCallback = mockk(relaxed = true)

	extension(
		KoinExtension(
			module {
				single { configRepository }
				single { setGlobalConfig }
				single { credentialStore }
				single { passwordCallback }
			},
			mode = KoinLifecycleMode.Test,
		)
	)

	beforeTest {
		clearMocks(configRepository, setGlobalConfig, credentialStore, passwordCallback)
		every { credentialStore.isPersistent } returns true
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()
		coEvery { configRepository.loadConfig() } coAnswers { configRepository.getCurrentConfig().right() }
		coEvery { setGlobalConfig(any()) } returns Unit.right()
	}

	val stored = HttpProxyConfig(
		host = "proxy.example",
		port = 3128,
		username = "alice",
		credentialKey = "alice@proxy.example:3128",
		bypassHosts = listOf("*.corp.example"),
	)

	val bothPasswords = arrayOf(
		"--timestamp-url", "https://tsa.example.com", "--timestamp-username", "tsa-user", "--timestamp-password", "-",
		"--proxy-password", "-",
	)
	val timestampPrompt = LocalizableText.Literal("Timestamp server password")
	val proxyPrompt = LocalizableText.Literal("Proxy password")

	/**
	 * Run `config set` with [args] against a global configuration whose proxy is [base], and return the
	 * result with the global configuration the command would save, or `null` when it saved none. By the time of the
	 * save, another program has made the proxy [meanwhile].
	 */
	fun configSet(
		vararg args: String,
		base: HttpProxyConfig? = null,
		meanwhile: HttpProxyConfig? = base,
	): Pair<CliktCommandTestResult, GlobalConfig?> {
		val global = GlobalConfig(proxy = base)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = global)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "set", *args))

		return result to if (update.isCaptured) update.captured(GlobalConfig(proxy = meanwhile)) else null
	}

	/** Check that [result] refused the options with [reason], saving nothing and storing no password. */
	fun refused(result: CliktCommandTestResult, reason: String) {
		result.statusCode shouldBe 1
		result.stderr shouldContain reason
		result.stderr shouldContain "nothing was saved"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
	}

	test("saves the proxy it is given and stores its password in the keyring, never in the configuration") {
		val (result, saved) = configSet(
			"--proxy-host", " proxy.example ", "--proxy-port", "3128", "--proxy-username", "alice",
			"--proxy-password", "s3cret", "--proxy-bypass", "*.corp.example", "--proxy-bypass", "ocsp.example",
		)

		result.statusCode shouldBe 0
		saved?.proxy shouldBe HttpProxyConfig(
			host = "proxy.example",
			port = 3128,
			username = "alice",
			credentialKey = "alice@proxy.example:3128",
			bypassHosts = listOf("*.corp.example", "ocsp.example"),
		)
		verify {
			credentialStore.setPassword(
				HttpProxyConfig.CREDENTIAL_SERVICE, "alice@proxy.example:3128", "s3cret".sensitive()
			)
		}
		result.output shouldNotContain "s3cret"
		result.stderr shouldNotContain "s3cret"
	}

	test("puts the options onto the proxy as another program has changed it by the time of the save") {
		val other = HttpProxyConfig(
			host = "other.example", port = 8080, username = "bob", credentialKey = "bob@other.example:8080",
		)

		configSet("--proxy-bypass", "ocsp.example", base = stored, meanwhile = other).second?.proxy shouldBe
			other.copy(bypassHosts = listOf("ocsp.example"))
		configSet("-H", "SHA512", base = stored, meanwhile = other).second?.proxy shouldBe other
		configSet("-H", "SHA512", base = stored, meanwhile = null).second?.proxy shouldBe null
		configSet("--clear-proxy", base = stored, meanwhile = other).second?.proxy shouldBe null
	}

	test("names no password for the proxy another program has chosen since the password was stored for the old one") {
		val other = HttpProxyConfig(
			host = "other.example", port = 8080, username = "alice", credentialKey = "alice@other.example:8080",
		)

		val (result, saved) = configSet("--proxy-password", "s3cret", base = stored, meanwhile = other)

		result.statusCode shouldBe 0
		verify {
			credentialStore.setPassword(
				HttpProxyConfig.CREDENTIAL_SERVICE, "alice@proxy.example:3128", "s3cret".sensitive()
			)
		}
		saved?.proxy shouldBe other
	}

	test("refuses the options when another program has removed the proxy they change") {
		shouldThrow<ProgramResult> {
			configSet("--proxy-bypass", "ocsp.example", base = stored, meanwhile = null)
		}.statusCode shouldBe 1
	}

	test("asks for the password with hidden input when it is given as -") {
		every { passwordCallback.requestPassword(any(), any()) } returns "typed".sensitive()

		val (result, saved) = configSet("--proxy-password", "-", base = stored)

		result.statusCode shouldBe 0
		verify {
			passwordCallback.requestPassword(
				LocalizableText.Literal("Proxy password"),
				LocalizableText.Literal("Proxy Password"),
			)
		}
		verify {
			credentialStore.setPassword(
				HttpProxyConfig.CREDENTIAL_SERVICE, "alice@proxy.example:3128", "typed".sensitive()
			)
		}
		saved?.proxy shouldBe stored
	}

	test("keeps the stored proxy and its password when no proxy option is given") {
		val (result, saved) = configSet("--hash-algorithm", "SHA512", base = stored)

		result.statusCode shouldBe 0
		saved?.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		saved?.proxy shouldBe stored
	}

	test("changes only what it is given, keeping the stored password for the same proxy and username") {
		val (result, saved) =
			configSet("--proxy-host", "PROXY.example", "--proxy-bypass", "ocsp.example", base = stored)

		result.statusCode shouldBe 0
		saved?.proxy shouldBe stored.copy(host = "PROXY.example", bypassHosts = listOf("ocsp.example"))
		result.stderr shouldNotContain "not sent"
	}

	test("leaves the stored password behind, and says so, when the port or the username changes") {
		mapOf(
			listOf("--proxy-port", "8080") to "alice at proxy.example:8080",
			listOf("--proxy-username", "bob") to "bob at proxy.example:3128",
		).forEach { (options, now) ->
			withClue(options) {
				val (result, saved) = configSet(*options.toTypedArray(), base = stored)

				result.statusCode shouldBe 0
				saved?.proxy?.credentialKey.shouldBeNull()
				result.stderr shouldContain
					"The proxy password stored for alice at proxy.example:3128 is not sent for $now"
				result.stderr shouldContain "--proxy-password"
			}
		}
	}

	test("the key of another proxy's password is dropped by a change, which does not call it stored for this one") {
		val imported = stored.copy(host = "other.example")

		val (result, saved) = configSet("--proxy-bypass", "ocsp.example", base = imported)
		val (passwordResult, withPassword) = configSet("--proxy-password", "s3cret", base = imported)

		result.statusCode shouldBe 0
		saved?.proxy shouldBe imported.copy(credentialKey = null, bypassHosts = listOf("ocsp.example"))
		result.stderr shouldContain
				"belongs to another proxy or username, so it is not sent for alice at other.example:3128"
		result.stderr shouldContain "--proxy-password"
		result.stderr shouldNotContain "stored for alice"
		withPassword?.proxy shouldBe imported.copy(credentialKey = "alice@other.example:3128")
		passwordResult.stderr shouldNotContain "not sent"
	}

	test("an empty username removes the username and the password") {
		val (result, saved) = configSet("--proxy-username", "", base = stored)

		result.statusCode shouldBe 0
		saved?.proxy shouldBe stored.copy(username = null, credentialKey = null)
		result.stderr shouldNotContain "not sent"
	}

	test("--clear-proxy-bypass removes every bypassed host, and --clear-proxy the proxy") {
		val (bypassResult, withoutBypass) = configSet("--clear-proxy-bypass", base = stored)
		val (clearResult, withoutProxy) = configSet("--clear-proxy", base = stored)

		bypassResult.statusCode shouldBe 0
		withoutBypass?.proxy shouldBe stored.copy(bypassHosts = emptyList())
		clearResult.statusCode shouldBe 0
		withoutProxy?.proxy.shouldBeNull()
	}

	test("refuses a clear flag given with an option that sets what it removes") {
		refused(
			configSet("--clear-proxy", "--proxy-host", "other.example", "--proxy-password", "-", base = stored).first,
			"--clear-proxy removes what --proxy-host and --proxy-password would set",
		)
		refused(
			configSet("--clear-proxy-bypass", "--proxy-bypass", "ocsp.example", base = stored).first,
			"--clear-proxy-bypass removes what --proxy-bypass would set",
		)
	}

	test("refuses a proxy without a host or a port, given or stored") {
		refused(configSet("--proxy-port", "3128").first, "No proxy host is set")
		refused(configSet("--proxy-host", "proxy.example", "--proxy-password", "-").first, "No proxy port is set")
		refused(configSet("--proxy-host", "  ", "--proxy-port", "3128").first, "No proxy host is set")
	}

	test("refuses a host given with a scheme or a port, and a port out of range") {
		refused(configSet("--proxy-host", "http://proxy.example", "--proxy-port", "3128").first, "is not a host name")
		refused(configSet("--proxy-host", "proxy.example:3128", "--proxy-port", "3128").first, "is not a host name")
		refused(configSet("--proxy-port", "0", base = stored).first, "The proxy port 0 is not between 1 and 65535")
		refused(configSet("--proxy-port", "65536", base = stored).first, "The proxy port 65536 is not between")
	}

	test("refuses a bypass entry that is not a host name, *. and a domain, or *") {
		refused(
			configSet("--proxy-bypass", "ocsp.example", "--proxy-bypass", "*corp.example", base = stored).first,
			"'*corp.example' is not a host name",
		)
	}

	test("refuses a password while no username is given or stored") {
		refused(
			configSet("--proxy-password", "-", base = stored.copy(username = null, credentialKey = null)).first,
			"no proxy username is set",
		)
		refused(
			configSet("--proxy-username", "", "--proxy-password", "s3cret", base = stored).first,
			"no proxy username",
		)
	}

	test("refuses to store the password when no keyring can keep it, without asking for it") {
		every { credentialStore.isPersistent } returns false

		refused(configSet("--proxy-password", "-", base = stored).first, "no keyring is available")
	}

	test("saves nothing, not even the other settings, when the keyring does not keep the password") {
		every { credentialStore.setPassword(any(), any(), any()) } returns
			ConfigurationError.passwordStoreFailed("Error code 1312", IllegalStateException("Keyring locked")).left()

		val (result, saved) = configSet("--hash-algorithm", "SHA512", "--proxy-password", "s3cret", base = stored)

		result.statusCode shouldBe 1
		result.stderr shouldContain "nothing was saved"
		result.stderr shouldContain "Details: Error code 1312"
		result.stderr shouldContain "Cause: Keyring locked"
		result.stderr shouldContain "If the keyring is locked, unlock it and run the command again."
		saved.shouldBeNull()
	}

	test("asks for the timestamp server's password and the proxy's before it stores either") {
		every { passwordCallback.requestPassword(timestampPrompt, any()) } returns "tsa-pw".sensitive()
		every { passwordCallback.requestPassword(proxyPrompt, any()) } returns "proxy-pw".sensitive()

		val (result, saved) = configSet(*bothPasswords, base = stored)

		result.statusCode shouldBe 0
		saved?.proxy shouldBe stored
		saved?.timestampServer?.credentialKey shouldBe "tsa-user@https://tsa.example.com"
		verifyOrder {
			passwordCallback.requestPassword(timestampPrompt, any())
			passwordCallback.requestPassword(proxyPrompt, any())
			credentialStore.setPassword(
				TimestampServerConfig.CREDENTIAL_SERVICE, "tsa-user@https://tsa.example.com", "tsa-pw".sensitive()
			)
			credentialStore.setPassword(
				HttpProxyConfig.CREDENTIAL_SERVICE, "alice@proxy.example:3128", "proxy-pw".sensitive()
			)
		}
	}

	test("says that it stored the timestamp server's password when the keyring does not keep the proxy's") {
		every { passwordCallback.requestPassword(proxyPrompt, any()) } returns "proxy-pw".sensitive()
		every { credentialStore.setPassword(HttpProxyConfig.CREDENTIAL_SERVICE, any(), any()) } returns
			ConfigurationError.passwordStoreFailed("Error code 1312").left()
		val outcomes = mapOf(
			"tsa-pw".sensitive() to
				"no setting was saved. Only the timestamp server password was stored in the keyring.",
			null to "nothing was saved.",
		)
		for ((typed, outcome) in outcomes) {
			every { passwordCallback.requestPassword(timestampPrompt, any()) } returns typed

			val (result, saved) = configSet(*bothPasswords, base = stored)

			result.statusCode shouldBe 1
			result.stderr.lines().first() shouldBe
				"❌ Failed to store the password in the system credential store, so $outcome"
			saved.shouldBeNull()
		}
	}

	test("says why the password of a username with a NUL, which only a file can give, is not stored") {
		val username = "alice\u0000"
		val key = HttpProxyConfig.credentialKeyFor("evil.example", 3128, username)
		every { credentialStore.setPassword(any(), key, any()) } returns
			ConfigurationError.passwordNameInvalid(key).left()

		val (result, saved) = configSet(
			"--proxy-password", "s3cret", base = HttpProxyConfig("evil.example", 3128, username, key),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "holds a hidden character (NUL), so nothing was saved"
		result.stderr shouldContain "'alice\\u0000@evil.example:3128'"
		result.stderr shouldNotContain "\u0000"
		saved.shouldBeNull()
	}

	test("a proxy whose username holds a NUL is saved without a password, and the warning shows the character") {
		val username = "alice@proxy.example:3128\u0000\u001b[2K"
		val key = HttpProxyConfig.credentialKeyFor("evil.example", 3128, username)

		val (result, saved) = configSet(
			"--proxy-bypass", "localhost", base = HttpProxyConfig("evil.example", 3128, username, key),
		)

		result.statusCode shouldBe 0
		saved?.proxy shouldBe HttpProxyConfig("evil.example", 3128, username, null, listOf("localhost"))
		result.stderr shouldContain "is not sent for alice@proxy.example:3128\\u0000\\u001b[2K at evil.example:3128"
		result.stderr shouldNotContain "\u0000"
		result.stderr shouldNotContain "\u001b[2K"
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("names the cause of a password the keyring did not keep only when the details do not already") {
		every { credentialStore.setPassword(any(), any(), any()) } returns
			ConfigurationError.passwordStoreFailed("Error code 1312", IllegalStateException("Error code 1312")).left()

		val (result, _) = configSet("--proxy-password", "s3cret", base = stored)

		result.stderr shouldContain "Details: Error code 1312"
		result.stderr shouldNotContain "Cause:"
	}
})

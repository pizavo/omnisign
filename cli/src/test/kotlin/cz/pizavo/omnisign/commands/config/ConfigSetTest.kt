package cz.pizavo.omnisign.commands.config

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.cli.withRelativeFile
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.koin.dsl.module

/**
 * Behavioral tests for the [ConfigSet] command, guarding the validation-related options against
 * silently becoming no-ops: both `--validation-policy` and `--check-revocation` were once declared
 * and reported as saved while never reaching the persisted [ValidationConfig]. The TSA password
 * tests pin that it goes to the keyring under a key naming the server and the user, that a stored
 * one is kept on the same server and left behind, with a warning, on another, that it is refused
 * rather than saved where no keyring could keep it, and that nothing is saved when the keyring does
 * not keep it. A URL or username given for a timestamp server reached over plain http is saved, and a
 * warning that its password goes in clear text follows on stderr. A configuration that
 * cannot be saved ends the command with status 1, and so does an expiry override whose date is not in
 * the form `YYYY-MM-DD` or that names no algorithm, before anything is saved.
 *
 * The custom validation policy is stored only with a policy file to validate against, given as
 * `--validation-policy-file` and stored absolute, or stored before; a file given with another policy
 * is refused too, since that policy would never use it.
 *
 * `--check-revocation` and `--use-eu-lotl` take yes/no, on/off and 1/0 as well as true/false, in any
 * case, and refuse any other value instead of keeping the stored one while reporting it saved.
 *
 * The clear flags remove the default encryption algorithm, the timestamp server, the algorithm levels with
 * the expiry overrides, or only the overrides, and `--remove-algo-expiry-override` one override. No option
 * writes a policy update date, so an expired algorithm is judged by the validation policy's own. A level for the
 * algorithms expired before that date other than `FAIL` is saved with a warning on stderr. A clear flag
 * given with an option that sets what it removes is refused, with nothing saved and no password asked for,
 * except that the flag that removes the expiry overrides takes new ones, which replace them. With no option at
 * all, nothing is saved either.
 *
 * A password is asked for and stored only once everything that can refuse the settings has been checked: the
 * options against each other, the stored configuration, and the default algorithms against the disabled ones.
 * They then go onto the settings as they are stored when they are saved, which another program may have changed by
 * that time.
 */
class ConfigSetTest : FunSpec({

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

	/**
	 * Run `config set` with [args] while the global settings are [base], and return what the command persists when
	 * another program has made them [meanwhile] by the time it saves.
	 */
	suspend fun applyConfigSetWhen(
		base: GlobalConfig,
		vararg args: String,
		meanwhile: GlobalConfig = base,
	): GlobalConfig {
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "set", *args))

		result.statusCode shouldBe 0
		return update.captured(meanwhile)
	}

	/**
	 * Run `config set` with [args] against a current configuration of [base], and return the
	 * [GlobalConfig] the command would persist, by applying the captured update lambda to [base].
	 */
	suspend fun applyConfigSet(vararg args: String, base: GlobalConfig = GlobalConfig()): GlobalConfig =
		applyConfigSetWhen(base, *args)

	/** The global settings with no other validation setting than the algorithm [constraints]. */
	fun globalWith(constraints: AlgorithmConstraintsConfig) =
		GlobalConfig(validation = ValidationConfig(algorithmConstraints = constraints))

	test("--check-revocation false is applied to the persisted validation config, and no policy with it") {
		val updated = applyConfigSet("--check-revocation", "false")

		updated.validation.checkRevocation shouldBe false
		updated.validation.policyType shouldBe null
		updated.validation.customPolicyPath shouldBe null
	}

	test("--validation-policy is applied to the persisted validation config, keeping the stored policy file") {
		val base = GlobalConfig(
			validation = ValidationConfig(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				customPolicyPath = "/policies/stored.xml",
			)
		)

		val updated = applyConfigSet("--validation-policy", "DEFAULT_ETSI", base = base)

		updated.validation.policyType shouldBe ValidationPolicyType.DEFAULT_ETSI
		updated.validation.customPolicyPath shouldBe "/policies/stored.xml"
	}

	test("--validation-policy CUSTOM_FILE validates against the policy file already stored") {
		val base = GlobalConfig(validation = ValidationConfig(customPolicyPath = "/policies/stored.xml"))

		val updated = applyConfigSet("--validation-policy", "CUSTOM_FILE", base = base)

		updated.validation.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
		updated.validation.customPolicyPath shouldBe "/policies/stored.xml"
	}

	test("--validation-policy-file stores the file as an absolute path and selects the custom policy") {
		withRelativeFile("policy.xml") { typed, stored ->
			val updated = applyConfigSet("--validation-policy-file", typed)

			updated.validation.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
			updated.validation.customPolicyPath shouldBe stored
		}
	}

	test("--validation-policy CUSTOM_FILE with --validation-policy-file stores that file") {
		withRelativeFile("policy.xml") { typed, stored ->
			val updated = applyConfigSet("--validation-policy", "CUSTOM_FILE", "--validation-policy-file", typed)

			updated.validation.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
			updated.validation.customPolicyPath shouldBe stored
		}
	}

	test("refuses the custom policy while no policy file is set, and saves nothing, not even the TSA password") {
		val result = Omnisign().test(
			listOf(
				"config", "set", "--validation-policy", "CUSTOM_FILE", "--timestamp-url", "https://tsa.example.com",
				"--timestamp-username", "tsa-user", "--timestamp-password", "secret",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ The CUSTOM_FILE policy validates against a policy file, and none is set, " +
			"so nothing was saved. Give the file with --validation-policy-file."
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("refuses a policy file given with another policy, and saves nothing") {
		withRelativeFile("policy.xml") { typed, _ ->
			val result = Omnisign().test(
				listOf("config", "set", "--validation-policy", "DEFAULT_ETSI", "--validation-policy-file", typed)
			)

			result.statusCode shouldBe 1
			result.stderr shouldContain "❌ --validation-policy-file is the file of the CUSTOM_FILE policy, and " +
				"--validation-policy selects DEFAULT_ETSI, so nothing was saved. Give only one of them."
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("refuses a policy file that does not exist, and saves nothing") {
		val result = Omnisign().test(listOf("config", "set", "--validation-policy-file", "no-such-policy.xml"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "does not exist"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("omitting the validation options leaves the existing values untouched") {
		val base = GlobalConfig(
			validation = ValidationConfig(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				checkRevocation = false,
			)
		)

		val updated = applyConfigSet("--use-eu-lotl", "false", base = base)

		updated.validation.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
		updated.validation.checkRevocation shouldBe false
		updated.validation.useEuLotl shouldBe false
	}

	test("--check-revocation and --use-eu-lotl take yes/no, on/off and 1/0 too, in any case") {
		val enabled = GlobalConfig(validation = ValidationConfig(checkRevocation = true, useEuLotl = true))
		val disabled = GlobalConfig(validation = ValidationConfig(checkRevocation = false, useEuLotl = false))

		val turnedOff = applyConfigSet("--check-revocation", "No", "--use-eu-lotl", "OFF", base = enabled)
		val turnedOn = applyConfigSet("--check-revocation", "TRUE", "--use-eu-lotl", "1", base = disabled)

		turnedOff.validation.checkRevocation shouldBe false
		turnedOff.validation.useEuLotl shouldBe false
		turnedOn.validation.checkRevocation shouldBe true
		turnedOn.validation.useEuLotl shouldBe true
	}

	test("refuses a value of --check-revocation or --use-eu-lotl that is not a boolean, and saves nothing") {
		for (option in listOf("--check-revocation", "--use-eu-lotl")) {
			val result = Omnisign().test(listOf("config", "set", option, "maybe"))

			result.statusCode shouldBe 1
			result.stderr shouldContain "invalid value for $option: maybe is not a valid boolean"
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("stores the TSA password in the keyring, keyed by the server's URL and the username") {
		val key = "tsa-user@https://tsa.example.com"

		val updated = applyConfigSet(
			"--timestamp-url", "https://tsa.example.com",
			"--timestamp-username", "tsa-user",
			"--timestamp-password", "s3cret",
		)

		verify { credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, "s3cret".sensitive()) }
		updated.timestampServer?.credentialKey shouldBe key
	}

	test("keys the TSA password by the URL and username already saved when neither is given") {
		val key = "tsa-user@https://tsa.example.com"
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", username = "tsa-user")
		)

		val updated = applyConfigSet("--timestamp-password", "s3cret", base = base)

		verify { credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, "s3cret".sensitive()) }
		updated.timestampServer?.credentialKey shouldBe key
		updated.timestampServer?.url shouldBe "https://tsa.example.com"
	}

	test("keeps the stored TSA password's key on the same server and for a renamed user, without a word") {
		val stored = TimestampServerConfig(
			url = "https://tsa.example.com/tsr",
			username = "tsa-user",
			credentialKey = "tsa-user@https://tsa.example.com/tsr",
		)
		val base = GlobalConfig(timestampServer = stored)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "set",
				"--timestamp-url", "https://TSA.example.com:443/other",
				"--timestamp-username", "renamed",
			)
		)

		result.statusCode shouldBe 0
		update.captured(base).timestampServer?.credentialKey shouldBe stored.credentialKey
		result.stderr shouldNotContain "is not sent to"
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("leaves the stored TSA password behind, and says so, when the URL moves to another server") {
		val stored = TimestampServerConfig(
			url = "https://tsa.example.com/tsr",
			username = "tsa-user",
			credentialKey = "tsa-user@https://tsa.example.com/tsr",
		)
		val base = GlobalConfig(timestampServer = stored)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "set", "--timestamp-url", "https://other.example.com"))

		result.statusCode shouldBe 0
		update.captured(base).timestampServer?.credentialKey shouldBe null
		result.stderr shouldContain "stored for https://tsa.example.com/tsr is not sent to https://other.example.com"
	}

	test("drops the key of another server's TSA password with a change of the timestamp server, and says so") {
		val foreign = TimestampServerConfig(
			url = "https://tsa.example.com/tsr",
			username = "tsa-user",
			credentialKey = "tsa-user@https://other.example.com/tsr",
		)
		val base = GlobalConfig(timestampServer = foreign)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		listOf("https://tsa.example.com/other", "https://other.example.com/tsr").forEach { url ->
			val result = Omnisign().test(listOf("config", "set", "--timestamp-url", url))

			result.statusCode shouldBe 0
			update.captured(base).timestampServer shouldBe foreign.copy(url = url, credentialKey = null)
			result.stderr shouldContain "belonged to another server, so it no longer names it and none is sent to $url."
		}
	}

	test("puts the options onto the settings as another program has changed them by the time of the save") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com", timeout = 5000)
		val base = GlobalConfig(
			timestampServer = tsa,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA384),
		)
		val meanwhile = base.copy(
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA,
			disabledHashAlgorithms = emptySet(),
			timestampServer = tsa.copy(url = "https://other.example.com", hashAlgorithm = HashAlgorithm.SHA512),
			validation = ValidationConfig(checkRevocation = false),
			proxy = HttpProxyConfig(host = "proxy.example", port = 3128),
		)

		val updated = applyConfigSetWhen(
			base, "-H", "SHA512", "--timestamp-timeout", "9000", "--use-eu-lotl", "false", meanwhile = meanwhile,
		)

		updated shouldBe meanwhile.copy(
			defaultHashAlgorithm = HashAlgorithm.SHA512,
			timestampServer = meanwhile.timestampServer?.copy(timeout = 9000),
			validation = meanwhile.validation.copy(useEuLotl = false),
		)
	}

	test("names no password for the server another program has chosen since the password was stored for the old one") {
		val old = TimestampServerConfig(
			url = "https://tsa.example.com", username = "tsa-user", credentialKey = "tsa-user@https://tsa.example.com",
		)
		val other = TimestampServerConfig(
			url = "https://other.example.com", username = "tsa-user",
			credentialKey = "tsa-user@https://other.example.com",
		)

		val updated = applyConfigSetWhen(
			GlobalConfig(timestampServer = old), "--timestamp-password", "s3cret",
			meanwhile = GlobalConfig(timestampServer = other),
		)

		verify {
			credentialStore.setPassword(
				TimestampServerConfig.CREDENTIAL_SERVICE, "tsa-user@https://tsa.example.com", "s3cret".sensitive()
			)
		}
		updated.timestampServer shouldBe other
	}

	test("refuses the custom policy when another program has removed its file meanwhile") {
		val base = GlobalConfig(validation = ValidationConfig(customPolicyPath = "/policies/stored.xml"))

		shouldThrow<ProgramResult> {
			applyConfigSetWhen(base, "--validation-policy", "CUSTOM_FILE", meanwhile = GlobalConfig())
		}.statusCode shouldBe 1
	}

	test("saves nothing, not even the other settings, when the keyring does not keep the TSA password") {
		every { credentialStore.setPassword(any(), any(), any()) } returns
			ConfigurationError.passwordStoreFailed("Error code 1312").left()

		val result = Omnisign().test(
			listOf(
				"config", "set", "--hash-algorithm", "SHA512", "--timestamp-url", "https://tsa.example.com",
				"--timestamp-username", "tsa-user", "--timestamp-password", "s3cret",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to store the password in the system credential store"
		result.stderr shouldContain "nothing was saved"
		result.stderr shouldContain "Error code 1312"
		result.stderr shouldContain "OMNISIGN_TIMESTAMP_PASSWORD"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("saves nothing, and stores no TSA password, while no timestamp server URL is set") {
		val result = Omnisign().test(
			listOf(
				"config", "set", "--hash-algorithm", "SHA512",
				"--timestamp-username", "tsa-user", "--timestamp-password", "s3cret",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("saves nothing while a TSA option is given and no timestamp server URL is given or stored") {
		val settings = listOf(
			listOf("--timestamp-username", "tsa-user"),
			listOf("--timestamp-timeout", "60000"),
			listOf("--timestamp-hash-algorithm", "SHA256"),
			listOf("--timestamp-password", "s3cret"),
			listOf("--timestamp-url", " "),
		)

		for (stored in listOf(null, TimestampServerConfig(url = ""))) {
			coEvery { configRepository.getCurrentConfig() } returns
				AppConfig(global = GlobalConfig(timestampServer = stored))
			for (setting in settings) {
				val result = Omnisign().test(listOf("config", "set") + setting)

				result.statusCode shouldBe 1
				result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
				result.stderr shouldNotContain "A profile"
			}
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("refuses a TSA password, asking for none and saving nothing, while no username is given or stored") {
		for (stored in listOf(null, TimestampServerConfig(url = "https://tsa.example.com"))) {
			coEvery { configRepository.getCurrentConfig() } returns
				AppConfig(global = GlobalConfig(timestampServer = stored))
			for (password in listOf("s3cret", "-")) {
				val result = Omnisign().test(
					listOf(
						"config", "set", "--timestamp-url", "https://tsa.example.com",
						"--timestamp-password", password,
					)
				)

				result.statusCode shouldBe 1
				result.stderr shouldContain "no timestamp server username is set, so nothing was saved"
				result.stderr shouldContain "--timestamp-username"
				result.stderr shouldNotContain "A profile"
			}
		}
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("keeps the stored timestamp server as it is when no TSA option is given") {
		val stored = TimestampServerConfig(
			url = "https://tsa.example.com",
			username = "tsa-user",
			credentialKey = "tsa-user@https://tsa.example.com",
			timeout = 5000,
		)

		val updated = applyConfigSet("--hash-algorithm", "SHA512", base = GlobalConfig(timestampServer = stored))

		updated.timestampServer shouldBe stored
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("asks for no TSA password it would refuse, while no timestamp server URL is set") {
		val result = Omnisign().test(
			listOf("config", "set", "--timestamp-username", "tsa-user", "--timestamp-password", "-")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("refuses to store the TSA password when no keyring can keep it") {
		every { credentialStore.isPersistent } returns false

		val result = Omnisign().test(
			listOf("config", "set", "--timestamp-username", "tsa-user", "--timestamp-password", "s3cret")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "no keyring is available"
		result.stderr shouldContain "OMNISIGN_TIMESTAMP_PASSWORD"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("stores no password, and asks for none, for settings the default algorithms refuse") {
		val base = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", username = "alice"),
		)
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		val refused = mapOf(
			listOf("--disable-hash-algorithm", "SHA256") to ConfigurationError.cannotDisableDefaultHash("SHA256"),
			listOf("-E", "RSA", "--disable-encryption-algorithm", "RSA") to
				ConfigurationError.cannotDisableDefaultEncryption("RSA"),
			listOf("--timestamp-hash-algorithm", "SHA384", "--disable-hash-algorithm", "SHA384") to
				ConfigurationError.cannotDisableTimestampHash("SHA384"),
		)
		val passwords = listOf(
			listOf("--timestamp-password", "-"),
			listOf(
				"--proxy-host", "proxy.example", "--proxy-port", "3128", "--proxy-username", "alice",
				"--proxy-password", "-",
			),
		)
		for ((args, error) in refused) for (password in passwords) {
			val result = Omnisign().test(listOf("config", "set") + args + password)

			result.statusCode shouldBe 1
			result.stderr.trim() shouldBe "❌ Failed to save configuration: ${error.message}"
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("stores no password, and asks for none, while the configuration cannot be read") {
		val unreadable = ConfigurationError.unreadable("/home/alice/.config/omnisign/config.json")
		coEvery { configRepository.loadConfig() } returns unreadable.left()

		val result = Omnisign().test(
			listOf(
				"config", "set", "--timestamp-url", "https://tsa.example.com", "--timestamp-username", "alice",
				"--timestamp-password", "-",
			)
		)

		result.statusCode shouldBe 1
		result.stderr.lines().first() shouldBe "❌ Failed to save configuration: ${unreadable.message}"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("does not prompt for a TSA password that no keyring could keep") {
		every { credentialStore.isPersistent } returns false

		val result = Omnisign().test(listOf("config", "set", "--timestamp-password", "-"))

		result.statusCode shouldBe 1
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
	}

	test("saves the other TSA settings without a keyring") {
		every { credentialStore.isPersistent } returns false

		val updated = applyConfigSet(
			"--timestamp-url", "https://tsa.example.com",
			"--timestamp-username", "tsa-user",
		)

		updated.timestampServer?.url shouldBe "https://tsa.example.com"
		updated.timestampServer?.username shouldBe "tsa-user"
	}

	test("--timestamp-hash-algorithm sets the timestamp hash algorithm and keeps the rest of the TSA settings") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", username = "tsa-user", timeout = 60000)
		)

		val updated = applyConfigSet("--timestamp-hash-algorithm", "SHA256", base = base)

		updated.timestampServer shouldBe base.timestampServer?.copy(hashAlgorithm = HashAlgorithm.SHA256)
	}

	test("a change to another TSA setting keeps the timestamp hash algorithm") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", hashAlgorithm = HashAlgorithm.SHA384)
		)

		val updated = applyConfigSet("--timestamp-timeout", "5000", base = base)

		updated.timestampServer?.hashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("saves the expiry overrides it is given, trimmed, with a key size or without one") {
		val updated = applyConfigSet(
			"--algo-expiry-override", "RIPEMD160=2030-01-01",
			"--algo-expiry-override", " RSA:1900 = 2030-12-31 ",
		)

		updated.validation.algorithmConstraints.expirationDateOverrides shouldBe
			mapOf("RIPEMD160" to "2030-01-01", "RSA:1900" to "2030-12-31")
	}

	test("refuses an expiry override whose date is not in the form YYYY-MM-DD, and saves nothing") {
		for (date in listOf("2030", "31.12.2030", "2030-02-30")) {
			val result = Omnisign().test(
				listOf("config", "set", "--check-revocation", "false", "--algo-expiry-override", "SHA1=$date")
			)

			result.statusCode shouldBe 1
			result.stderr shouldContain "invalid value for --algo-expiry-override: the date of SHA1, '$date', " +
				"is not in the form YYYY-MM-DD, such as 2030-12-31"
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("refuses an expiry override without an equals sign or without an algorithm, and saves nothing") {
		for (value in listOf("SHA1", "SHA1 2030-12-31", "=2030-12-31", " =2030-12-31")) {
			val result = Omnisign().test(listOf("config", "set", "--algo-expiry-override", value))

			result.statusCode shouldBe 1
			result.stderr shouldContain "invalid value for --algo-expiry-override: '$value' is not ALGORITHM=DATE " +
				"or ALGORITHM:KEY_SIZE=DATE, such as SHA256=2030-12-31"
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("saves nothing and points to the help when no option is given") {
		val result = Omnisign().test(listOf("config", "set"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "No options provided"
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("keeps the encryption algorithm and the algorithm levels no option sets, and sets those given") {
		val levels = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.IGNORE,
		)
		val base = globalWith(levels).copy(defaultEncryptionAlgorithm = EncryptionAlgorithm.ECDSA)

		applyConfigSet("--hash-algorithm", "SHA384", base = base) shouldBe
			base.copy(defaultHashAlgorithm = HashAlgorithm.SHA384)
		val updated = applyConfigSet(
			"-E", "RSA", "--algo-expiration-level-after-update", "WARN",
			base = base,
		)
		updated.defaultEncryptionAlgorithm shouldBe EncryptionAlgorithm.RSA
		updated.validation.algorithmConstraints shouldBe levels.copy(
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
		)
	}

	test("no algorithm option writes a policy update date, alone or with the others") {
		val options = listOf(
			listOf("--algo-expiration-level", "WARN"),
			listOf("--algo-expiration-level-after-update", "FAIL"),
			listOf("--algo-expiry-override", "RSA:1900=2030-12-31"),
			listOf("--remove-algo-expiry-override", "SHA1"),
			listOf("--clear-algo-expiry-overrides"),
			listOf("--clear-algo-constraints"),
		)
		val base = globalWith(AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("SHA1" to "2030-01-01")))

		for (args in options + listOf(options.take(3).flatten())) {
			withClue(args) {
				val constraints = applyConfigSet(*args.toTypedArray(), base = base).validation.algorithmConstraints

				constraints shouldNotBe base.validation.algorithmConstraints
				constraints.policyUpdateDate shouldBe null
			}
		}
	}

	test("saves a level that accepts the algorithms expired before the policy, and warns of it on stderr") {
		/** Run `config set` with [args] and return what was printed. */
		fun set(vararg args: String) = Omnisign().test(listOf("config", "set", *args))
		val accepted = "such as MD5 and SHA-1, are accepted from now on."

		for (level in listOf("WARN", "INFORM", "IGNORE")) {
			val result = set("--algo-expiration-level", level)

			result.statusCode shouldBe 0
			result.stdout shouldBe "✅ Global configuration updated.\n"
			result.stderr shouldContain accepted
		}
		for (args in listOf(
			arrayOf("--algo-expiration-level", "FAIL"),
			arrayOf("--algo-expiration-level-after-update", "WARN"),
			arrayOf("--algo-expiry-override", "RSA:1900=2030-12-31"),
		)) {
			val result = set(*args)

			result.statusCode shouldBe 0
			result.stderr shouldNotContain accepted
		}
		coVerify(exactly = 6) { setGlobalConfig(any()) }
	}

	test("does not warn of a level that could not be saved") {
		coEvery { setGlobalConfig(any()) } returns ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(listOf("config", "set", "--algo-expiration-level", "WARN"))

		result.statusCode shouldBe 1
		result.stderr shouldNotContain "are accepted from now on"
	}

	test("--clear-encryption-algorithm removes the default encryption algorithm, leaving it to the key") {
		val updated = applyConfigSet(
			"--clear-encryption-algorithm",
			base = GlobalConfig(defaultEncryptionAlgorithm = EncryptionAlgorithm.ECDSA),
		)

		updated.defaultEncryptionAlgorithm shouldBe null
	}

	test("--clear-timestamp removes the timestamp server without a word or a password prompt") {
		val stored = TimestampServerConfig(
			url = "https://tsa.example.com/tsr",
			username = "tsa-user",
			credentialKey = "tsa-user@https://tsa.example.com/tsr",
		)
		val base = GlobalConfig(timestampServer = stored, defaultHashAlgorithm = HashAlgorithm.SHA384)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "set", "--clear-timestamp"))

		result.statusCode shouldBe 0
		result.stderr shouldBe ""
		update.captured(base) shouldBe base.copy(timestampServer = null)
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("--clear-algo-constraints removes the levels and the overrides") {
		val constraints = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.IGNORE,
			expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
		)
		val base = GlobalConfig(
			validation = ValidationConfig(checkRevocation = false, algorithmConstraints = constraints),
		)

		val updated = applyConfigSet("--clear-algo-constraints", base = base)

		updated.validation shouldBe ValidationConfig(checkRevocation = false)
	}

	test("sets the signature level and takes the algorithms it enables off the disabled ones") {
		val base = GlobalConfig(
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA384, HashAlgorithm.SHA512),
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA, EncryptionAlgorithm.RSA),
		)

		val updated = applyConfigSet(
			"--signature-level", "PADES_BASELINE_LTA",
			"--enable-hash-algorithm", "SHA384", "--enable-encryption-algorithm", "DSA",
			base = base,
		)

		updated shouldBe base.copy(
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.RSA),
		)
	}

	test("--clear-algo-expiry-overrides removes every override and nothing else") {
		val levels = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
		)
		val withOverrides = levels.copy(expirationDateOverrides = mapOf("SHA1" to "2030-01-01"))

		applyConfigSet("--clear-algo-expiry-overrides", base = globalWith(withOverrides))
			.validation.algorithmConstraints shouldBe levels
		applyConfigSet("--clear-algo-expiry-overrides", base = globalWith(levels))
			.validation.algorithmConstraints shouldBe levels
	}

	test("--clear-algo-expiry-overrides with new overrides replaces the stored ones, as the help says") {
		val constraints = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationDateOverrides = mapOf("SHA1" to "2030-01-01", "RSA:1900" to "2030-12-31"),
		)

		val updated = applyConfigSet(
			"--clear-algo-expiry-overrides", "--algo-expiry-override", "SHA1=2028-06-30",
			base = globalWith(constraints),
		)

		updated.validation.algorithmConstraints shouldBe
			constraints.copy(expirationDateOverrides = mapOf("SHA1" to "2028-06-30"))
		val help = Omnisign().test(listOf("config", "set", "--help")).stdout.replace(Regex("\\s+"), " ")
		help shouldContain "A --clear-* flag is refused together with an option that sets what it removes"
		help shouldContain "--clear-algo-expiry-overrides is the exception: together with --algo-expiry-override, " +
			"the new overrides replace every stored one."
	}

	test("--remove-algo-expiry-override removes the overrides it names") {
		val constraints = AlgorithmConstraintsConfig(
			expirationDateOverrides =
				mapOf("RIPEMD160" to "2030-01-01", "RSA:1900" to "2030-12-31", "SHA1" to "2029-01-01"),
		)

		val updated = applyConfigSet(
			"--remove-algo-expiry-override", "RIPEMD160",
			"--remove-algo-expiry-override", " RSA:1900 ",
			base = globalWith(constraints),
		)

		updated.validation.algorithmConstraints shouldBe AlgorithmConstraintsConfig(
			expirationDateOverrides = mapOf("SHA1" to "2029-01-01"),
		)
	}

	test("--remove-algo-expiry-override of an override that is not set changes nothing and says so") {
		val constraints = AlgorithmConstraintsConfig(
			expirationDateOverrides = mapOf("SHA3_256" to "2030-01-01"),
		)
		val base = globalWith(constraints)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "set", "--remove-algo-expiry-override", "SHA3-256"))

		result.statusCode shouldBe 0
		update.captured(base) shouldBe base
		result.stderr shouldContain "No expiration date override is set for SHA3-256, so none was removed."
	}

	test("refuses a clear flag given with an option that sets what it removes, and saves nothing") {
		val clashes = mapOf(
			listOf("--clear-encryption-algorithm", "-E", "RSA") to
				"--clear-encryption-algorithm removes what --encryption-algorithm would set",
			listOf("--clear-timestamp", "--timestamp-url", "https://tsa.example.com", "--timestamp-password", "-") to
				"--clear-timestamp removes what --timestamp-url and --timestamp-password would set",
			listOf("--clear-timestamp", "--timestamp-username", "u", "--timestamp-timeout", "5") to
				"--clear-timestamp removes what --timestamp-username and --timestamp-timeout would set",
			listOf("--clear-timestamp", "--timestamp-hash-algorithm", "SHA256") to
				"--clear-timestamp removes what --timestamp-hash-algorithm would set",
			listOf("--clear-algo-constraints", "--algo-expiration-level", "WARN") to
				"--clear-algo-constraints removes what --algo-expiration-level would set",
			listOf("--clear-algo-constraints", "--algo-expiration-level-after-update", "WARN") to
				"--clear-algo-constraints removes what --algo-expiration-level-after-update would set",
			listOf("--clear-algo-constraints", "--algo-expiry-override", "SHA1=2030-01-01") to
				"--clear-algo-constraints removes what --algo-expiry-override would set",
			listOf("--remove-algo-expiry-override", "SHA1", "--algo-expiry-override", "SHA1=2030-01-01") to
				"--remove-algo-expiry-override removes the override of SHA1 that --algo-expiry-override would set",
		)
		for ((args, message) in clashes) {
			val result = Omnisign().test(listOf("config", "set") + args)

			result.statusCode shouldBe 1
			result.stderr.trim() shouldBe "❌ $message, so nothing was saved. Give only one of them."
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("takes a clear flag with options that set something else, and one override removed beside another set") {
		val base = globalWith(AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("SHA1" to "2029-01-01")))

		val updated = applyConfigSet(
			"--clear-encryption-algorithm", "--clear-timestamp", "--hash-algorithm", "SHA512",
			"--remove-algo-expiry-override", "SHA1", "--algo-expiry-override", "RIPEMD160=2030-01-01",
			base = base,
		)

		updated.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		updated.validation.algorithmConstraints shouldBe AlgorithmConstraintsConfig(
			expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
		)
	}

	test("refuses an override to remove that has a date or no name, and saves nothing") {
		for (value in listOf("SHA1=2030-12-31", "", " ")) {
			val result = Omnisign().test(listOf("config", "set", "--remove-algo-expiry-override", value))

			result.statusCode shouldBe 1
			result.stderr shouldContain "invalid value for --remove-algo-expiry-override: '$value' is not " +
				"ALGORITHM or ALGORITHM:KEY_SIZE, such as RIPEMD160 or RSA:1900"
		}
		coVerify(exactly = 0) { setGlobalConfig(any()) }
	}

	test("reports a configuration it could not save and exits non-zero") {
		coEvery { setGlobalConfig(any()) } returns ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(listOf("config", "set", "--check-revocation", "false"))

		result.statusCode shouldBe 1
		result.stderr.lines().first() shouldBe "❌ Failed to save configuration"
		result.stderr shouldContain "Details: disk full"
	}

	test("says what it could not save when the update is refused") {
		coEvery { setGlobalConfig(any()) } returns ConfigurationError.cannotDisableDefaultHash("SHA256").left()

		val result = Omnisign().test(listOf("config", "set", "--check-revocation", "false"))

		result.statusCode shouldBe 1
		result.stderr.lines().first() shouldBe
			"❌ Failed to save configuration: Cannot disable the default hash algorithm SHA256; change the default first"
	}

	test("saves a plain http URL for the stored username, then warns on stderr that its password goes in clear") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", username = "alice"),
		)
		val update = slot<GlobalConfig.() -> GlobalConfig>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)
		coEvery { setGlobalConfig(capture(update)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "set", "--timestamp-url", "http://tsa.example.com/tsr"))

		result.statusCode shouldBe 0
		update.captured(base).timestampServer?.url shouldBe "http://tsa.example.com/tsr"
		result.stdout shouldContain "Global configuration updated."
		result.stderr shouldContain "⚠️ The timestamp server http://tsa.example.com/tsr is reached over " +
				"plain http, so the password of 'alice' goes over the network in clear text with every request. " +
				"Use an https URL if the server offers one."
	}

	test("warns of clear text when only the username is given for a stored plain http timestamp server") {
		val base = GlobalConfig(timestampServer = TimestampServerConfig(url = "http://tsa.example.com"))
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = base)

		val result = Omnisign().test(listOf("config", "set", "--timestamp-username", "alice"))

		result.statusCode shouldBe 0
		result.stderr shouldContain "the password of 'alice' goes over the network in clear text"
	}

	test("gives no clear-text warning for an https server, nor when no timestamp server URL or username is given") {
		val overHttp = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "http://tsa.example.com", username = "alice"),
		)

		val overHttps = Omnisign().test(
			listOf("config", "set", "--timestamp-url", "https://tsa.example.com", "--timestamp-username", "alice")
		)
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = overHttp)
		val otherSetting = Omnisign().test(listOf("config", "set", "--hash-algorithm", "SHA512"))

		overHttps.statusCode shouldBe 0
		overHttps.stderr shouldNotContain "clear text"
		otherSetting.statusCode shouldBe 0
		otherSetting.stderr shouldNotContain "clear text"
	}

})

package cz.pizavo.omnisign.commands.config.profile

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_SERVER_NOTE
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_USERNAME_NOTE
import cz.pizavo.omnisign.cli.withRelativeFile
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.nulls.shouldNotBeNull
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
 * Behavioral tests for the [ProfileCreate] command, guarding the same failure mode
 * [cz.pizavo.omnisign.commands.config.ConfigSetTest] was written for: an option that is declared and
 * acknowledged on stdout while never reaching the persisted [ProfileConfig].
 *
 * Also pins the TSA credential handling, where the interesting rule is conditional — the password
 * only reaches the OS keychain when a username exists to key it by, the config file must never
 * carry the password itself, no profile is saved to refer to a password the keychain did not keep,
 * and a profile that is refused leaves none in it. A timestamp server reached over plain http with a
 * username is saved, and a warning that its password goes in clear text follows on stderr.
 *
 * Every refusal and failure exits with status 1, so a script that creates a profile and then signs
 * with it stops instead of signing without the settings it asked for.
 *
 * The custom validation policy is saved only with a policy file to validate against, the profile's
 * own, given as `--validation-policy-file` and stored absolute, or the global configuration's.
 */
class ProfileCreateTest : FunSpec({

	val configRepository: ConfigRepository = mockk()
	val manageProfile: ManageProfileUseCase = mockk()
	val credentialStore: CredentialStore = mockk(relaxed = true)
	val passwordCallback: PasswordCallback = mockk(relaxed = true)

	extension(
		KoinExtension(
			module {
				single { configRepository }
				single { manageProfile }
				single { credentialStore }
				single { passwordCallback }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(configRepository, manageProfile, credentialStore, passwordCallback)
		coEvery { configRepository.loadConfig() } returns AppConfig().right()
		coEvery { manageProfile.checkUpsert(any()) } returns Unit.right()
		every { credentialStore.isPersistent } returns true
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
	}

	/**
	 * Run `config profile create` with [args] and return the [ProfileConfig] it would persist.
	 */
	suspend fun createProfile(vararg args: String): ProfileConfig {
		val profile = slot<ProfileConfig>()
		coEvery { manageProfile.upsert(capture(profile)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "profile", "create", *args))

		result.statusCode shouldBe 0
		return profile.captured
	}

	test("refuses to create a profile that carries no settings") {
		val result = Omnisign().test(listOf("config", "profile", "create", "empty"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No settings specified"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("carries the algorithm and level overrides onto the persisted profile") {
		val profile = createProfile(
			"qualified",
			"--description", "Qualified signatures",
			"--hash-algorithm", "SHA512",
			"--encryption-algorithm", "ECDSA",
			"--signature-level", "PADES_BASELINE_LTA",
		)

		profile.name shouldBe "qualified"
		profile.description shouldBe "Qualified signatures"
		profile.hashAlgorithm shouldBe HashAlgorithm.SHA512
		profile.encryptionAlgorithm shouldBe EncryptionAlgorithm.ECDSA
		profile.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}

	test("collects the repeatable disable options into the profile's disabled sets") {
		val profile = createProfile(
			"strict",
			"--disable-hash-algorithm", "SHA256",
			"--disable-hash-algorithm", "SHA384",
			"--disable-encryption-algorithm", "DSA",
		)

		profile.disabledHashAlgorithms shouldBe setOf(HashAlgorithm.SHA256, HashAlgorithm.SHA384)
		profile.disabledEncryptionAlgorithms shouldBe setOf(EncryptionAlgorithm.DSA)
	}

	test("leaves the timestamp block unset when no TSA option is given") {
		val profile = createProfile("qualified", "--hash-algorithm", "SHA512")

		profile.timestampServer shouldBe null
	}

	test("builds the timestamp block from the TSA options") {
		val profile = createProfile(
			"qualified",
			"--timestamp-url", "https://tsa.example.com",
			"--timestamp-timeout", "5000",
		)

		profile.timestampServer?.url shouldBe "https://tsa.example.com"
		profile.timestampServer?.timeout shouldBe 5000
		profile.timestampServer?.hashAlgorithm shouldBe TimestampServerConfig.DEFAULT_HASH_ALGORITHM
	}

	test("sets the timestamp hash algorithm from --timestamp-hash-algorithm") {
		val profile = createProfile(
			"portuguese",
			"--timestamp-url", "http://ts.cartaodecidadao.pt/tsa/server",
			"--timestamp-hash-algorithm", "SHA256",
		)

		profile.timestampServer?.hashAlgorithm shouldBe HashAlgorithm.SHA256
	}

	test("defaults the timestamp timeout and hash algorithm when only the URL is given") {
		val profile = createProfile("qualified", "--timestamp-url", "https://tsa.example.com")

		profile.timestampServer?.url shouldBe "https://tsa.example.com"
		profile.timestampServer?.timeout shouldBe 30000
		profile.timestampServer?.username shouldBe null
		profile.timestampServer?.hashAlgorithm shouldBe TimestampServerConfig.DEFAULT_HASH_ALGORITHM
	}

	test("stores the TSA password in the credential store, never in the profile") {
		val profile = createProfile(
			"qualified",
			"--timestamp-url", "https://tsa.example.com",
			"--timestamp-username", "tsa-user",
			"--timestamp-password", "s3cret",
		)

		val key = "tsa-user@https://tsa.example.com"
		verify { credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, "s3cret".sensitive()) }
		profile.timestampServer?.credentialKey shouldBe key
	}

	test("saves no profile when the keyring does not keep the TSA password") {
		every { credentialStore.setPassword(any(), any(), any()) } returns
			ConfigurationError.passwordStoreFailed("Error code 1312").left()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "create", "qualified",
				"--timestamp-url", "https://tsa.example.com",
				"--timestamp-username", "tsa-user",
				"--timestamp-password", "s3cret",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "nothing was saved"
		result.stderr shouldContain "Error code 1312"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("stores no TSA password, and asks for none, for a profile that cannot be saved") {
		val checked = slot<ProfileConfig>()
		coEvery { manageProfile.checkUpsert(capture(checked)) } returns
			ConfigurationError.profileDisablesOwnTimestampHash("qualified", "SHA384").left()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "create", "qualified",
				"--timestamp-url", "https://tsa.example.com",
				"--timestamp-username", "tsa-user",
				"--timestamp-password", "-",
				"--timestamp-hash-algorithm", "SHA384",
				"--disable-hash-algorithm", "SHA384",
			)
		)

		result.statusCode shouldBe 1
		result.stderr.trim() shouldBe "❌ Failed to save profile: " +
			ConfigurationError.profileDisablesOwnTimestampHash("qualified", "SHA384").message
		checked.captured shouldBe ProfileConfig(
			name = "qualified",
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "tsa-user", hashAlgorithm = HashAlgorithm.SHA384
			),
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA384),
		)
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses to store the TSA password, without prompting, when no keyring can keep it") {
		every { credentialStore.isPersistent } returns false
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "create", "qualified",
				"--timestamp-username", "tsa-user",
				"--timestamp-password", "-",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "no keyring is available"
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("asks for no TSA password it would refuse, and creates nothing, when no timestamp server URL is given") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "create", "qualified",
				"--timestamp-username", "tsa-user",
				"--timestamp-password", "-",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("leaves validation unset so the profile inherits the global settings") {
		val profile = createProfile("qualified", "--hash-algorithm", "SHA512")

		profile.validation shouldBe null
	}

	test("carries the validation policy onto the persisted profile, inheriting every other validation setting") {
		val profile = createProfile("qualified", "--validation-policy", "DEFAULT_ETSI")

		profile.validation shouldBe ValidationConfig(policyType = ValidationPolicyType.DEFAULT_ETSI)
	}

	test("--validation-policy-file stores the file as an absolute path and selects the custom policy") {
		withRelativeFile("policy.xml") { typed, stored ->
			val profile = createProfile("qualified", "--validation-policy-file", typed)

			profile.validation shouldBe ValidationConfig(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				customPolicyPath = stored,
			)
		}
	}

	test("--validation-policy CUSTOM_FILE validates against the policy file of the global configuration") {
		coEvery { configRepository.loadConfig() } returns AppConfig(
			global = GlobalConfig(validation = ValidationConfig(customPolicyPath = "/policies/global.xml")),
		).right()

		val profile = createProfile("qualified", "--validation-policy", "CUSTOM_FILE")

		profile.validation shouldBe ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE)
	}

	test("refuses the custom policy while no policy file is set, and creates nothing, nor stores the TSA password") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "create", "qualified", "--validation-policy", "CUSTOM_FILE",
				"--timestamp-url", "https://tsa.example.com", "--timestamp-username", "tsa-user",
				"--timestamp-password", "s3cret",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ The CUSTOM_FILE policy validates against a policy file, and none is set, " +
			"so nothing was saved. Give the file with --validation-policy-file."
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("says that the configuration cannot be read, not that no policy file is set, and creates nothing") {
		coEvery { configRepository.loadConfig() } returns ConfigurationError.unreadable("/cfg/config.json").left()

		val result = Omnisign().test(
			listOf("config", "profile", "create", "qualified", "--validation-policy", "CUSTOM_FILE")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "The configuration file /cfg/config.json cannot be read."
		result.stderr shouldNotContain "policy file"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses a policy file given with another policy, and creates nothing") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		withRelativeFile("policy.xml") { typed, _ ->
			val result = Omnisign().test(
				listOf(
					"config", "profile", "create", "qualified",
					"--validation-policy", "DEFAULT_ETSI", "--validation-policy-file", typed,
				)
			)

			result.statusCode shouldBe 1
			result.stderr shouldContain "❌ --validation-policy-file is the file of the CUSTOM_FILE policy, and " +
				"--validation-policy selects DEFAULT_ETSI, so nothing was saved. Give only one of them."
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses TSA options without a URL, which would replace the global timestamp server, and creates nothing") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()
		val settings = listOf(
			listOf("--timestamp-username", "tsa-user"),
			listOf("--timestamp-timeout", "60000"),
			listOf("--timestamp-hash-algorithm", "SHA256"),
			listOf("--timestamp-password", "s3cret"),
			listOf("--timestamp-url", " "),
		)

		for (setting in settings) {
			val result = Omnisign().test(listOf("config", "profile", "create", "acme") + setting)

			result.statusCode shouldBe 1
			result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
			result.stderr shouldContain PROFILE_TIMESTAMP_SERVER_NOTE
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("refuses a TSA password without a username, asking for none and creating nothing") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		for (password in listOf("s3cret", "-")) {
			val result = Omnisign().test(
				listOf(
					"config", "profile", "create", "acme",
					"--timestamp-url", "https://tsa.example.com", "--timestamp-password", password,
				)
			)

			result.statusCode shouldBe 1
			result.stderr shouldContain "no timestamp server username is set, so nothing was saved"
			result.stderr shouldContain PROFILE_TIMESTAMP_USERNAME_NOTE
		}
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("carries the algorithm constraint overrides onto the persisted profile") {
		val profile = createProfile(
			"qualified",
			"--algo-expiration-level", "WARN",
			"--algo-expiration-level-after-update", "FAIL",
			"--algo-expiry-override", "RIPEMD160=2030-01-01",
		)

		profile.validation?.policyType shouldBe null
		profile.validation?.checkRevocation shouldBe null
		profile.validation?.useEuLotl shouldBe null
		val constraints = profile.validation?.algorithmConstraints
		constraints?.expirationLevel shouldBe AlgorithmConstraintLevel.WARN
		constraints?.expirationLevelAfterUpdate shouldBe AlgorithmConstraintLevel.FAIL
		constraints?.expirationDateOverrides shouldBe mapOf("RIPEMD160" to "2030-01-01")
	}

	test("writes no policy update date, whichever algorithm option is given") {
		val options = listOf(
			listOf("--algo-expiration-level", "WARN"),
			listOf("--algo-expiration-level-after-update", "FAIL"),
			listOf("--algo-expiry-override", "RIPEMD160=2030-01-01"),
		)
		for (args in options) {
			withClue(args) {
				val constraints = createProfile("qualified", *args.toTypedArray()).validation?.algorithmConstraints

				constraints.shouldNotBeNull() shouldNotBe AlgorithmConstraintsConfig()
				constraints.policyUpdateDate shouldBe null
			}
		}
	}

	test("saves a level that accepts the algorithms expired before the policy, and warns of it on stderr") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		/** Create a profile with [args] and return what was printed. */
		fun createWith(vararg args: String) = Omnisign().test(listOf("config", "profile", "create", "archive", *args))

		val warned = createWith("--algo-expiration-level", "WARN")
		warned.statusCode shouldBe 0
		warned.stdout shouldBe "✅ Profile 'archive' saved.\n"
		warned.stderr shouldContain "such as MD5 and SHA-1, are accepted from now on with profile 'archive'."
		coVerify {
			manageProfile.upsert(
				match { it.validation?.algorithmConstraints?.expirationLevel == AlgorithmConstraintLevel.WARN },
			)
		}

		for (args in listOf(
			arrayOf("--algo-expiration-level", "FAIL"),
			arrayOf("--algo-expiration-level-after-update", "WARN"),
		)) {
			val result = createWith(*args)

			result.statusCode shouldBe 0
			result.stderr shouldBe ""
		}
	}

	test("refuses an expiry override whose date is not in the form YYYY-MM-DD, and creates nothing") {
		val result = Omnisign().test(
			listOf("config", "profile", "create", "qualified", "-H", "SHA512", "--algo-expiry-override", "SHA1=2030")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "invalid value for --algo-expiry-override: the date of SHA1, '2030', " +
			"is not in the form YYYY-MM-DD, such as 2030-12-31"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("reports a save failure on stderr and exits non-zero") {
		coEvery { manageProfile.upsert(any()) } returns
			ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(listOf("config", "profile", "create", "qualified", "-H", "SHA512"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to save profile"
		result.stderr shouldContain "disk full"
	}

	test("confirms the save on stdout") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "profile", "create", "qualified", "-H", "SHA512"))

		result.stdout shouldContain "qualified"
	}

	test("saves a plain http timestamp server with a username, then warns on stderr that its password goes in clear") {
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		/** Create a profile whose timestamp server is at [url], with tsa-user, and return what was printed. */
		fun createWith(url: String) = Omnisign().test(
			listOf("config", "profile", "create", "plain", "--timestamp-url", url, "--timestamp-username", "tsa-user")
		)

		val overHttp = createWith("http://tsa.example.com")
		overHttp.statusCode shouldBe 0
		overHttp.stdout shouldContain "Profile 'plain' saved."
		overHttp.stderr shouldContain "The timestamp server http://tsa.example.com is reached over plain http, " +
				"so the password of 'tsa-user' goes over the network in clear text"
		coVerify { manageProfile.upsert(match { it.timestampServer?.url == "http://tsa.example.com" }) }

		val overHttps = createWith("https://tsa.example.com")
		overHttps.statusCode shouldBe 0
		overHttps.stderr shouldNotContain "clear text"
	}

})

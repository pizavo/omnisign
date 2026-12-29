package cz.pizavo.omnisign.commands.config.profile

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.koin.dsl.module

/**
 * Behavioral tests for the [ProfileShow] command's rendering, which is the only place a user can
 * check what a profile actually holds before signing with it.
 *
 * Two properties matter beyond "it prints something". An unset field must read as inheriting from
 * the global configuration rather than as an absent or empty value, because the two mean very
 * different things at signing time. And a stored TSA password must be reported as living in the
 * keychain without the command ever reaching for the secret itself, unless it belongs to another server
 * than the profile's, which is never sent it. No date of the validation policy's update is printed, as no
 * setting changes it.
 *
 * When there is no profile to show, the command says why on stderr and exits with status 1. When the
 * configuration file cannot be read, the reason it gives is that error, which names the file, whether
 * or not a name was given.
 */
class ProfileShowTest : FunSpec({

	val manageProfile: ManageProfileUseCase = mockk()
	val getConfig: GetConfigUseCase = mockk()

	extension(
		KoinExtension(
			module {
				single { manageProfile }
				single { getConfig }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { clearMocks(manageProfile, getConfig) }

	/**
	 * What `config profile show` prints for [profile], with [active] as the configured active profile. The
	 * command has to succeed.
	 */
	suspend fun show(profile: ProfileConfig, active: String? = null, vararg args: String): String {
		coEvery { getConfig() } returns AppConfig(global = GlobalConfig(), activeProfile = active).right()
		coEvery { manageProfile.get(profile.name) } returns profile.right()

		val result = Omnisign().test(listOf("config", "profile", "show", *args, profile.name))
		result.statusCode shouldBe 0
		return result.stdout
	}

	test("reports every unset override as inherited from the global configuration") {
		val output = show(ProfileConfig(name = "bare"))

		output shouldContain "PROFILE: bare"
		output shouldContain "Hash algorithm   : inherit from global"
		output shouldContain "Encryption alg.  : inherit from global"
		output shouldContain "Signature level  : inherit from global"
		output shouldContain "Description      : (none)"
	}

	test("reports the validation settings a profile leaves unset as inherited from the global configuration") {
		val output = show(
			ProfileConfig(
				name = "corp",
				validation = ValidationConfig(
					customTrustedLists = listOf(CustomTrustedListConfig(name = "corp", source = "file:///corp.xml")),
				),
			),
		)

		output shouldContain "Policy type      : inherit from global"
		output shouldContain "Check revocation : inherit from global"
		output shouldContain "Use EU LOTL      : inherit from global"
		output shouldContain "Alert not EU LOTL: inherit from global"
		output shouldContain "Sign expired cert: inherit from global"
	}

	test("prints the validation settings a profile does set") {
		val output = show(
			ProfileConfig(
				name = "offline",
				validation = ValidationConfig(
					policyType = ValidationPolicyType.CUSTOM_FILE,
					checkRevocation = false,
					useEuLotl = false,
					alertIfNotEuLotl = true,
					allowExpiredCertificate = true,
				),
			),
		)

		output shouldContain "Policy type      : CUSTOM_FILE"
		output shouldContain "Check revocation : false"
		output shouldContain "Use EU LOTL      : false"
		output shouldContain "Alert not EU LOTL: true"
		output shouldContain "Sign expired cert: true"
	}

	test("prints the algorithm levels and expiry overrides of a profile, and no policy update date") {
		val output = show(
			ProfileConfig(
				name = "strict",
				validation = ValidationConfig(
					algorithmConstraints = AlgorithmConstraintsConfig(
						expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
						policyUpdateDate = "2026-11-12",
						expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
					),
				),
			),
		)

		output shouldContain
			"Algo expiry level: inherit (default: ${AlgorithmConstraintsConfig.DEFAULT.expirationLevel})"
		output shouldContain "After update     : FAIL"
		output shouldContain "RIPEMD160 → 2030-01-01"
		output shouldNotContain "updated"
		output shouldNotContain "2026-11-12"
	}

	test("prints the overrides a profile does carry") {
		val output = show(
			ProfileConfig(
				name = "qualified",
				description = "Qualified signatures",
				hashAlgorithm = HashAlgorithm.SHA512,
			),
		)

		output shouldContain "Description      : Qualified signatures"
		output shouldContain "Hash algorithm   : SHA512"
	}

	test("marks the profile when it is the active one") {
		val output = show(ProfileConfig(name = "qualified"), active = "qualified")

		output shouldContain "◀ active"
	}

	test("leaves the marker off a profile that is not active") {
		val output = show(ProfileConfig(name = "qualified"), active = "other")

		output shouldContain "PROFILE: qualified"
		output shouldNotContain "◀ active"
	}

	test("reports an absent timestamp block as inherited rather than missing") {
		val output = show(ProfileConfig(name = "bare"))

		output shouldContain "[Timestamp Server]"
		output shouldContain "(inherit from global)"
	}

	test("reports a stored TSA password as living in the keychain, never printing it") {
		val output = show(
			ProfileConfig(
				name = "qualified",
				timestampServer = TimestampServerConfig(
					url = "https://tsa.example.com",
					username = "tsa-user",
					credentialKey = "tsa-user",
					timeout = 5000,
				),
			),
		)

		output shouldContain "URL              : https://tsa.example.com"
		output shouldContain "Auth             : password stored in keychain"
		output shouldContain "Timeout          : 5000 ms"
	}

	test("says that no password is sent for a profile that names the one of another server, or none") {
		val tsa = TimestampServerConfig(
			url = "https://tsa.example.com",
			username = "tsa-user",
			credentialKey = "tsa-user@https://other.example.com",
		)

		val foreign = show(ProfileConfig(name = "imported", timestampServer = tsa))
		val none = show(ProfileConfig(name = "plain", timestampServer = tsa.copy(credentialKey = null)))

		foreign shouldContain
			"Auth             : none (the stored password the profile names belongs to another server)"
		foreign shouldNotContain "other.example.com"
		none.lines() shouldContain "  Auth             : none"
	}

	test("prints the hash algorithm the profile's timestamp server is set to") {
		val output = show(
			ProfileConfig(
				name = "portuguese",
				timestampServer = TimestampServerConfig(
					url = "http://ts.cartaodecidadao.pt/tsa/server",
					hashAlgorithm = HashAlgorithm.SHA256,
				),
			),
		)

		val timestampSection = output.lines().dropWhile { it.trim() != "[Timestamp Server]" }.takeWhile { it.isNotBlank() }
		timestampSection shouldContain "  Hash algorithm   : SHA256"
		output shouldContain "Hash algorithm   : inherit from global"
	}

	test("reports no auth when the TSA block carries no stored credential") {
		val output = show(
			ProfileConfig(
				name = "open",
				timestampServer = TimestampServerConfig(url = "https://tsa.example.com", timeout = 30000),
			),
		)

		output shouldContain "Auth             : none"
		output shouldContain "Username         : (none)"
	}

	test("falls back to the active profile when no name is given") {
		coEvery { getConfig() } returns
			AppConfig(global = GlobalConfig(), activeProfile = "qualified").right()
		coEvery { manageProfile.get("qualified") } returns ProfileConfig(name = "qualified").right()

		val output = Omnisign().test(listOf("config", "profile", "show")).stdout

		output shouldContain "PROFILE: qualified"
	}

	test("explains itself when there is neither a name nor an active profile") {
		coEvery { getConfig() } returns AppConfig(global = GlobalConfig()).right()

		val result = Omnisign().test(listOf("config", "profile", "show"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "no active profile is set"
		coVerify(exactly = 0) { manageProfile.get(any()) }
	}

	test("stops with the error naming the configuration file when it cannot be read, with or without a name") {
		val path = "/home/user/.config/omnisign/config.json"
		val unreadable = ConfigurationError.unreadable(path, details = "Unexpected JSON token at offset 0").left()
		coEvery { getConfig() } returns unreadable
		coEvery { manageProfile.get(any()) } returns unreadable

		for (args in listOf(emptyList<String>(), listOf("work"))) {
			val result = Omnisign().test(listOf("config", "profile", "show") + args)

			result.statusCode shouldBe 1
			result.stderr shouldContain "The configuration file $path cannot be read"
			result.stderr shouldNotContain "no active profile is set"
		}
	}

	test("names the missing profile on stderr and exits non-zero") {
		coEvery { getConfig() } returns AppConfig(global = GlobalConfig()).right()
		coEvery { manageProfile.get("ghost") } returns ConfigurationError.profileNotFound("ghost").left()

		val result = Omnisign().test(listOf("config", "profile", "show", "ghost"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Profile 'ghost' does not exist"
	}
})

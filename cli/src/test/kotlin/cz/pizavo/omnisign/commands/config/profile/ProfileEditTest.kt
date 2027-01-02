package cz.pizavo.omnisign.commands.config.profile

import arrow.core.flatMap
import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_SERVER_NOTE
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_USERNAME_NOTE
import cz.pizavo.omnisign.cli.withRelativeFile
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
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
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.nulls.shouldNotBeNull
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
import org.koin.dsl.module

/**
 * Behavioral tests for the [ProfileEdit] command's patch semantics: a supplied option replaces one
 * field, everything else survives untouched, and a `--clear-*` flag is the only way to unset a
 * field.
 *
 * The merge is where this command can go quietly wrong. An option that silently fails to apply
 * leaves the user believing a setting took effect, and an over-eager patch wipes a neighbouring
 * field the user never mentioned — both report the same cheerful "updated" line either way. The
 * add/remove arithmetic on the disabled-algorithm sets is pinned for the same reason, and so is an
 * edit stopping, with nothing saved, when the keychain does not keep a new TSA password. A stored
 * TSA password stays named while the URL stays on its server, the user renamed or not, and is left
 * behind with a warning once the URL names another server. A URL or username given for a timestamp
 * server reached over plain http is saved, and a warning that its password goes in clear text
 * follows on stderr.
 *
 * A clear flag given with an option that sets what it removes is refused before a password is asked for,
 * stored or anything saved. `--clear-algo-expiry-overrides` with `--algo-expiry-override` is the one pair
 * that works together: the new overrides replace the stored ones.
 *
 * Every refusal and failure exits with status 1, so a script never takes an edit that saved nothing
 * for one that did, and an edit that is refused puts no password into the keychain.
 *
 * The custom validation policy is saved only with a policy file to validate against: the one given
 * as `--validation-policy-file` and stored absolute, the profile's own, or the global configuration's.
 *
 * No edit of the algorithm settings writes a policy update date, by which the expiration levels are judged:
 * the validation policy has its own.
 *
 * The options go onto the profile as it is stored when the edit is saved, so that what another program changed in
 * it meanwhile is kept. The mock of [ManageProfileUseCase.edit] reads the profile with its `get` and saves it with
 * its `upsert`, which stand for what is stored and what is saved.
 */
class ProfileEditTest : FunSpec({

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
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()
		every { credentialStore.isPersistent } returns true
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
		coEvery { manageProfile.edit(any(), any()) } coAnswers {
			val edit = secondArg<suspend (ProfileConfig) -> ProfileConfig>()
			manageProfile.get(firstArg()).flatMap { manageProfile.upsert(edit(it)) }
		}
	}

	val existing = ProfileConfig(
		name = "qualified",
		description = "Qualified signatures",
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = EncryptionAlgorithm.RSA,
		signatureLevel = SignatureLevel.PADES_BASELINE_T,
		disabledHashAlgorithms = setOf(HashAlgorithm.SHA384),
		disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
		timestampServer = TimestampServerConfig(
			url = "https://tsa.example.com",
			username = "tsa-user",
			credentialKey = "tsa-user@https://tsa.example.com",
			timeout = 5000,
		),
		validation = ValidationConfig(
			policyType = ValidationPolicyType.CUSTOM_FILE,
			algorithmConstraints = AlgorithmConstraintsConfig(
				expirationLevel = AlgorithmConstraintLevel.WARN,
				expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
			),
		),
	)

	/**
	 * Run `config profile edit` with [args] against [base] and return the patched [ProfileConfig].
	 */
	suspend fun editProfile(vararg args: String, base: ProfileConfig = existing): ProfileConfig {
		val updated = slot<ProfileConfig>()
		coEvery { manageProfile.get(base.name) } returns base.right()
		coEvery { manageProfile.upsert(capture(updated)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "profile", "edit", base.name, *args))

		result.statusCode shouldBe 0
		return updated.captured
	}

	test("refuses an edit that changes nothing") {
		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No changes specified"
		coVerify(exactly = 0) { manageProfile.get(any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses to store the TSA password, without prompting, when no keyring can keep it") {
		every { credentialStore.isPersistent } returns false
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified", "--timestamp-password", "-"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "no keyring is available"
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("asks for no TSA password it would refuse, and saves nothing, while the profile has no timestamp server URL") {
		val withoutUrl = existing.copy(timestampServer = null)
		coEvery { manageProfile.get(withoutUrl.name) } returns withoutUrl.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "edit", "qualified",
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

	test("saves nothing when the keyring does not keep the TSA password") {
		every { credentialStore.setPassword(any(), any(), any()) } returns
			ConfigurationError.passwordStoreFailed("Error code 1312").left()
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", "qualified", "-H", "SHA512", "--timestamp-password", "s3cret")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "nothing was saved"
		result.stderr shouldContain "Error code 1312"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("names the missing profile without saving anything") {
		coEvery { manageProfile.get("ghost") } returns ConfigurationError.profileNotFound("ghost").left()

		val result = Omnisign().test(listOf("config", "profile", "edit", "ghost", "-H", "SHA512"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Profile 'ghost' does not exist"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("surfaces a cause that says something the details do not") {
		coEvery { manageProfile.get("qualified") } returns ConfigurationError.loadFailed(
			details = "config file is not valid JSON",
			cause = RuntimeException("Unexpected token at offset 42"),
		).left()

		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified", "-H", "SHA512"))

		result.stderr shouldContain "Details: config file is not valid JSON"
		result.stderr shouldContain "Cause: Unexpected token at offset 42"
	}

	test("suppresses a cause that merely repeats the details") {
		val message = "config file is not valid JSON"
		coEvery { manageProfile.get("qualified") } returns ConfigurationError.loadFailed(
			details = message,
			cause = RuntimeException(message),
		).left()

		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified", "-H", "SHA512"))

		result.stderr shouldContain "Details: $message"
		result.stderr shouldNotContain "Cause:"
	}

	test("surfaces the details of a load failure that carries any") {
		coEvery { manageProfile.get("qualified") } returns
			ConfigurationError.loadFailed(details = "config file is not valid JSON").left()

		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified", "-H", "SHA512"))

		result.stderr shouldContain "Details: config file is not valid JSON"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("changes only the field the option names") {
		val updated = editProfile("--hash-algorithm", "SHA512")

		updated.hashAlgorithm shouldBe HashAlgorithm.SHA512
		updated.description shouldBe "Qualified signatures"
		updated.encryptionAlgorithm shouldBe EncryptionAlgorithm.RSA
		updated.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_T
		updated.disabledHashAlgorithms shouldBe setOf(HashAlgorithm.SHA384)
		updated.timestampServer shouldBe existing.timestampServer
		updated.validation shouldBe existing.validation
	}

	test("unsets an optional field only when its clear flag is given") {
		val updated = editProfile(
			"--clear-description",
			"--clear-hash-algorithm",
			"--clear-encryption-algorithm",
			"--clear-signature-level",
		)

		updated.description shouldBe null
		updated.hashAlgorithm shouldBe null
		updated.encryptionAlgorithm shouldBe null
		updated.signatureLevel shouldBe null
	}

	test("refuses a clear flag given with an option that sets what it removes, asking, storing and saving nothing") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()
		val clashes = mapOf(
			listOf("--clear-description", "--description", "New") to
				"--clear-description removes what --description would set",
			listOf("--hash-algorithm", "SHA512", "--clear-hash-algorithm") to
				"--clear-hash-algorithm removes what --hash-algorithm would set",
			listOf("--clear-encryption-algorithm", "-E", "RSA") to
				"--clear-encryption-algorithm removes what --encryption-algorithm would set",
			listOf("--clear-signature-level", "-L", "PADES_BASELINE_B") to
				"--clear-signature-level removes what --signature-level would set",
			listOf("--clear-timestamp", "--timestamp-url", "https://tsa.example.com", "--timestamp-password", "-") to
				"--clear-timestamp removes what --timestamp-url and --timestamp-password would set",
			listOf("--clear-timestamp", "--timestamp-password", "s3cret") to
				"--clear-timestamp removes what --timestamp-password would set",
			listOf("--clear-timestamp", "--timestamp-username", "u", "--timestamp-timeout", "5") to
				"--clear-timestamp removes what --timestamp-username and --timestamp-timeout would set",
			listOf("--clear-timestamp", "--timestamp-hash-algorithm", "SHA256") to
				"--clear-timestamp removes what --timestamp-hash-algorithm would set",
			listOf("--clear-validation-policy", "--validation-policy", "CUSTOM_FILE") to
				"--clear-validation-policy removes what --validation-policy would set",
			listOf("--clear-algo-constraints", "--algo-expiration-level", "WARN") to
				"--clear-algo-constraints removes what --algo-expiration-level would set",
			listOf("--clear-algo-constraints", "--algo-expiration-level-after-update", "WARN") to
				"--clear-algo-constraints removes what --algo-expiration-level-after-update would set",
			listOf("--clear-algo-constraints", "--algo-expiry-override", "SHA1=2030-01-01") to
				"--clear-algo-constraints removes what --algo-expiry-override would set",
		)

		for ((args, message) in clashes) {
			val result = Omnisign().test(listOf("config", "profile", "edit", existing.name) + args)

			result.statusCode shouldBe 1
			result.stderr.trim() shouldBe "❌ $message, so nothing was saved. Give only one of them."
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("takes a clear flag with an option that sets something else") {
		val updated = editProfile("--clear-hash-algorithm", "--clear-timestamp", "--description", "New")

		updated shouldBe existing.copy(description = "New", hashAlgorithm = null, timestampServer = null)
	}

	test("the help names the clear flag that goes together with the option that sets what it removes") {
		val help = Omnisign().test(listOf("config", "profile", "edit", "--help")).stdout.replace(Regex("\\s+"), " ")

		help shouldContain "A --clear-* flag is refused together with an option that sets what it removes"
		help shouldContain "--clear-algo-expiry-overrides is the exception: together with --algo-expiry-override, " +
			"the new overrides replace every stored one."
	}

	test("stores no TSA password, and asks for none, for an edit the profile's own disabled algorithms refuse") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		for (password in listOf("s3cret", "-")) {
			val result = Omnisign().test(
				listOf(
					"config", "profile", "edit", existing.name,
					"--disable-hash-algorithm", "SHA256", "--timestamp-password", password,
				)
			)

			result.statusCode shouldBe 1
			result.stderr shouldContain "❌ Failed to save profile: "
			result.stderr shouldContain "SHA256"
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("adds to and removes from the disabled hash set in one edit") {
		val updated = editProfile(
			"--disable-hash-algorithm", "SHA3_256",
			"--enable-hash-algorithm", "SHA384",
		)

		updated.disabledHashAlgorithms shouldBe setOf(HashAlgorithm.SHA3_256)
	}

	test("lets enable win over disable for the same algorithm") {
		val updated = editProfile(
			"--disable-hash-algorithm", "SHA512",
			"--enable-hash-algorithm", "SHA512",
		)

		updated.disabledHashAlgorithms shouldBe setOf(HashAlgorithm.SHA384)
	}

	test("adds to and removes from the disabled encryption set") {
		val updated = editProfile(
			"--disable-encryption-algorithm", "EDDSA",
			"--enable-encryption-algorithm", "DSA",
		)

		updated.disabledEncryptionAlgorithms shouldBe setOf(EncryptionAlgorithm.EDDSA)
	}

	test("patches one timestamp field and keeps the rest of the block") {
		val updated = editProfile("--timestamp-timeout", "9000")

		updated.timestampServer?.timeout shouldBe 9000
		updated.timestampServer?.url shouldBe "https://tsa.example.com"
		updated.timestampServer?.username shouldBe "tsa-user"
		updated.timestampServer?.credentialKey shouldBe "tsa-user@https://tsa.example.com"
	}

	test("patches the timestamp hash algorithm and keeps the rest of the block") {
		val updated = editProfile("--timestamp-hash-algorithm", "SHA256")

		updated.timestampServer?.hashAlgorithm shouldBe HashAlgorithm.SHA256
		updated.timestampServer?.url shouldBe "https://tsa.example.com"
		updated.timestampServer?.credentialKey shouldBe "tsa-user@https://tsa.example.com"
	}

	test("stores a new TSA password under the profile's URL and username") {
		val key = "tsa-user@https://tsa.example.com/tsr"

		val updated = editProfile("--timestamp-url", "https://tsa.example.com/tsr", "--timestamp-password", "s3cret")

		verify { credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, "s3cret".sensitive()) }
		updated.timestampServer?.credentialKey shouldBe key
	}

	test("keeps the stored TSA password's key on the same server and for a renamed user, without a word") {
		val updated = slot<ProfileConfig>()
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(capture(updated)) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "edit", existing.name,
				"--timestamp-url", "https://TSA.example.com:443/other",
				"--timestamp-username", "renamed",
			),
		)

		result.statusCode shouldBe 0
		updated.captured.timestampServer?.credentialKey shouldBe existing.timestampServer?.credentialKey
		result.stderr shouldNotContain "is not sent to"
	}

	test("leaves the stored TSA password behind, and says so, when the URL moves to another server") {
		val updated = slot<ProfileConfig>()
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(capture(updated)) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--timestamp-url", "https://other.example.com"),
		)

		result.statusCode shouldBe 0
		updated.captured.timestampServer?.credentialKey shouldBe null
		result.stderr shouldContain "stored for https://tsa.example.com is not sent to https://other.example.com"
	}

	test("drops the key of another server's TSA password with an edit of the timestamp server, and says so") {
		val updated = slot<ProfileConfig>()
		val foreign = existing.timestampServer?.copy(credentialKey = "tsa-user@https://other.example.com")
		coEvery { manageProfile.get(existing.name) } returns existing.copy(timestampServer = foreign).right()
		coEvery { manageProfile.upsert(capture(updated)) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified", "--timestamp-timeout", "9000"))

		result.statusCode shouldBe 0
		updated.captured.timestampServer shouldBe foreign?.copy(credentialKey = null, timeout = 9000)
		result.stderr shouldContain "belonged to another server, so it no longer names it and none is sent to"
	}

	test("puts the options onto the profile as another program has changed it by the time of the save") {
		val updated = slot<ProfileConfig>()
		val meanwhile = existing.copy(
			description = "Renamed by the desktop app",
			signatureLevel = SignatureLevel.PADES_BASELINE_LTA,
			timestampServer = TimestampServerConfig(
				url = "https://other.example.com",
				username = "other-user",
				credentialKey = "other-user@https://other.example.com",
			),
		)
		coEvery { manageProfile.get(existing.name) } returnsMany listOf(existing.right(), meanwhile.right())
		coEvery { manageProfile.upsert(capture(updated)) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "-H", "SHA512", "--timestamp-timeout", "9000"),
		)

		result.statusCode shouldBe 0
		updated.captured shouldBe meanwhile.copy(
			hashAlgorithm = HashAlgorithm.SHA512,
			timestampServer = meanwhile.timestampServer?.copy(timeout = 9000),
		)
	}

	test("names no password for the server another program has chosen since the password was stored for the old one") {
		val updated = slot<ProfileConfig>()
		val other = TimestampServerConfig(
			url = "https://other.example.com",
			username = "tsa-user",
			credentialKey = "tsa-user@https://other.example.com",
		)
		coEvery { manageProfile.get(existing.name) } returnsMany
			listOf(existing.right(), existing.copy(timestampServer = other).right())
		coEvery { manageProfile.upsert(capture(updated)) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--timestamp-password", "s3cret"),
		)

		result.statusCode shouldBe 0
		verify {
			credentialStore.setPassword(
				TimestampServerConfig.CREDENTIAL_SERVICE, "tsa-user@https://tsa.example.com", "s3cret".sensitive()
			)
		}
		updated.captured.timestampServer shouldBe other
	}

	test("refuses the custom policy when another program has removed its file meanwhile, and saves nothing") {
		val withFile = existing.copy(validation = ValidationConfig(customPolicyPath = "/policies/stored.xml"))
		coEvery { manageProfile.get(existing.name) } returnsMany
			listOf(withFile.right(), existing.copy(validation = null).right())
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--validation-policy", "CUSTOM_FILE"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "validates against a policy file, and none is set, so nothing was saved"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses TSA options while the profile has no timestamp server URL, and saves nothing") {
		val settings = listOf(
			listOf("--timestamp-username", "tsa-user"),
			listOf("--timestamp-timeout", "60000"),
			listOf("--timestamp-hash-algorithm", "SHA256"),
			listOf("--timestamp-password", "s3cret"),
			listOf("--timestamp-url", " "),
		)
		val profiles = listOf(
			existing.copy(timestampServer = null),
			existing.copy(timestampServer = TimestampServerConfig(url = "")),
		)
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		for (profile in profiles) {
			coEvery { manageProfile.get(profile.name) } returns profile.right()
			for (setting in settings) {
				val result = Omnisign().test(listOf("config", "profile", "edit", profile.name) + setting)

				result.statusCode shouldBe 1
				result.stderr shouldContain "no timestamp server URL is set, so nothing was saved"
				result.stderr shouldContain PROFILE_TIMESTAMP_SERVER_NOTE
			}
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("gives a profile with a timestamp server URL saved blank the URL, keeping its other settings") {
		val blank = existing.copy(timestampServer = existing.timestampServer?.copy(url = "", credentialKey = null))

		val updated = editProfile("--timestamp-url", "https://tsa.example.com", base = blank)

		updated.timestampServer shouldBe blank.timestampServer?.copy(url = "https://tsa.example.com")
	}

	test("refuses a TSA password while the profile has no username, asking for none and saving nothing") {
		val profiles = listOf(
			existing.copy(timestampServer = null),
			existing.copy(timestampServer = TimestampServerConfig(url = "https://tsa.example.com")),
		)
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		for (profile in profiles) {
			coEvery { manageProfile.get(profile.name) } returns profile.right()
			for (password in listOf("s3cret", "-")) {
				val result = Omnisign().test(
					listOf(
						"config", "profile", "edit", profile.name,
						"--timestamp-url", "https://tsa.example.com", "--timestamp-password", password,
					)
				)

				result.statusCode shouldBe 1
				result.stderr shouldContain "no timestamp server username is set, so nothing was saved"
				result.stderr shouldContain PROFILE_TIMESTAMP_USERNAME_NOTE
			}
		}
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("keeps a timestamp server without a username, and its hash algorithm, through an edit of something else") {
		val server = TimestampServerConfig(
			url = "https://tsa.example.com",
			hashAlgorithm = HashAlgorithm.SHA256,
		)
		val base = existing.copy(timestampServer = server)

		editProfile("--description", "New", base = base).timestampServer shouldBe server
		editProfile("--timestamp-timeout", "9000", base = base).timestampServer shouldBe server.copy(timeout = 9000)
	}

	test("keeps the timestamp server as it is when the prompt for its password is cancelled") {
		every { passwordCallback.requestPassword(any(), any()) } returns null

		editProfile("--timestamp-password", "-") shouldBe existing

		verify(exactly = 1) { passwordCallback.requestPassword(any(), any()) }
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
	}

	test("removes the whole timestamp block on request") {
		val updated = editProfile("--clear-timestamp")

		updated.timestampServer shouldBe null
	}

	test("keeps the existing validation block when no validation option is given") {
		val updated = editProfile("--hash-algorithm", "SHA512")

		updated.validation shouldBe existing.validation
	}

	test("clears the policy alone and keeps the rest of the validation block") {
		val updated = editProfile("--clear-validation-policy")

		val validation = updated.validation.shouldNotBeNull()
		validation.policyType shouldBe null
		validation.algorithmConstraints shouldBe existing.validation?.algorithmConstraints
	}

	test("keeps the profile's trusted lists when the policy is cleared") {
		val trustedLists = listOf(CustomTrustedListConfig(name = "corp", source = "file:///corp.xml"))
		val base = existing.copy(
			validation = ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE, customTrustedLists = trustedLists),
		)

		val updated = editProfile("--clear-validation-policy", base = base)

		updated.validation shouldBe ValidationConfig(customTrustedLists = trustedLists)
	}

	test("clears the profile's custom policy file together with its policy") {
		val trustedLists = listOf(CustomTrustedListConfig(name = "corp", source = "file:///corp.xml"))
		val base = existing.copy(
			validation = ValidationConfig(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				customPolicyPath = "/policies/profile-policy.xml",
				customTrustedLists = trustedLists,
			),
		)

		val updated = editProfile("--clear-validation-policy", base = base)

		updated.validation shouldBe ValidationConfig(customTrustedLists = trustedLists)
	}

	test("drops a validation block that clearing the policy leaves empty") {
		val base = existing.copy(validation = ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE))

		val updated = editProfile("--clear-validation-policy", base = base)

		updated.validation shouldBe null
	}

	test("sets the policy alone without touching the algorithm constraints") {
		val updated = editProfile("--validation-policy", "DEFAULT_ETSI")

		updated.validation?.policyType shouldBe ValidationPolicyType.DEFAULT_ETSI
		updated.validation?.algorithmConstraints shouldBe existing.validation?.algorithmConstraints
	}

	test("gives a profile without a validation block only the policy, inheriting every other setting") {
		val updated = editProfile("--validation-policy", "DEFAULT_ETSI", base = existing.copy(validation = null))

		updated.validation shouldBe ValidationConfig(policyType = ValidationPolicyType.DEFAULT_ETSI)
	}

	test("--validation-policy-file stores the file as an absolute path, selects the custom policy and keeps the rest") {
		val base = existing.copy(validation = existing.validation?.copy(policyType = ValidationPolicyType.DEFAULT_ETSI))

		withRelativeFile("policy.xml") { typed, stored ->
			val updated = editProfile("--validation-policy-file", typed, base = base)

			updated.validation shouldBe base.validation?.copy(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				customPolicyPath = stored,
			)
		}
	}

	test("--validation-policy CUSTOM_FILE validates against the profile's own policy file") {
		val base = existing.copy(
			validation = ValidationConfig(
				policyType = ValidationPolicyType.DEFAULT_ETSI,
				customPolicyPath = "/policies/profile.xml",
			),
		)

		val updated = editProfile("--validation-policy", "CUSTOM_FILE", base = base)

		updated.validation shouldBe ValidationConfig(
			policyType = ValidationPolicyType.CUSTOM_FILE,
			customPolicyPath = "/policies/profile.xml",
		)
	}

	test("--validation-policy CUSTOM_FILE validates against the global policy file when the profile has none") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(validation = ValidationConfig(customPolicyPath = "/policies/global.xml")),
		)

		val updated = editProfile("--validation-policy", "CUSTOM_FILE", base = existing.copy(validation = null))

		updated.validation shouldBe ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE)
	}

	test("refuses the custom policy while no policy file is set anywhere, and stores neither profile nor password") {
		coEvery { manageProfile.get(existing.name) } returns existing.copy(validation = null).right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "profile", "edit", existing.name, "--validation-policy", "CUSTOM_FILE",
				"--timestamp-password", "s3cret",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ The CUSTOM_FILE policy validates against a policy file, and none is set, " +
			"so nothing was saved. Give the file with --validation-policy-file."
		verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses a policy file given with another policy, and saves nothing") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		withRelativeFile("policy.xml") { typed, _ ->
			val result = Omnisign().test(
				listOf(
					"config", "profile", "edit", existing.name,
					"--validation-policy", "DEFAULT_ETSI", "--validation-policy-file", typed,
				)
			)

			result.statusCode shouldBe 1
			result.stderr shouldContain "❌ --validation-policy-file is the file of the CUSTOM_FILE policy, and " +
				"--validation-policy selects DEFAULT_ETSI, so nothing was saved. Give only one of them."
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("refuses --clear-validation-policy together with --validation-policy-file, and saves nothing") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		withRelativeFile("policy.xml") { typed, _ ->
			val result = Omnisign().test(
				listOf(
					"config", "profile", "edit", existing.name, "--clear-validation-policy",
					"--validation-policy", "CUSTOM_FILE", "--validation-policy-file", typed,
				)
			)

			result.statusCode shouldBe 1
			result.stderr.trim() shouldBe "❌ --clear-validation-policy removes what --validation-policy and " +
				"--validation-policy-file would set, so nothing was saved. Give only one of them."
		}
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("merges a new expiry override onto the existing ones") {
		val updated = editProfile("--algo-expiry-override", "SHA1=2028-01-01")

		updated.validation?.algorithmConstraints?.expirationDateOverrides shouldBe mapOf(
			"RIPEMD160" to "2030-01-01",
			"SHA1" to "2028-01-01",
		)
	}

	test("refuses an expiry override whose date is not in the form YYYY-MM-DD, and changes nothing") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--algo-expiry-override", "SHA1=01.01.2028")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "invalid value for --algo-expiry-override: the date of SHA1, '01.01.2028', " +
			"is not in the form YYYY-MM-DD, such as 2030-12-31"
		coVerify(exactly = 0) { manageProfile.upsert(any()) }
	}

	test("removes every expiry override on request") {
		val updated = editProfile("--clear-algo-expiry-overrides")

		updated.validation?.algorithmConstraints?.expirationDateOverrides shouldBe emptyMap()
	}

	test("replaces the stored expiry overrides with new ones when they are cleared and set together") {
		val updated = editProfile("--clear-algo-expiry-overrides", "--algo-expiry-override", "SHA1=2028-01-01")

		updated.validation shouldBe existing.validation?.copy(
			algorithmConstraints = AlgorithmConstraintsConfig(
				expirationLevel = AlgorithmConstraintLevel.WARN,
				expirationDateOverrides = mapOf("SHA1" to "2028-01-01"),
			),
		)
	}

	test("changes the algorithm setting named, or removes the expiry overrides, and writes no policy update date") {
		val stored = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.INFORM,
			expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
		)
		val edits = mapOf(
			listOf("--clear-algo-expiry-overrides") to stored.copy(expirationDateOverrides = emptyMap()),
			listOf("--algo-expiry-override", "SHA1=2028-01-01") to stored.copy(
				expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01", "SHA1" to "2028-01-01"),
			),
			listOf("--algo-expiration-level", "FAIL") to stored.copy(expirationLevel = AlgorithmConstraintLevel.FAIL),
			listOf("--algo-expiration-level-after-update", "FAIL") to
				stored.copy(expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL),
		)

		for ((edit, expected) in edits) {
			val base = existing.copy(validation = existing.validation?.copy(algorithmConstraints = stored))

			val updated = editProfile(*edit.toTypedArray(), base = base)

			updated.validation?.algorithmConstraints shouldBe expected
		}
	}

	test("saves a level that accepts the algorithms expired before the policy, and warns of it on stderr") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		/** Edit the profile with [args] and return what was printed. */
		fun editWith(vararg args: String) =
			Omnisign().test(listOf("config", "profile", "edit", existing.name, *args))

		val warned = editWith("--algo-expiration-level", "INFORM")
		warned.statusCode shouldBe 0
		warned.stdout shouldBe "✅ Profile 'qualified' updated.\n"
		warned.stderr shouldContain "such as MD5 and SHA-1, are accepted from now on with profile 'qualified'."
		coVerify {
			manageProfile.upsert(
				match { it.validation?.algorithmConstraints?.expirationLevel == AlgorithmConstraintLevel.INFORM },
			)
		}

		for (args in listOf(
			arrayOf("--algo-expiration-level", "FAIL"),
			arrayOf("--algo-expiration-level-after-update", "WARN"),
			arrayOf("-H", "SHA512"),
		)) {
			val result = editWith(*args)

			result.statusCode shouldBe 0
			result.stderr shouldBe ""
		}
	}

	test("changes nothing when there is no expiry override to clear") {
		val base = existing.copy(
			validation = existing.validation?.copy(
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevel = AlgorithmConstraintLevel.WARN,
				),
			),
		)

		editProfile("--clear-algo-expiry-overrides", base = base) shouldBe base
		editProfile("--clear-algo-expiry-overrides", base = existing.copy(validation = null))
			.validation shouldBe null
	}

	test("resets the algorithm constraints to defaults on request") {
		val updated = editProfile("--clear-algo-constraints")

		val constraints = updated.validation?.algorithmConstraints.shouldNotBeNull()
		constraints.expirationLevel shouldBe null
		constraints.expirationLevelAfterUpdate shouldBe null
		constraints.expirationDateOverrides shouldBe emptyMap()
	}

	test("removes the levels and the expiry overrides together when the constraints are reset") {
		val base = existing.copy(
			validation = existing.validation?.copy(
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
					expirationDateOverrides = mapOf("RIPEMD160" to "2026-06-01"),
				),
			),
		)

		val updated = editProfile("--clear-algo-constraints", base = base)

		updated.validation shouldBe ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE)
	}

	test("drops a validation block that resetting the constraints leaves empty") {
		val base = existing.copy(
			validation = ValidationConfig(
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevel = AlgorithmConstraintLevel.FAIL,
				),
			),
		)

		val updated = editProfile("--clear-algo-constraints", base = base)

		updated.validation shouldBe null
	}

	test("keeps the existing policy type when only a constraint level changes") {
		val updated = editProfile("--algo-expiration-level", "FAIL")

		updated.validation?.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
		updated.validation?.algorithmConstraints?.expirationLevel shouldBe AlgorithmConstraintLevel.FAIL
	}

	test("reports a save failure on stderr and exits non-zero") {
		coEvery { manageProfile.get("qualified") } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns
			ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(listOf("config", "profile", "edit", "qualified", "-H", "SHA512"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to save profile"
		result.stderr shouldContain "disk full"
	}

	test("saves a plain http URL for the stored username, then warns on stderr that its password goes in clear") {
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--timestamp-url", "http://tsa.example.com"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Profile 'qualified' updated."
		result.stderr shouldContain "The timestamp server http://tsa.example.com is reached over plain http, " +
				"so the password of 'tsa-user' goes over the network in clear text"
		coVerify { manageProfile.upsert(match { it.timestampServer?.url == "http://tsa.example.com" }) }
	}

	test("gives no clear-text warning for an https server, nor for an edit that sets no URL or username") {
		val overHttp = existing.copy(timestampServer = existing.timestampServer?.copy(url = "http://tsa.example.com"))
		coEvery { manageProfile.get(existing.name) } returns existing.right()
		coEvery { manageProfile.upsert(any()) } returns Unit.right()

		val overHttps = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--timestamp-username", "renamed"),
		)
		coEvery { manageProfile.get(existing.name) } returns overHttp.right()
		val otherSetting = Omnisign().test(
			listOf("config", "profile", "edit", existing.name, "--timestamp-timeout", "9000"),
		)

		overHttps.statusCode shouldBe 0
		overHttps.stderr shouldNotContain "clear text"
		otherSetting.statusCode shouldBe 0
		otherSetting.stderr shouldNotContain "clear text"
	}

})

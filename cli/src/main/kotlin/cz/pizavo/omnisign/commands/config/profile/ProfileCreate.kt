package cz.pizavo.omnisign.commands.config.profile

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_SERVER_NOTE
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_USERNAME_NOTE
import cz.pizavo.omnisign.cli.asSensitive
import cz.pizavo.omnisign.cli.expiryOverrides
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.requirePersistentCredentialStore
import cz.pizavo.omnisign.cli.requireTimestampServerUrl
import cz.pizavo.omnisign.cli.requireTimestampUsername
import cz.pizavo.omnisign.cli.requireUsableValidationPolicy
import cz.pizavo.omnisign.cli.resolvePasswordOption
import cz.pizavo.omnisign.cli.storeTimestampPassword
import cz.pizavo.omnisign.cli.toStoredPath
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordInClear
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.*
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Clock

/**
 * CLI subcommand for creating or updating a named profile.
 *
 * The TSA password is stored in the OS-native credential store (keychain) and
 * never written to the plain-text config file.
 *
 * The file of the custom validation policy is stored absolute ([toStoredPath]), and giving it selects
 * that policy. The custom policy without a file, given here or set in the global configuration, and
 * the file with another policy stop the command before anything is saved or stored
 * ([requireUsableValidationPolicy]).
 */
class ProfileCreate : CliktCommand(name = "create"), KoinComponent {
	private val configRepository: ConfigRepository by inject()
	private val manageProfile: ManageProfileUseCase by inject()
	private val credentialStore: CredentialStore by inject()
	private val passwordCallback: PasswordCallback by inject()
	
	private val name by argument(help = "Profile name")
	private val description by option("--description", "-d", help = "Profile description")
	private val hashAlgorithm by option(
		"--hash-algorithm", "-H",
		help = "Hash algorithm override"
	).enum<HashAlgorithm>()
	private val encryptionAlgorithm by option(
		"--encryption-algorithm", "-E",
		help = "Encryption (signing key) algorithm override"
	).enum<EncryptionAlgorithm>()
	private val signatureLevel by option(
		"--signature-level", "-L",
		help = "Signature level override"
	).enum<SignatureLevel>()
	private val timestampUrl by option("--timestamp-url", help = "Timestamp server URL")
	private val timestampUsername by option("--timestamp-username", help = "Timestamp server HTTP Basic username")
	private val timestampPassword by option(
		"--timestamp-password",
		help = "Timestamp server HTTP Basic password (stored in OS keychain; use '-' to prompt with hidden input)"
	).asSensitive()
	private val timestampTimeout by option(
		"--timestamp-timeout",
		help = "Timestamp server request timeout in milliseconds"
	).int()
	private val timestampHashAlgorithm by option(
		"--timestamp-hash-algorithm",
		help = "Hash algorithm timestamp requests digest with; SHA512 when not given"
	).enum<HashAlgorithm>()
	private val validationPolicy by option(
		"--validation-policy",
		help = "Validation policy type override"
	).enum<ValidationPolicyType>()
	private val validationPolicyFile by option(
		"--validation-policy-file",
		help = "Validation policy XML file of the ${ValidationPolicyType.CUSTOM_FILE} policy, which it selects; " +
				"stored as an absolute path"
	).path(mustExist = true, canBeDir = false, mustBeReadable = true)
	private val algoExpirationLevel by option(
		"--algo-expiration-level",
		help = "Algorithm expiration severity (${AlgorithmConstraintLevel.entries.joinToString { it.name }})"
	).enum<AlgorithmConstraintLevel>()
	private val algoExpirationLevelAfterUpdate by option(
		"--algo-expiration-level-after-update",
		help = "Algorithm expiration severity after policy update date " +
				"(${AlgorithmConstraintLevel.entries.joinToString { it.name }})"
	).enum<AlgorithmConstraintLevel>()
	private val algoExpiryOverride by option(
		"--algo-expiry-override",
		help = "Per-algorithm expiration date override: ALGORITHM=DATE, or ALGORITHM:KEY_SIZE=DATE " +
				"for one key-size entry of an algorithm the policy dates by key size, such as RSA " +
				"(e.g. RIPEMD160=2030-01-01, RSA:1900=2030-12-31), with DATE in the form YYYY-MM-DD. " +
				"Without KEY_SIZE, such an algorithm's dates can only be moved earlier. Repeatable."
	).expiryOverrides()
	
	private val disableHashAlgorithm by option(
		"--disable-hash-algorithm",
		help = "Disable a hash algorithm for this profile (in addition to globally disabled ones). Repeatable."
	).enum<HashAlgorithm>().multiple()
	
	private val disableEncryptionAlgorithm by option(
		"--disable-encryption-algorithm",
		help = "Disable an encryption algorithm for this profile (in addition to globally disabled ones). Repeatable."
	).enum<EncryptionAlgorithm>().multiple()
	
	/**
	 * Returns true when at least one option that gives the profile a meaningful configuration
	 * was supplied. A profile with no settings is functionally identical to having no active
	 * profile and therefore has no purpose.
	 */
	private val hasAnyOption: Boolean
		get() = description != null ||
				hashAlgorithm != null || encryptionAlgorithm != null || signatureLevel != null ||
				timestampUrl != null || timestampUsername != null ||
				timestampPassword != null || timestampTimeout != null || timestampHashAlgorithm != null ||
				validationPolicy != null || validationPolicyFile != null ||
				algoExpirationLevel != null || algoExpirationLevelAfterUpdate != null ||
				algoExpiryOverride.isNotEmpty() ||
				disableHashAlgorithm.isNotEmpty() || disableEncryptionAlgorithm.isNotEmpty()
	
	override fun help(context: Context): String =
		"Create a named configuration profile"
	
	override fun run(): Unit = runBlocking {
		if (!hasAnyOption) {
			echo(
				"❌ No settings specified. Provide at least one option to create a meaningful profile. Use --help to see available options.",
				err = true
			)
			throw ProgramResult(1)
		}
		requirePersistentCredentialStore(timestampPassword, credentialStore)
		val selectedPolicy = requireUsableValidationPolicy(validationPolicy, validationPolicyFile) {
			configRepository.getCurrentConfig().global.validation.customPolicyPath
		}
		val tsConfig = buildTimestampConfig()
		val profile = ProfileConfig(
			name = name,
			description = description,
			hashAlgorithm = hashAlgorithm,
			encryptionAlgorithm = encryptionAlgorithm,
			signatureLevel = signatureLevel,
			timestampServer = tsConfig,
			disabledHashAlgorithms = disableHashAlgorithm.toSet(),
			disabledEncryptionAlgorithms = disableEncryptionAlgorithm.toSet(),
			validation = buildValidation(selectedPolicy)
		)
		manageProfile.upsert(profile).fold(
			ifLeft = { failWith(it, "Failed to save profile") },
			ifRight = {
				echo("✅ Profile '$name' saved.")
				warnIfTimestampPasswordInClear(tsConfig?.url, tsConfig?.username)
			}
		)
	}
	
	/**
	 * Build a [ValidationConfig] when any validation-related option is supplied, with [policy], the
	 * validation policy the options select ([requireUsableValidationPolicy]), and the policy file given.
	 * Returns null when no validation options are provided, so the profile inherits global settings.
	 */
	private fun buildValidation(policy: ValidationPolicyType?): ValidationConfig? {
		val hasAlgoConstraints = algoExpirationLevel != null ||
				algoExpirationLevelAfterUpdate != null || algoExpiryOverride.isNotEmpty()
		if (policy == null && !hasAlgoConstraints) return null
		val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
		val base = AlgorithmConstraintsConfig()
		return ValidationConfig(
			policyType = policy,
			customPolicyPath = validationPolicyFile?.toStoredPath(),
			algorithmConstraints = if (hasAlgoConstraints) base.copy(
				expirationLevel = algoExpirationLevel,
				expirationLevelAfterUpdate = algoExpirationLevelAfterUpdate,
				expirationDateOverrides = algoExpiryOverride.toMap()
			).stampedToday(today) else base
		)
	}
	
	/**
	 * Build a [TimestampServerConfig] from the provided options.
	 * When [timestampPassword] is supplied it is persisted in the OS keychain under
	 * [TimestampServerConfig.CREDENTIAL_SERVICE], keyed by the URL and username together
	 * (see [storeTimestampPassword]).
	 * The password itself is never written to the config file.
	 * Passing `"-"` as the password triggers an interactive hidden-input prompt via [passwordCallback].
	 * Before that, any timestamp server option, a blank `--timestamp-url` among them, stops the command
	 * with nothing saved while no URL is given ([requireTimestampServerUrl]): the profile's timestamp
	 * server would replace the global one, with an empty URL. So does a password while no username is
	 * given ([requireTimestampUsername]).
	 * A password the keychain does not keep stops the command before the profile is saved.
	 */
	private fun buildTimestampConfig(): TimestampServerConfig? {
		val effectiveUrl = timestampUrl ?: ""
		val effectiveUsername = timestampUsername
		val givesSetting = timestampUrl != null || timestampUsername != null || timestampPassword != null ||
				timestampTimeout != null || timestampHashAlgorithm != null
		if (givesSetting) requireTimestampServerUrl(effectiveUrl, PROFILE_TIMESTAMP_SERVER_NOTE)
		if (timestampPassword != null) requireTimestampUsername(effectiveUsername, PROFILE_TIMESTAMP_USERNAME_NOTE)
		val resolvedPassword = resolvePasswordOption(timestampPassword, passwordCallback)
		val hasTs = timestampUrl != null || timestampUsername != null ||
				resolvedPassword != null || timestampTimeout != null || timestampHashAlgorithm != null
		if (!hasTs) return null

		val effectiveCredentialKey = if (resolvedPassword != null && effectiveUsername != null) {
			storeTimestampPassword(credentialStore, effectiveUrl, effectiveUsername, resolvedPassword)
		} else null

		return TimestampServerConfig(
			url = effectiveUrl,
			username = effectiveUsername,
			credentialKey = effectiveCredentialKey,
			timeout = timestampTimeout ?: TimestampServerConfig.DEFAULT_TIMEOUT_MS,
			hashAlgorithm = timestampHashAlgorithm ?: TimestampServerConfig.DEFAULT_HASH_ALGORITHM,
		)
	}
}


package cz.pizavo.omnisign.commands.config.profile

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.AFTER_EXPIRY_OVERRIDE_HELP
import cz.pizavo.omnisign.cli.CLEAR_FLAGS_EPILOG
import cz.pizavo.omnisign.cli.EXPIRATION_LEVEL_AFTER_UPDATE_HELP
import cz.pizavo.omnisign.cli.EXPIRATION_LEVEL_HELP
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_SERVER_NOTE
import cz.pizavo.omnisign.cli.PROFILE_TIMESTAMP_USERNAME_NOTE
import cz.pizavo.omnisign.cli.asSensitive
import cz.pizavo.omnisign.cli.expiryOverrides
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.namingNewPassword
import cz.pizavo.omnisign.cli.refuseClearFlagClashes
import cz.pizavo.omnisign.cli.requirePersistentCredentialStore
import cz.pizavo.omnisign.cli.requireTimestampServerUrl
import cz.pizavo.omnisign.cli.requireTimestampUsername
import cz.pizavo.omnisign.cli.requireUsableValidationPolicy
import cz.pizavo.omnisign.cli.resolvePasswordOption
import cz.pizavo.omnisign.cli.toStoredPath
import cz.pizavo.omnisign.cli.warnIfExpiredAlgorithmsAccepted
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordInClear
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordLeftBehind
import cz.pizavo.omnisign.cli.withNewTimestampPassword
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.disabledOverrideError
import cz.pizavo.omnisign.domain.model.config.enums.*
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand for editing an existing named profile.
 *
 * Only the options that are explicitly supplied are updated; all others retain their
 * current values.  Use the corresponding [--clear-*] flags to explicitly unset
 * an optional field. A clear flag given with an option that sets what it removes stops the command with
 * nothing saved or stored ([refuseClearWithSetting]), except `--clear-algo-expiry-overrides` with
 * `--algo-expiry-override`, which replaces the stored overrides.
 *
 * The TSA password is stored in the OS-native credential store (keychain) and
 * never written to the plain-text config file. It is stored last, after every check of the edit, so that an
 * edit that is refused stores none. The options are then applied to the profile as it is stored by that time
 * ([ManageProfileUseCase.edit]), so that what another program changed in it meanwhile is kept.
 *
 * The file of the custom validation policy is stored absolute ([toStoredPath]), and giving it selects
 * that policy. The custom policy without a file, given here, kept in the profile or set in the global
 * configuration, and the file with another policy stop the command before anything is saved or stored
 * ([requireUsableValidationPolicy]).
 */
class ProfileEdit : CliktCommand(name = "edit"), KoinComponent {
	private val configRepository: ConfigRepository by inject()
	private val manageProfile: ManageProfileUseCase by inject()
	private val credentialStore: CredentialStore by inject()
	private val passwordCallback: PasswordCallback by inject()
	
	private val name by argument(help = "Name of the profile to edit")
	private val description by option("--description", "-d", help = "New profile description")
	private val clearDescription by option(
		"--clear-description",
		help = "Remove the profile description"
	).flag(default = false)
	private val hashAlgorithm by option(
		"--hash-algorithm", "-H",
		help = "New hash algorithm override"
	).enum<HashAlgorithm>()
	private val clearHashAlgorithm by option(
		"--clear-hash-algorithm",
		help = "Remove the hash algorithm override (fall back to global)"
	).flag(default = false)
	private val encryptionAlgorithm by option(
		"--encryption-algorithm", "-E",
		help = "New encryption (signing key) algorithm override"
	).enum<EncryptionAlgorithm>()
	private val clearEncryptionAlgorithm by option(
		"--clear-encryption-algorithm",
		help = "Remove the encryption algorithm override (fall back to global)"
	).flag(default = false)
	private val signatureLevel by option(
		"--signature-level", "-L",
		help = "New signature level override"
	).enum<SignatureLevel>()
	private val clearSignatureLevel by option(
		"--clear-signature-level",
		help = "Remove the signature level override (fall back to global)"
	).flag(default = false)
	private val timestampUrl by option("--timestamp-url", help = "New timestamp server URL")
	private val timestampUsername by option(
		"--timestamp-username",
		help = "New timestamp server HTTP Basic username"
	)
	private val timestampPassword by option(
		"--timestamp-password",
		help = "New timestamp server HTTP Basic password (stored in OS keychain; use '-' to prompt with hidden input)"
	).asSensitive()
	private val timestampTimeout by option(
		"--timestamp-timeout",
		help = "New timestamp server request timeout in milliseconds"
	).int()
	private val timestampHashAlgorithm by option(
		"--timestamp-hash-algorithm",
		help = "New hash algorithm timestamp requests digest with"
	).enum<HashAlgorithm>()
	private val clearTimestamp by option(
		"--clear-timestamp",
		help = "Remove the entire timestamp server configuration from this profile"
	).flag(default = false)
	private val validationPolicy by option(
		"--validation-policy",
		help = "New validation policy type override"
	).enum<ValidationPolicyType>()
	private val validationPolicyFile by option(
		"--validation-policy-file",
		help = "New validation policy XML file of the ${ValidationPolicyType.CUSTOM_FILE} policy, which it " +
				"selects; stored as an absolute path"
	).path(mustExist = true, canBeDir = false, mustBeReadable = true)
	private val clearValidationPolicy by option(
		"--clear-validation-policy",
		help = "Remove the validation policy override and the profile's policy file (fall back to global)"
	).flag(default = false)
	private val algoExpirationLevel by option(
		"--algo-expiration-level",
		help = EXPIRATION_LEVEL_HELP
	).enum<AlgorithmConstraintLevel>()
	private val algoExpirationLevelAfterUpdate by option(
		"--algo-expiration-level-after-update",
		help = EXPIRATION_LEVEL_AFTER_UPDATE_HELP
	).enum<AlgorithmConstraintLevel>()
	private val clearAlgoConstraints by option(
		"--clear-algo-constraints",
		help = "Remove both algorithm expiration levels and every per-algorithm expiration date override from " +
				"this profile (fall back to global)"
	).flag(default = false)
	private val algoExpiryOverride by option(
		"--algo-expiry-override",
		help = "Per-algorithm expiration date override: ALGORITHM=DATE, or ALGORITHM:KEY_SIZE=DATE " +
				"for one key-size entry of an algorithm the policy dates by key size, such as RSA " +
				"(e.g. RIPEMD160=2030-01-01, RSA:1900=2030-12-31), with DATE in the form YYYY-MM-DD. " +
				"Without KEY_SIZE, such an algorithm's dates can only be moved earlier. " +
				"$AFTER_EXPIRY_OVERRIDE_HELP Repeatable."
	).expiryOverrides()
	private val clearAlgoExpiryOverrides by option(
		"--clear-algo-expiry-overrides",
		help = "Remove all per-algorithm expiration date overrides from this profile; together with " +
				"--algo-expiry-override, replace them with the new ones"
	).flag(default = false)
	
	private val disableHashAlgorithm by option(
		"--disable-hash-algorithm",
		help = "Add a hash algorithm to this profile's disabled set. Repeatable."
	).enum<HashAlgorithm>().multiple()
	
	private val enableHashAlgorithm by option(
		"--enable-hash-algorithm",
		help = "Remove a hash algorithm from this profile's disabled set. Repeatable."
	).enum<HashAlgorithm>().multiple()
	
	private val disableEncryptionAlgorithm by option(
		"--disable-encryption-algorithm",
		help = "Add an encryption algorithm to this profile's disabled set. Repeatable."
	).enum<EncryptionAlgorithm>().multiple()
	
	private val enableEncryptionAlgorithm by option(
		"--enable-encryption-algorithm",
		help = "Remove an encryption algorithm from this profile's disabled set. Repeatable."
	).enum<EncryptionAlgorithm>().multiple()
	
	/**
	 * Returns true when at least one option or flag that modifies the profile was supplied.
	 */
	private val hasAnyChange: Boolean
		get() = description != null || clearDescription ||
				hashAlgorithm != null || clearHashAlgorithm ||
				encryptionAlgorithm != null || clearEncryptionAlgorithm ||
				signatureLevel != null || clearSignatureLevel ||
				timestampUrl != null || timestampUsername != null ||
				timestampPassword != null || timestampTimeout != null || timestampHashAlgorithm != null ||
				clearTimestamp ||
				validationPolicy != null || validationPolicyFile != null || clearValidationPolicy ||
				algoExpirationLevel != null || algoExpirationLevelAfterUpdate != null ||
				clearAlgoConstraints || algoExpiryOverride.isNotEmpty() || clearAlgoExpiryOverrides ||
				disableHashAlgorithm.isNotEmpty() || enableHashAlgorithm.isNotEmpty() ||
				disableEncryptionAlgorithm.isNotEmpty() || enableEncryptionAlgorithm.isNotEmpty()
	
	override fun help(context: Context): String =
		"Edit an existing configuration profile (only supplied options are changed)"
	
	override fun helpEpilog(context: Context): String = CLEAR_FLAGS_EPILOG
	
	override fun run(): Unit = runBlocking {
		if (!hasAnyChange) {
			echo(
				"❌ No changes specified. Provide at least one option to modify. Use --help to see available options.",
				err = true
			)
			throw ProgramResult(1)
		}
		refuseClearWithSetting()
		requirePersistentCredentialStore(timestampPassword, credentialStore)
		manageProfile.get(name).fold(
			ifLeft = { failWith(it) },
			ifRight = { existing ->
				val patched = buildPatchedProfile(existing)
				patched.disabledOverrideError()?.let { failWith(it, "Failed to save profile") }
				val newPassword = resolvePasswordOption(timestampPassword, passwordCallback)
				val updated = patched.copy(
					timestampServer = withNewTimestampPassword(patched.timestampServer, newPassword, credentialStore)
				)
				val newKey = updated.timestampServer?.credentialKey.takeIf { newPassword != null }
				manageProfile.edit(name) { stored ->
					val edited = buildPatchedProfile(stored)
					edited.copy(timestampServer = edited.timestampServer?.namingNewPassword(newKey))
				}.fold(
					ifLeft = { failWith(it, "Failed to save profile") },
					ifRight = {
						echo("✅ Profile '$name' updated.")
						warnIfTimestampPasswordLeftBehind(existing.timestampServer, updated.timestampServer)
						if (timestampUrl != null || timestampUsername != null) {
							updated.timestampServer.let { warnIfTimestampPasswordInClear(it?.url, it?.username) }
						}
						warnIfExpiredAlgorithmsAccepted(algoExpirationLevel, profile = name)
					}
				)
			}
		)
	}
	
	/**
	 * Stop the command with status 1, before a password is asked for or anything is stored or saved, when a clear
	 * flag is given with an option that sets what the flag removes ([refuseClearFlagClashes]).
	 * `--clear-algo-expiry-overrides` is missing on purpose: with `--algo-expiry-override` it replaces the stored
	 * overrides with the ones given ([patchAlgorithmConstraints]).
	 */
	private fun refuseClearWithSetting() = refuseClearFlagClashes(
		listOf(
			"--clear-description".takeIf { clearDescription } to
					listOfNotNull("--description".takeIf { description != null }),
			"--clear-hash-algorithm".takeIf { clearHashAlgorithm } to
					listOfNotNull("--hash-algorithm".takeIf { hashAlgorithm != null }),
			"--clear-encryption-algorithm".takeIf { clearEncryptionAlgorithm } to
					listOfNotNull("--encryption-algorithm".takeIf { encryptionAlgorithm != null }),
			"--clear-signature-level".takeIf { clearSignatureLevel } to
					listOfNotNull("--signature-level".takeIf { signatureLevel != null }),
			"--clear-timestamp".takeIf { clearTimestamp } to listOfNotNull(
				"--timestamp-url".takeIf { timestampUrl != null },
				"--timestamp-username".takeIf { timestampUsername != null },
				"--timestamp-password".takeIf { timestampPassword != null },
				"--timestamp-timeout".takeIf { timestampTimeout != null },
				"--timestamp-hash-algorithm".takeIf { timestampHashAlgorithm != null },
			),
			"--clear-validation-policy".takeIf { clearValidationPolicy } to listOfNotNull(
				"--validation-policy".takeIf { validationPolicy != null },
				"--validation-policy-file".takeIf { validationPolicyFile != null },
			),
			"--clear-algo-constraints".takeIf { clearAlgoConstraints } to listOfNotNull(
				"--algo-expiration-level".takeIf { algoExpirationLevel != null },
				"--algo-expiration-level-after-update".takeIf { algoExpirationLevelAfterUpdate != null },
				"--algo-expiry-override".takeIf { algoExpiryOverride.isNotEmpty() },
			),
		)
	)
	
	/**
	 * Merge the supplied options onto [existing], leaving untouched fields intact. Options that do not fit it,
	 * such as the custom validation policy while no file is set for it, stop the command
	 * ([requireUsableValidationPolicy]).
	 */
	@Suppress("CyclomaticComplexMethod")
	private suspend fun buildPatchedProfile(existing: ProfileConfig): ProfileConfig {
		val policy = if (clearValidationPolicy) {
			null
		} else {
			requireUsableValidationPolicy(validationPolicy, validationPolicyFile) {
				existing.validation?.customPolicyPath
					?: configRepository.getCurrentConfig().global.validation.customPolicyPath
			}
		}
		val patchedTs = buildPatchedTimestampConfig(existing.timestampServer)
		return existing.copy(
			description = when {
				clearDescription -> null
				description != null -> description
				else -> existing.description
			},
			hashAlgorithm = patchHashAlgorithm(existing),
			encryptionAlgorithm = patchEncryptionAlgorithm(existing),
			signatureLevel = patchSignatureLevel(existing),
			timestampServer = patchedTs,
			disabledHashAlgorithms =
				(existing.disabledHashAlgorithms + disableHashAlgorithm) - enableHashAlgorithm.toSet(),
			disabledEncryptionAlgorithms =
				(existing.disabledEncryptionAlgorithms + disableEncryptionAlgorithm) - enableEncryptionAlgorithm.toSet(),
			validation = patchValidation(existing, policy)
		)
	}
	
	/**
	 * Resolve the patched hash algorithm field.
	 */
	private fun patchHashAlgorithm(existing: ProfileConfig) = when {
		clearHashAlgorithm -> null
		hashAlgorithm != null -> hashAlgorithm
		else -> existing.hashAlgorithm
	}
	
	/**
	 * Resolve the patched encryption algorithm field: clear it when requested,
	 * set a new value when provided, or keep the existing one.
	 */
	private fun patchEncryptionAlgorithm(existing: ProfileConfig) = when {
		clearEncryptionAlgorithm -> null
		encryptionAlgorithm != null -> encryptionAlgorithm
		else -> existing.encryptionAlgorithm
	}
	
	/**
	 * Resolve the patched signature level field.
	 */
	private fun patchSignatureLevel(existing: ProfileConfig) = when {
		clearSignatureLevel -> null
		signatureLevel != null -> signatureLevel
		else -> existing.signatureLevel
	}
	
	/**
	 * Resolve the patched validation config field. [policy], the policy the options select, sets the
	 * policy type and [validationPolicyFile] the profile's custom policy file, while
	 * [clearValidationPolicy] unsets both, so the profile inherits the global policy again. The
	 * algorithm constraint options are merged onto the existing value. Everything else in the profile's
	 * validation section, such as its trusted lists, is kept, and a section left with nothing set is
	 * dropped.
	 */
	private fun patchValidation(existing: ProfileConfig, policy: ValidationPolicyType?): ValidationConfig? {
		val changesAlgoConstraints = algoExpirationLevel != null ||
				algoExpirationLevelAfterUpdate != null ||
				algoExpiryOverride.isNotEmpty() || clearAlgoExpiryOverrides || clearAlgoConstraints
		if (policy == null && !clearValidationPolicy && !changesAlgoConstraints) {
			return existing.validation
		}
		
		val base = existing.validation ?: ValidationConfig()
		return base.copy(
			policyType = if (clearValidationPolicy) null else policy ?: base.policyType,
			customPolicyPath = when {
				clearValidationPolicy -> null
				else -> validationPolicyFile?.toStoredPath() ?: base.customPolicyPath
			},
			algorithmConstraints = if (changesAlgoConstraints) patchAlgorithmConstraints(base) else base.algorithmConstraints,
		).takeUnless { it == ValidationConfig() }
	}
	
	/**
	 * Resolve the patched [AlgorithmConstraintsConfig] — reset when [clearAlgoConstraints] is set, otherwise
	 * the provided options merged onto the existing value: [clearAlgoExpiryOverrides] takes every stored
	 * override away before [algoExpiryOverride] adds its own.
	 */
	private fun patchAlgorithmConstraints(base: ValidationConfig): AlgorithmConstraintsConfig {
		if (clearAlgoConstraints) return AlgorithmConstraintsConfig()
		val existing = base.algorithmConstraints
		val kept = if (clearAlgoExpiryOverrides) emptyMap() else existing.expirationDateOverrides
		return existing.copy(
			expirationLevel = algoExpirationLevel ?: existing.expirationLevel,
			expirationLevelAfterUpdate = algoExpirationLevelAfterUpdate
				?: existing.expirationLevelAfterUpdate,
			expirationDateOverrides = kept + algoExpiryOverride.toMap()
		)
	}
	
	/**
	 * Patch [existing] timestamp config with the supplied options, the password aside, which
	 * [withNewTimestampPassword] stores afterwards.
	 * When [clearTimestamp] is set the entire TSA block is removed, which [refuseClearWithSetting] gives with no
	 * other timestamp server option.
	 * The stored password is kept while the URL points at the same server, and left behind once it points at
	 * another ([TimestampServerConfig.credentialKeyKeptFor]).
	 * Any timestamp server option, a blank `--timestamp-url` among them, stops the command with nothing saved
	 * while no URL is given or stored ([requireTimestampServerUrl]): a profile that uses the global timestamp
	 * server would get one of its own, with an empty URL. So does a password while no username is given or
	 * stored ([requireTimestampUsername]).
	 */
	private fun buildPatchedTimestampConfig(existing: TimestampServerConfig?): TimestampServerConfig? {
		if (clearTimestamp) return null
		val baseUrl = timestampUrl ?: existing?.url ?: ""
		val effectiveUsername = timestampUsername ?: existing?.username
		val givesSetting = timestampUrl != null || timestampUsername != null ||
				timestampTimeout != null || timestampHashAlgorithm != null
		if (givesSetting || timestampPassword != null) requireTimestampServerUrl(baseUrl, PROFILE_TIMESTAMP_SERVER_NOTE)
		if (timestampPassword != null) requireTimestampUsername(effectiveUsername, PROFILE_TIMESTAMP_USERNAME_NOTE)
		if (!givesSetting) return existing

		return TimestampServerConfig(
			url = baseUrl,
			username = effectiveUsername,
			credentialKey = existing?.credentialKeyKeptFor(baseUrl),
			timeout = timestampTimeout ?: existing?.timeout ?: TimestampServerConfig.DEFAULT_TIMEOUT_MS,
			hashAlgorithm = timestampHashAlgorithm ?: existing?.hashAlgorithm
				?: TimestampServerConfig.DEFAULT_HASH_ALGORITHM,
		)
	}
}


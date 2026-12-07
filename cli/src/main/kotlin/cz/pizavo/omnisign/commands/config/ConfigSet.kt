package cz.pizavo.omnisign.commands.config

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.boolean
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.expiryOverrides
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.requirePersistentCredentialStore
import cz.pizavo.omnisign.cli.requireTimestampServerUrl
import cz.pizavo.omnisign.cli.requireTimestampUsername
import cz.pizavo.omnisign.cli.requireUsableValidationPolicy
import cz.pizavo.omnisign.cli.resolvePasswordOption
import cz.pizavo.omnisign.cli.storeTimestampPassword
import cz.pizavo.omnisign.cli.toStoredPath
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordLeftBehind
import cz.pizavo.omnisign.domain.model.config.enums.*
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Clock

/**
 * CLI subcommand for modifying the global (default) configuration.
 * Only the provided options will be changed; omitted options remain unchanged.
 *
 * The TSA password is stored in the OS-native credential store (keychain) and
 * never written to the plain-text config file. It is stored before the configuration is saved, and a
 * password the store does not keep stops the command with nothing saved.
 *
 * The file of the custom validation policy is stored absolute ([toStoredPath]), and giving it selects
 * that policy. The custom policy without a file, given here or stored, and the file with another
 * policy stop the command before anything is saved or stored ([requireUsableValidationPolicy]).
 *
 * `--check-revocation` and `--use-eu-lotl` take Clikt's boolean words in any case: true/false,
 * yes/no, on/off, 1/0, and t/f and y/n. Any other value is a usage error, so nothing is saved.
 */
class ConfigSet : CliktCommand(name = "set"), KoinComponent {
	private val configRepository: ConfigRepository by inject()
	private val setGlobalConfig: SetGlobalConfigUseCase by inject()
	private val credentialStore: CredentialStore by inject()
	private val passwordCallback: PasswordCallback by inject()
	
	private val hashAlgorithm by option(
		"--hash-algorithm", "-H",
		help = "Default hash algorithm (${HashAlgorithm.entries.joinToString { it.name }})"
	).enum<HashAlgorithm>()
	
	private val encryptionAlgorithm by option(
		"--encryption-algorithm", "-E",
		help = "Default encryption algorithm (${EncryptionAlgorithm.entries.joinToString { it.name }})"
	).enum<EncryptionAlgorithm>()
	
	private val signatureLevel by option(
		"--signature-level", "-L",
		help = "Default signature level (${SignatureLevel.entries.joinToString { it.name }})"
	).enum<SignatureLevel>()
	
	private val timestampUrl by option(
		"--timestamp-url",
		help = "Default timestamp server URL"
	)
	
	private val timestampUsername by option(
		"--timestamp-username",
		help = "Default timestamp server HTTP Basic username"
	)
	
	private val timestampPassword by option(
		"--timestamp-password",
		help = "Default timestamp server HTTP Basic password (stored in OS keychain; use '-' to prompt with hidden input)"
	)
	
	private val timestampTimeout by option(
		"--timestamp-timeout",
		help = "Default timestamp server request timeout in milliseconds"
	).int()
	
	private val timestampHashAlgorithm by option(
		"--timestamp-hash-algorithm",
		help = "Hash algorithm timestamp requests digest with (${HashAlgorithm.entries.joinToString { it.name }}); " +
				"SHA512 when never set. Set SHA256 for a server that refuses SHA512 with badAlg."
	).enum<HashAlgorithm>()
	
	private val validationPolicy by option(
		"--validation-policy",
		help = "Default validation policy (${ValidationPolicyType.entries.joinToString { it.name }})"
	).enum<ValidationPolicyType>()
	
	private val validationPolicyFile by option(
		"--validation-policy-file",
		help = "Validation policy XML file of the ${ValidationPolicyType.CUSTOM_FILE} policy, which it selects; " +
				"stored as an absolute path"
	).path(mustExist = true, canBeDir = false, mustBeReadable = true)
	
	private val checkRevocation by option(
		"--check-revocation",
		help = "Check certificate revocation status (true/false, yes/no, on/off or 1/0, in any case)"
	).boolean()
	
	private val useEuLotl by option(
		"--use-eu-lotl",
		help = "Use EU List of Trusted Lists for validation (true/false, yes/no, on/off or 1/0, in any case)"
	).boolean()
	
	private val algoExpirationLevel by option(
		"--algo-expiration-level",
		help = "Severity when an algorithm's expiration date has passed " +
				"(${AlgorithmConstraintLevel.entries.joinToString { it.name }})"
	).enum<AlgorithmConstraintLevel>()
	
	private val algoExpirationLevelAfterUpdate by option(
		"--algo-expiration-level-after-update",
		help = "Severity after the policy update date " +
				"(${AlgorithmConstraintLevel.entries.joinToString { it.name }})"
	).enum<AlgorithmConstraintLevel>()
	
	private val algoExpiryOverride by option(
		"--algo-expiry-override",
		help = "Per-algorithm expiration date override in ALGORITHM=DATE format, or " +
				"ALGORITHM:KEY_SIZE=DATE for one key-size entry of an algorithm the policy dates by " +
				"key size, such as RSA (e.g. RIPEMD160=2030-01-01, RSA:1900=2030-12-31), with DATE " +
				"in the form YYYY-MM-DD. Without KEY_SIZE, such an algorithm's dates can only be " +
				"moved earlier. Repeatable. Hash algorithm dates apply to both pre-signing checks " +
				"and DSS validation."
	).expiryOverrides()
	
	private val disableHashAlgorithm by option(
		"--disable-hash-algorithm",
		help = "Globally disable a hash algorithm so it cannot be selected at any level. Repeatable."
	).enum<HashAlgorithm>().multiple()
	
	private val enableHashAlgorithm by option(
		"--enable-hash-algorithm",
		help = "Re-enable a globally disabled hash algorithm. Repeatable."
	).enum<HashAlgorithm>().multiple()
	
	private val disableEncryptionAlgorithm by option(
		"--disable-encryption-algorithm",
		help = "Globally disable an encryption algorithm so it cannot be selected at any level. Repeatable."
	).enum<EncryptionAlgorithm>().multiple()
	
	private val enableEncryptionAlgorithm by option(
		"--enable-encryption-algorithm",
		help = "Re-enable a globally disabled encryption algorithm. Repeatable."
	).enum<EncryptionAlgorithm>().multiple()

	private val pkcs11ProbeTimeout by option(
		"--pkcs11-probe-timeout",
		help = "Maximum seconds to wait for a single PKCS#11 library probe (1–120)"
	).int()
	
	private val trustedListRefreshInterval by option(
		"--trusted-list-refresh-interval",
		help = "Hours a downloaded trusted list (EU LOTL/custom) is kept before the background refresh re-fetches it (minimum 1)"
	).int()

	override fun help(context: Context): String =
		"Set global configuration defaults"
	
	override fun run(): Unit = runBlocking {
		if (listOf(
				hashAlgorithm, encryptionAlgorithm, signatureLevel, timestampUrl, timestampUsername,
				timestampPassword, timestampTimeout, timestampHashAlgorithm, validationPolicy, validationPolicyFile,
				checkRevocation, useEuLotl, algoExpirationLevel, algoExpirationLevelAfterUpdate, pkcs11ProbeTimeout,
				trustedListRefreshInterval
			)
				.all { it == null } && algoExpiryOverride.isEmpty()
				&& disableHashAlgorithm.isEmpty() && enableHashAlgorithm.isEmpty()
				&& disableEncryptionAlgorithm.isEmpty() && enableEncryptionAlgorithm.isEmpty()
		) {
			echo("No options provided. Run 'config set --help' for available options.")
			return@runBlocking
		}
		requirePersistentCredentialStore(timestampPassword, credentialStore)
		val stored = configRepository.getCurrentConfig().global
		val selectedPolicy = requireUsableValidationPolicy(validationPolicy, validationPolicyFile) {
			stored.validation.customPolicyPath
		}
		val storedTimestampServer = stored.timestampServer
		val updatedTimestampServer = buildTimestampConfig(storedTimestampServer)

		val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
		val result = setGlobalConfig {
			val hasAlgoChange = algoExpirationLevel != null || algoExpirationLevelAfterUpdate != null ||
					algoExpiryOverride.isNotEmpty()
			copy(
				defaultHashAlgorithm = hashAlgorithm ?: defaultHashAlgorithm,
				defaultEncryptionAlgorithm = encryptionAlgorithm ?: defaultEncryptionAlgorithm,
				defaultSignatureLevel = signatureLevel ?: defaultSignatureLevel,
				timestampServer = updatedTimestampServer,
				disabledHashAlgorithms = (disabledHashAlgorithms + disableHashAlgorithm) - enableHashAlgorithm.toSet(),
				disabledEncryptionAlgorithms = (disabledEncryptionAlgorithms + disableEncryptionAlgorithm) - enableEncryptionAlgorithm.toSet(),
				pkcs11ProbeTimeoutSeconds = pkcs11ProbeTimeout?.toLong()?.coerceIn(1, 120)
					?: pkcs11ProbeTimeoutSeconds,
				trustedListRefreshIntervalHours = trustedListRefreshInterval?.toLong()?.coerceAtLeast(1)
					?: trustedListRefreshIntervalHours,
				validation = validation.copy(
					policyType = selectedPolicy ?: validation.policyType,
					customPolicyPath = validationPolicyFile?.toStoredPath() ?: validation.customPolicyPath,
					checkRevocation = checkRevocation ?: validation.checkRevocation,
					useEuLotl = useEuLotl ?: validation.useEuLotl,
					algorithmConstraints = validation.algorithmConstraints.copy(
						expirationLevel = algoExpirationLevel
							?: validation.algorithmConstraints.expirationLevel,
						expirationLevelAfterUpdate = algoExpirationLevelAfterUpdate
							?: validation.algorithmConstraints.expirationLevelAfterUpdate,
						expirationDateOverrides = validation.algorithmConstraints.expirationDateOverrides
								+ algoExpiryOverride.toMap()
					).let { if (hasAlgoChange) it.stampedToday(today) else it })
			)
		}
		result.fold(
			ifLeft = { failWith(it, "Failed to save configuration") },
			ifRight = {
				echo("✅ Global configuration updated.")
				warnIfTimestampPasswordLeftBehind(storedTimestampServer, updatedTimestampServer)
			}
		)
	}
	
	/**
	 * Build the updated [TimestampServerConfig], merging CLI options onto [existing].
	 * When [timestampPassword] is supplied it is persisted in the OS keychain under
	 * [TimestampServerConfig.CREDENTIAL_SERVICE], keyed by the effective URL and username
	 * together (see [storeTimestampPassword]). The password itself is never written to the config file.
	 * Without a new password the stored one is kept while the URL points at the same server, and left
	 * behind once it points at another ([TimestampServerConfig.credentialKeyKeptFor]).
	 * Passing `"-"` as the password triggers an interactive hidden-input prompt via [passwordCallback].
	 * Before that, any timestamp server option, a blank `--timestamp-url` among them, stops the command
	 * with nothing saved while no URL is given or stored ([requireTimestampServerUrl]), and so does a
	 * password while no username is ([requireTimestampUsername]).
	 *
	 * [run] builds it before the update, from the same current configuration the update is applied to,
	 * so that a password the keychain does not keep stops the command before anything is saved.
	 */
	private fun buildTimestampConfig(existing: TimestampServerConfig?): TimestampServerConfig? {
		val base = existing ?: TimestampServerConfig(url = "")
		val effectiveUrl = timestampUrl ?: base.url
		val effectiveUsername = timestampUsername ?: base.username
		val givesSetting = timestampUrl != null || timestampUsername != null || timestampPassword != null ||
				timestampTimeout != null || timestampHashAlgorithm != null
		if (givesSetting) requireTimestampServerUrl(effectiveUrl)
		if (timestampPassword != null) requireTimestampUsername(effectiveUsername)
		val resolvedPassword = resolvePasswordOption(timestampPassword, passwordCallback)
		val hasUpdate = timestampUrl != null || timestampUsername != null ||
				resolvedPassword != null || timestampTimeout != null || timestampHashAlgorithm != null
		if (!hasUpdate) return existing

		val effectiveCredentialKey = if (resolvedPassword != null && effectiveUsername != null) {
			storeTimestampPassword(credentialStore, effectiveUrl, effectiveUsername, resolvedPassword)
		} else {
			base.credentialKeyKeptFor(effectiveUrl)
		}

		return base.copy(
			url = effectiveUrl,
			username = effectiveUsername,
			credentialKey = effectiveCredentialKey,
			timeout = timestampTimeout ?: base.timeout,
			hashAlgorithm = timestampHashAlgorithm ?: base.hashAlgorithm,
		)
	}
}


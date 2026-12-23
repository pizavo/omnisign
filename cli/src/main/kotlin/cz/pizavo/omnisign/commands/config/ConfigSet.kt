package cz.pizavo.omnisign.commands.config

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.boolean
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.ProxyOptions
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
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordLeftBehind
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.*
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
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
 *
 * The `--clear-*` flags remove a setting, as those of `config profile edit` remove a profile's:
 * `--clear-encryption-algorithm` leaves the algorithm to the signing key, `--clear-timestamp` removes the
 * timestamp server, and `--clear-algo-constraints` and `--clear-algo-expiry-overrides` remove the algorithm
 * constraints or only their date overrides, which `--remove-algo-expiry-override` removes one at a time. A
 * clear flag given with an option that sets what it removes stops the command with nothing saved
 * ([refuseClearWithSetting]).
 *
 * The `--proxy-*` options ([ProxyOptions]) set the HTTP proxy of the online requests, its password
 * stored in the keychain as the timestamp server's is.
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

	private val clearEncryptionAlgorithm by option(
		"--clear-encryption-algorithm",
		help = "Remove the default encryption algorithm, so that it is inferred from the signing key"
	).flag(default = false)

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
	).asSensitive()
	
	private val timestampTimeout by option(
		"--timestamp-timeout",
		help = "Default timestamp server request timeout in milliseconds"
	).int()
	
	private val timestampHashAlgorithm by option(
		"--timestamp-hash-algorithm",
		help = "Hash algorithm timestamp requests digest with (${HashAlgorithm.entries.joinToString { it.name }}); " +
				"SHA512 when never set. Set SHA256 for a server that refuses SHA512 with badAlg."
	).enum<HashAlgorithm>()

	private val clearTimestamp by option(
		"--clear-timestamp",
		help = "Remove the entire default timestamp server configuration"
	).flag(default = false)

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

	private val clearAlgoConstraints by option(
		"--clear-algo-constraints",
		help = "Remove both algorithm expiration levels, every per-algorithm expiration date override and the " +
				"policy update date (back to the validation policy's own)"
	).flag(default = false)

	private val algoExpiryOverride by option(
		"--algo-expiry-override",
		help = "Per-algorithm expiration date override in ALGORITHM=DATE format, or " +
				"ALGORITHM:KEY_SIZE=DATE for one key-size entry of an algorithm the policy dates by " +
				"key size, such as RSA (e.g. RIPEMD160=2030-01-01, RSA:1900=2030-12-31), with DATE " +
				"in the form YYYY-MM-DD. Without KEY_SIZE, such an algorithm's dates can only be " +
				"moved earlier. Repeatable. Hash algorithm dates apply to both pre-signing checks " +
				"and DSS validation."
	).expiryOverrides()

	private val clearAlgoExpiryOverrides by option(
		"--clear-algo-expiry-overrides",
		help = "Remove all per-algorithm expiration date overrides"
	).flag(default = false)

	private val removeAlgoExpiryOverride by option(
		"--remove-algo-expiry-override",
		help = "Remove one per-algorithm expiration date override, named ALGORITHM or ALGORITHM:KEY_SIZE as " +
				"'config show' lists it (e.g. RIPEMD160, RSA:1900). Repeatable."
	).convert("ALG[:SIZE]") { entry ->
		entry.trim().takeUnless { it.isEmpty() || '=' in it }
			?: fail("'$entry' is not ALGORITHM or ALGORITHM:KEY_SIZE, such as RIPEMD160 or RSA:1900")
	}.multiple()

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

	private val proxy by ProxyOptions()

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
				&& !clearEncryptionAlgorithm && !clearTimestamp && !clearAlgoConstraints && !clearAlgoExpiryOverrides
				&& removeAlgoExpiryOverride.isEmpty() && !proxy.given
		) {
			echo("No options provided. Run 'config set --help' for available options.")
			return@runBlocking
		}
		refuseClearWithSetting()
		requirePersistentCredentialStore(timestampPassword, credentialStore)
		val stored = configRepository.getCurrentConfig().global
		proxy.check(this@ConfigSet, stored.proxy, credentialStore)
		val selectedPolicy = requireUsableValidationPolicy(validationPolicy, validationPolicyFile) {
			stored.validation.customPolicyPath
		}
		val storedTimestampServer = stored.timestampServer
		val updatedTimestampServer = buildTimestampConfig(storedTimestampServer)
		val updatedProxy = proxy.updated(this@ConfigSet, stored.proxy, credentialStore, passwordCallback)

		val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
		val result = setGlobalConfig {
			copy(
				defaultHashAlgorithm = hashAlgorithm ?: defaultHashAlgorithm,
				defaultEncryptionAlgorithm = if (clearEncryptionAlgorithm) {
					null
				} else {
					encryptionAlgorithm ?: defaultEncryptionAlgorithm
				},
				defaultSignatureLevel = signatureLevel ?: defaultSignatureLevel,
				timestampServer = updatedTimestampServer,
				disabledHashAlgorithms = (disabledHashAlgorithms + disableHashAlgorithm) - enableHashAlgorithm.toSet(),
				disabledEncryptionAlgorithms = (disabledEncryptionAlgorithms + disableEncryptionAlgorithm) - enableEncryptionAlgorithm.toSet(),
				pkcs11ProbeTimeoutSeconds = pkcs11ProbeTimeout?.toLong()?.coerceIn(1, 120)
					?: pkcs11ProbeTimeoutSeconds,
				trustedListRefreshIntervalHours = trustedListRefreshInterval?.toLong()?.coerceAtLeast(1)
					?: trustedListRefreshIntervalHours,
				proxy = updatedProxy,
				validation = validation.copy(
					policyType = selectedPolicy ?: validation.policyType,
					customPolicyPath = validationPolicyFile?.toStoredPath() ?: validation.customPolicyPath,
					checkRevocation = checkRevocation ?: validation.checkRevocation,
					useEuLotl = useEuLotl ?: validation.useEuLotl,
					algorithmConstraints = patchAlgorithmConstraints(validation.algorithmConstraints, today),
				)
			)
		}
		result.fold(
			ifLeft = { failWith(it, "Failed to save configuration") },
			ifRight = {
				echo("✅ Global configuration updated.")
				warnIfTimestampPasswordLeftBehind(storedTimestampServer, updatedTimestampServer)
				proxy.warnIfPasswordLeftBehind(this@ConfigSet, stored.proxy, updatedProxy)
				if (timestampUrl != null || timestampUsername != null) {
					warnIfTimestampPasswordInClear(updatedTimestampServer?.url, updatedTimestampServer?.username)
				}
				warnOfOverridesNotSet(stored.validation.algorithmConstraints)
			}
		)
	}

	/**
	 * Stop the command with status 1, before anything is saved or stored, when a clear flag is given with an
	 * option that sets what the flag removes, as `config profile edit` refuses `--clear-validation-policy`
	 * with `--validation-policy-file`: which of the two was meant cannot be told. So does
	 * `--remove-algo-expiry-override` with an `--algo-expiry-override` of the same name.
	 */
	private fun refuseClearWithSetting() {
		val setsOverride = "--algo-expiry-override".takeIf { algoExpiryOverride.isNotEmpty() }
		val clashes = listOf(
			"--clear-encryption-algorithm".takeIf { clearEncryptionAlgorithm } to
					listOfNotNull("--encryption-algorithm".takeIf { encryptionAlgorithm != null }),
			"--clear-timestamp".takeIf { clearTimestamp } to listOfNotNull(
				"--timestamp-url".takeIf { timestampUrl != null },
				"--timestamp-username".takeIf { timestampUsername != null },
				"--timestamp-password".takeIf { timestampPassword != null },
				"--timestamp-timeout".takeIf { timestampTimeout != null },
				"--timestamp-hash-algorithm".takeIf { timestampHashAlgorithm != null },
			),
			"--clear-algo-constraints".takeIf { clearAlgoConstraints } to listOfNotNull(
				"--algo-expiration-level".takeIf { algoExpirationLevel != null },
				"--algo-expiration-level-after-update".takeIf { algoExpirationLevelAfterUpdate != null },
				setsOverride,
			),
			"--clear-algo-expiry-overrides".takeIf { clearAlgoExpiryOverrides } to listOfNotNull(setsOverride),
		) + proxy.clashes()
		clashes.forEach { (flag, settings) ->
			if (flag != null && settings.isNotEmpty()) {
				refuse("$flag removes what ${settings.joinToString(" and ")} would set")
			}
		}
		val setAndRemoved = algoExpiryOverride.map { it.first }.filter { it in removeAlgoExpiryOverride }
		if (setAndRemoved.isNotEmpty()) {
			refuse(
				"--remove-algo-expiry-override removes the override of ${setAndRemoved.joinToString()} that " +
						"--algo-expiry-override would set"
			)
		}
	}

	/**
	 * End the command with status 1 after printing [clash], the two options that contradict each other, on
	 * stderr, with nothing saved.
	 */
	private fun refuse(clash: String): Nothing {
		echo("❌ $clash, so nothing was saved. Give only one of them.", err = true)
		throw ProgramResult(1)
	}

	/**
	 * The global algorithm constraints with the options applied to [existing].
	 *
	 * [clearAlgoConstraints] resets them, as `config profile edit` resets a profile's, the policy update date
	 * included: the validation policy's own levels and dates apply again, and the built-in update date.
	 * Otherwise [clearAlgoExpiryOverrides] or [removeAlgoExpiryOverride] take overrides away before
	 * [algoExpiryOverride] adds its own, and the result is stamped with [today]
	 * ([AlgorithmConstraintsConfig.stampedToday]) when a level or an override is given, or an override was
	 * removed; one that is not set is not removed, so naming it changes nothing and leaves the date alone.
	 */
	private fun patchAlgorithmConstraints(
		existing: AlgorithmConstraintsConfig,
		today: LocalDate,
	): AlgorithmConstraintsConfig {
		if (clearAlgoConstraints) return AlgorithmConstraintsConfig()
		val kept = if (clearAlgoExpiryOverrides) {
			emptyMap()
		} else {
			existing.expirationDateOverrides - removeAlgoExpiryOverride.toSet()
		}
		val patched = existing.copy(
			expirationLevel = algoExpirationLevel ?: existing.expirationLevel,
			expirationLevelAfterUpdate = algoExpirationLevelAfterUpdate ?: existing.expirationLevelAfterUpdate,
			expirationDateOverrides = kept + algoExpiryOverride.toMap(),
		)
		val changed = algoExpirationLevel != null || algoExpirationLevelAfterUpdate != null ||
				algoExpiryOverride.isNotEmpty() || kept.size < existing.expirationDateOverrides.size
		return if (changed) patched.stampedToday(today) else patched
	}

	/**
	 * Warn of each override [removeAlgoExpiryOverride] names that [existing], the constraints as they were
	 * before the save, did not hold, as when its name is spelt otherwise than `config show` lists it: none
	 * was removed for it. A clear flag that removed every override leaves nothing to warn of.
	 */
	private fun warnOfOverridesNotSet(existing: AlgorithmConstraintsConfig) {
		if (clearAlgoConstraints || clearAlgoExpiryOverrides) return
		removeAlgoExpiryOverride.filter { it !in existing.expirationDateOverrides }.forEach { key ->
			echo(
				"⚠️ No expiration date override is set for $key, so none was removed. 'config show' lists " +
						"the overrides that are set.",
				err = true
			)
		}
	}

	/**
	 * Build the updated [TimestampServerConfig], merging CLI options onto [existing], or `null` when
	 * [clearTimestamp] removes it, which [refuseClearWithSetting] gives with no other timestamp server option.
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
		if (clearTimestamp) return null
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


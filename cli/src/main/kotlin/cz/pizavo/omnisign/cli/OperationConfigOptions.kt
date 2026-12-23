package cz.pizavo.omnisign.cli

import arrow.core.flatMap
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretSource
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.OperationConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TimestampServerOverride
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.platform.PasswordCallback

/**
 * Reusable Clikt option group for on-execute configuration overrides.
 * Any command can include this group to allow the user to override config settings
 * at runtime without modifying the stored configuration. The overrides of the signature a
 * command makes are in [SigningConfigOptions], which only a command that signs takes.
 *
 * TSA credentials supplied here are held in memory only for the duration of the
 * current invocation and are never written to any file or the OS keychain.
 * To persist credentials permanently use `config set --timestamp-password`.
 */
class OperationConfigOptions : OptionGroup(
	name = "Config overrides",
	help = "Override configuration settings for this single execution"
) {
	/** Override the timestamp server URL for this operation. */
	val timestampUrl by option(
		"--timestamp-url",
		help = "Timestamp server URL override"
	)
	
	/** Override the timestamp server HTTP Basic username for this operation. */
	val timestampUsername by option(
		"--timestamp-username",
		help = "Timestamp server HTTP Basic username override"
	)
	
	/**
	 * Override the timestamp server HTTP Basic password for this operation, as given on the
	 * command line. This value is used in-memory only and is never written to disk or the OS keychain.
	 * To persist credentials permanently use `config set --timestamp-password`.
	 *
	 * Without it, [toOperationConfig] takes the password from the environment: from
	 * [TIMESTAMP_PASSWORD_ENVVAR], from the file `OMNISIGN_TIMESTAMP_PASSWORD_FILE` names, or from
	 * the systemd credential of that name. The variable's name is fixed rather than inferred from
	 * `autoEnvvarPrefix`, so it is the same on every command that takes this group.
	 *
	 * **Security note:** A value in the variable is readable in `/proc/<pid>/environ` on Linux
	 * by the same OS user, and a file is not. Prefer the OS credential store for long-lived credentials.
	 */
	val timestampPassword by option(
		"--timestamp-password",
		help = "Timestamp server HTTP Basic password override (in-memory only, not persisted). " +
				"Use '-' to prompt with hidden input. Also read from $TIMESTAMP_PASSWORD_ENVVAR, " +
				"or from the file ${TIMESTAMP_PASSWORD_ENVVAR}${SecretSource.FILE_SUFFIX} names."
	).asSensitive().commandLineOnly()
	
	/** Override the timestamp server request timeout (milliseconds) for this operation. */
	val timestampTimeout by option(
		"--timestamp-timeout",
		help = "Timestamp server request timeout override in milliseconds"
	).int()
	
	/**
	 * Override the hash algorithm of the message imprint a timestamp request sends, for this
	 * operation. Separate from [SigningConfigOptions.hashAlgorithm], which the signature digests with.
	 */
	val timestampHashAlgorithm by option(
		"--timestamp-hash-algorithm",
		help = "Hash algorithm the timestamp request digests with, for this operation " +
				"(${HashAlgorithm.entries.joinToString { it.name }}). Set SHA256 for a server that refuses " +
				"the default SHA512 with badAlg."
	).enum<HashAlgorithm>()
	
	/** Override the validation policy type for this operation. */
	val validationPolicy by option(
		"--validation-policy",
		help = "Validation policy type override (${ValidationPolicyType.entries.joinToString { it.name }})"
	).enum<ValidationPolicyType>()
	
	/**
	 * When set, custom trusted lists from the global config are excluded from the
	 * resolved trusted list set for this operation ([resolve]). Only profile-level and
	 * operation-level TLs remain active, so without a profile no custom trusted list does.
	 */
	val noGlobalTls by option(
		"--no-global-tls",
		help = "Exclude global custom trusted lists — use only the active profile's TLs"
	).flag(default = false)
	
	/**
	 * Whether [timestampUrl] or [timestampUsername] is given, so that the timestamp server the command uses is set
	 * on its command line.
	 */
	val setsTimestampServer: Boolean
		get() = timestampUrl != null || timestampUsername != null

	/** Hash algorithms additionally disabled for this single operation. */
	val disableHashAlgorithm by option(
		"--disable-hash-algorithm",
		help = "Disable a hash algorithm for this operation only. Repeatable."
	).enum<HashAlgorithm>().multiple()
	
	/** Encryption algorithms additionally disabled for this single operation. */
	val disableEncryptionAlgorithm by option(
		"--disable-encryption-algorithm",
		help = "Disable an encryption algorithm for this operation only. Repeatable."
	).enum<EncryptionAlgorithm>().multiple()
	
	/**
	 * Build an [OperationConfig] from the provided CLI options.
	 * Only non-null values are included; null means "use the resolved default".
	 * When any timestamp option is supplied a [TimestampServerOverride] is constructed, holding
	 * only the options given, so that every option left out, the URL, timeout and hash algorithm included,
	 * keeps its stored value during [cz.pizavo.omnisign.domain.model.config.ResolvedConfig.resolve].
	 * The runtime password, from [timestampPassword] or else the environment (see
	 * [resolveSecretOption]), is carried in the override object but is never written to any
	 * persistent store.
	 *
	 * @param passwordCallback Used to prompt interactively when [timestampPassword] is [PASSWORD_PROMPT_SENTINEL].
	 * @param secretReader Reads the password from the environment when [timestampPassword] is not given.
	 * @param environment Returns the value of a variable: the command context's
	 *   [readEnvvar][com.github.ajalt.clikt.core.Context.readEnvvar], which an option group cannot reach.
	 * @param signing The overrides of the signature, from the [SigningConfigOptions] of a command that signs,
	 *   or `null` for a command that makes no signature.
	 * @return The overrides, or the error that refused the password set in the environment.
	 */
	fun toOperationConfig(
		passwordCallback: PasswordCallback,
		secretReader: EnvironmentSecretReader,
		environment: (String) -> String?,
		signing: SigningConfigOptions? = null,
	): OperationResult<OperationConfig> = resolveSecretOption(
		commandLineValue = timestampPassword,
		variable = TIMESTAMP_PASSWORD_ENVVAR,
		environment = environment,
		secretReader = secretReader,
		passwordCallback = passwordCallback,
		prompt = "Timestamp server password",
	).map { resolvedPassword ->
		val hasTimestampOverride = timestampUrl != null || timestampUsername != null ||
				resolvedPassword != null || timestampTimeout != null || timestampHashAlgorithm != null
		
		val tsOverride = if (hasTimestampOverride) {
			TimestampServerOverride(
				url = timestampUrl,
				username = timestampUsername,
				runtimePassword = resolvedPassword,
				timeout = timestampTimeout,
				hashAlgorithm = timestampHashAlgorithm,
			)
		} else null
		
		OperationConfig(
			hashAlgorithm = signing?.hashAlgorithm,
			encryptionAlgorithm = signing?.encryptionAlgorithm,
			signatureLevel = signing?.signatureLevel,
			timestampServer = tsOverride,
			validation = validationPolicy?.let { ValidationConfig(policyType = it) },
			disabledHashAlgorithms = disableHashAlgorithm.toSet(),
			disabledEncryptionAlgorithms = disableEncryptionAlgorithm.toSet()
		)
	}

	/**
	 * Resolve the configuration an operation runs with: [global], then [profile], then the overrides these
	 * options give ([toOperationConfig]), leaving out the global custom trusted lists with [noGlobalTls].
	 * Every command that takes these options resolves its configuration here, so each option acts the same
	 * way on all of them.
	 *
	 * @param global The global configuration.
	 * @param profile The profile the operation runs under, or `null` for none.
	 * @param passwordCallback Used to prompt interactively when [timestampPassword] is [PASSWORD_PROMPT_SENTINEL].
	 * @param secretReader Reads the password from the environment when [timestampPassword] is not given.
	 * @param environment Returns the value of a variable: the command context's
	 *   [readEnvvar][com.github.ajalt.clikt.core.Context.readEnvvar], which an option group cannot reach.
	 * @param signing The overrides of the signature, from the [SigningConfigOptions] of a command that signs,
	 *   or `null` for a command that makes no signature.
	 * @return The resolved configuration, or the error that refused the password set in the environment or
	 *   the configuration the layers make up.
	 */
	fun resolve(
		global: GlobalConfig,
		profile: ProfileConfig?,
		passwordCallback: PasswordCallback,
		secretReader: EnvironmentSecretReader,
		environment: (String) -> String?,
		signing: SigningConfigOptions? = null,
	): OperationResult<ResolvedConfig> =
		toOperationConfig(passwordCallback, secretReader, environment, signing).flatMap { operationConfig ->
			ResolvedConfig.resolve(
				global = global,
				profile = profile,
				operationOverrides = operationConfig,
				excludeGlobalTls = noGlobalTls,
			)
		}

	companion object {
		/** Variable that supplies the password when [timestampPassword] is not given, on every command that takes this group. */
		const val TIMESTAMP_PASSWORD_ENVVAR = "OMNISIGN_TIMESTAMP_PASSWORD"
	}
}

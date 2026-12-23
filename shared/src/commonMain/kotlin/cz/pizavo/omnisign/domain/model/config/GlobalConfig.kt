package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import kotlinx.serialization.Serializable

/**
 * Global configuration settings.
 */
@Serializable
data class GlobalConfig(
	/**
	 * Default hash algorithm for signing.
	 */
	val defaultHashAlgorithm: HashAlgorithm = HashAlgorithm.SHA256,
	
	/**
	 * Default encryption (signing key) algorithm for signing.
	 * Null means DSS will infer the algorithm from the certificate's key type.
	 */
	val defaultEncryptionAlgorithm: EncryptionAlgorithm? = null,
	
	/**
	 * Default signature level.
	 */
	val defaultSignatureLevel: SignatureLevel = SignatureLevel.PADES_BASELINE_B,
	
	/**
	 * Hash algorithms that are globally disabled and cannot be selected at any level.
	 * A profile or operation override that names a globally disabled algorithm is rejected
	 * during config resolution.
	 */
	val disabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
	
	/**
	 * Encryption algorithms that are globally disabled and cannot be selected at any level.
	 * A profile or operation override that names a globally disabled algorithm is rejected
	 * during config resolution.
	 */
	val disabledEncryptionAlgorithms: Set<EncryptionAlgorithm> = emptySet(),
	
	/**
	 * Timestamp server configuration.
	 */
	val timestampServer: TimestampServerConfig? = null,
	
	/**
	 * OCSP configuration.
	 */
	val ocsp: OcspConfig = OcspConfig(),
	
	/**
	 * CRL configuration.
	 */
	val crl: CrlConfig = CrlConfig(),
	
	/**
	 * Validation policy settings.
	 */
	val validation: ValidationConfig = ValidationConfig(),

	/**
	 * User-registered PKCS#11 middleware libraries.
	 *
	 * These are merged into token discovery on top of OS-native autodiscovery and the
	 * built-in fallback candidate list.  Use this to register middleware that the
	 * autodiscovery cannot find (e.g., non-standard install paths, vendor-specific tokens,
	 * or libraries bundled alongside the application).
	 *
	 * Libraries whose [CustomPkcs11Library.path] does not exist on disk at discovery time
	 * are silently skipped.
	 */
	val customPkcs11Libraries: List<CustomPkcs11Library> = emptyList(),

	/**
	 * Maximum time in seconds to wait for a single PKCS#11 library probe subprocess
	 * before killing it.
	 *
	 * Acts as a safety net for middleware that hangs without responding; probes that
	 * crash (SIGSEGV, SIGABRT) exit immediately and are handled without waiting for
	 * this timeout.  Must be in the range 1–120.
	 */
	val pkcs11ProbeTimeoutSeconds: Long = 30,

	/**
	 * How long, in hours, a downloaded trusted list (EU LOTL and custom TLs) is kept
	 * before the background refresh cycle fetches it again. A custom list kept in a
	 * local file is read from that file whenever it is loaded or refreshed instead,
	 * however young its cached copy.
	 *
	 * This is intentionally a **process-global** setting with no profile or operation
	 * override: the parsed EU LOTL trust source is shared across every profile, so a
	 * single coherent refresh interval is the only coherent choice. Modeled on
	 * [pkcs11ProbeTimeoutSeconds] — a plain global knob that never enters
	 * [cz.pizavo.omnisign.domain.model.config.ResolvedConfig] resolution.
	 *
	 * Consumers clamp this to a minimum of 1 hour so a misconfigured value cannot
	 * hammer the European Commission's trusted-list endpoints. A value too large to count
	 * in milliseconds saturates rather than wrapping round, and then leaves the lists
	 * without a scheduled refresh.
	 *
	 * Defaults to 4 hours, below the 6-hour `TLFreshness` limit that the ETSI validation
	 * policy applies to eIDAS qualification: DSS compares the validation time against the
	 * trusted list's last successful synchronization and warns that "the trusted list is
	 * not considered as fresh" once that gap exceeds the limit. A longer interval leaves
	 * every qualified validation carrying that warning for the remainder of each cycle,
	 * so the default keeps a margin for the refresh duration, clock skew and a missed tick.
	 * Re-synchronizing an unchanged list is cheap — DSS re-stamps it on a matching digest
	 * without re-parsing or re-verifying it.
	 */
	val trustedListRefreshIntervalHours: Long = 4,

	/**
	 * The HTTP proxy every online request goes through: those to the timestamp server, the OCSP
	 * responders and CRLs, the trusted lists and the issuers of certificates. `null` leaves them to
	 * the proxy the operating system's settings or the JVM's proxy properties name, or to none.
	 *
	 * Like [trustedListRefreshIntervalHours], it belongs to the machine rather than to a kind of
	 * operation, so no profile or operation overrides it; [ResolvedConfig.resolve] carries it over
	 * unchanged.
	 */
	val proxy: HttpProxyConfig? = null,
)

/**
 * Why this global configuration cannot be saved, or `null` when it can.
 *
 * A [GlobalConfig.defaultHashAlgorithm] or [GlobalConfig.defaultEncryptionAlgorithm] that is also
 * among the algorithms the configuration disables would make every resolution of it fail, so the
 * use cases that save a global configuration, a change to it and an import alike, refuse one with
 * this error before anything is saved. The same goes for the hash algorithm the
 * [GlobalConfig.timestampServer] is set to, which would make every operation that adds a timestamp
 * fail.
 */
fun GlobalConfig.disabledDefaultError(): ConfigurationError.InvalidConfiguration? {
	if (defaultHashAlgorithm in disabledHashAlgorithms) {
		return ConfigurationError.cannotDisableDefaultHash(defaultHashAlgorithm.name)
	}
	val encryption = defaultEncryptionAlgorithm
	if (encryption != null && encryption in disabledEncryptionAlgorithms) {
		return ConfigurationError.cannotDisableDefaultEncryption(encryption.name)
	}
	val timestampHash = timestampServer?.hashAlgorithm
	if (timestampHash != null && timestampHash in disabledHashAlgorithms) {
		return ConfigurationError.cannotDisableTimestampHash(timestampHash.name)
	}
	return null
}

/**
 * Why the algorithm constraints of this global configuration cannot be imported, or `null` when
 * they can: a date that is not in the form `YYYY-MM-DD`, as [invalidDate] finds it. The validation
 * policy and the pre-signing check would pass over such a date as if it were not there, so the use
 * case that imports a configuration refuses one with this error, naming the field and what it
 * holds, before anything is saved.
 */
fun GlobalConfig.invalidAlgorithmDateError(): ConfigurationError.InvalidConfiguration? =
	validation.algorithmConstraints.invalidDate()?.let { (field, text) ->
		ConfigurationError.algorithmDateInvalid(field, text)
	}

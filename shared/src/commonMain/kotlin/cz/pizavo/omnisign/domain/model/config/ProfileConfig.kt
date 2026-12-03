package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import kotlinx.serialization.Serializable

/**
 * Profile-specific configuration.
 * Each field can override the corresponding global setting.
 */
@Serializable
data class ProfileConfig(
	/**
	 * Profile name.
	 */
	val name: String,
	
	/**
	 * Profile description.
	 */
	val description: String? = null,
	
	/**
	 * Override default hash algorithm.
	 */
	val hashAlgorithm: HashAlgorithm? = null,
	
	/**
	 * Override the default encryption (signing key) algorithm.
	 * Null means fall back to the global setting (or DSS key-type inference).
	 */
	val encryptionAlgorithm: EncryptionAlgorithm? = null,
	
	/**
	 * Hash algorithms disabled by this profile in addition to any that are already disabled
	 * at the global level.  Algorithms in this set cannot be selected by an operation override
	 * when this profile is active.  Empty means no extra restriction beyond the global set.
	 */
	val disabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
	
	/**
	 * Encryption algorithms disabled by this profile in addition to any that are already
	 * disabled at the global level.  Empty means no extra restriction beyond the global set.
	 */
	val disabledEncryptionAlgorithms: Set<EncryptionAlgorithm> = emptySet(),
	
	/**
	 * Override default signature level.
	 */
	val signatureLevel: SignatureLevel? = null,
	
	/**
	 * Override timestamp server configuration.
	 */
	val timestampServer: TimestampServerConfig? = null,
	
	/**
	 * Override OCSP configuration.
	 */
	val ocsp: OcspConfig? = null,
	
	/**
	 * Override CRL configuration.
	 */
	val crl: CrlConfig? = null,
	
	/**
	 * Override validation configuration.
	 */
	val validation: ValidationConfig? = null
)

/**
 * Why this profile cannot be saved, or `null` when it can.
 *
 * A [ProfileConfig.hashAlgorithm] or [ProfileConfig.encryptionAlgorithm] override that is also
 * among the algorithms the profile disables would make every resolution through the profile fail,
 * so the use cases that save a profile, an upsert and an import alike, refuse one with this error
 * before anything is saved. The same goes for the hash algorithm the profile's
 * [ProfileConfig.timestampServer] is set to, which would make every operation through the profile
 * that adds a timestamp fail.
 */
fun ProfileConfig.disabledOverrideError(): ConfigurationError.InvalidConfiguration? {
	val hash = hashAlgorithm
	if (hash != null && hash in disabledHashAlgorithms) {
		return ConfigurationError.profileDisablesOwnHash(name, hash.name)
	}
	val encryption = encryptionAlgorithm
	if (encryption != null && encryption in disabledEncryptionAlgorithms) {
		return ConfigurationError.profileDisablesOwnEncryption(name, encryption.name)
	}
	val timestampHash = timestampServer?.hashAlgorithm
	if (timestampHash != null && timestampHash in disabledHashAlgorithms) {
		return ConfigurationError.profileDisablesOwnTimestampHash(name, timestampHash.name)
	}
	return null
}

/**
 * Why the algorithm constraints of this profile cannot be imported, or `null` when they can: a date
 * that is not in the form `YYYY-MM-DD`, as [invalidDate] finds it. The validation policy and the
 * pre-signing check would pass over such a date as if it were not there, so the use cases that
 * import a profile, alone or in a whole configuration, refuse one with this error, naming the
 * profile, the field and what it holds, before anything is saved.
 */
fun ProfileConfig.invalidAlgorithmDateError(): ConfigurationError.InvalidConfiguration? =
	validation?.algorithmConstraints?.invalidDate()?.let { (field, text) ->
		ConfigurationError.profileAlgorithmDateInvalid(name, field, text)
	}

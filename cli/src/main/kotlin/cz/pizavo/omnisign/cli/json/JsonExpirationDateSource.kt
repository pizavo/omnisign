package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * Where the expiration date that `algorithms hash list --json` gives a hash algorithm comes from.
 */
@Serializable
enum class JsonExpirationDateSource {
	/** The ETSI TS 119 312 date of the DSS default validation policy, which OmniSign bundles. */
	BUNDLED,

	/** An `--algo-expiry-override` of the global configuration or of the profile. */
	OVERRIDE,
}

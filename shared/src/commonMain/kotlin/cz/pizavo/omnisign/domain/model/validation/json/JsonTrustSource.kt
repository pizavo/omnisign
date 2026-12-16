package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for a certificate trust source.
 *
 * @property type Source kind — `"TRUSTED_LIST"`, `"GLOBAL_STORE"`, or `"PROFILE_STORE"`.
 * @property name The trusted list's name (`TRUSTED_LIST`) or the profile name (`PROFILE_STORE`);
 *   `null` for the global store.
 */
@Serializable
data class JsonTrustSource(
    val type: String,
    val name: String?,
)

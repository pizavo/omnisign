package cz.pizavo.omnisign.config

import com.fasterxml.jackson.annotation.JsonProperty
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * Jackson mixin for [TimestampServerConfig] when loading the server's signing.yml.
 *
 * Exposes the in-memory [TimestampServerConfig.runtimePassword] under the YAML key
 * `password`, so a provider supplies the TSA HTTP Basic password from the environment
 * (`password: "${OMNISIGN_TSA_PASSWORD}"`). The value is a [Sensitive] held only in memory
 * (the field is `@Transient` for kotlinx serialization, so it is never written to disk),
 * which suits a headless server where the OS-keyring `credentialKey` path is unavailable.
 */
internal abstract class TimestampServerConfigMixin {
	@get:JsonProperty("password")
	abstract val runtimePassword: Sensitive<String>?
}

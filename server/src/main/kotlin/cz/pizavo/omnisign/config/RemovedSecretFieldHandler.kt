package cz.pizavo.omnisign.config

import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.DeserializationProblemHandler

/**
 * Jackson [DeserializationProblemHandler] that translates a YAML attempt to set one of
 * the secrets [ServerSecrets] reads into a targeted error naming the environment variable
 * the operator should use.
 *
 * Without this handler, the secret-removal would still be enforced (Jackson's
 * `FAIL_ON_UNKNOWN_PROPERTIES = true` rejects unknown fields per [ServerConfigLoader]),
 * but the error would only say that `tls` holds an unknown key — accurate but
 * unhelpful. This handler intercepts the names an operator would give such a secret and
 * substitutes an operator-actionable message pointing at the env var. A name that belongs to
 * one block is intercepted there only, so that the message names the variable of that block's
 * secret: `keystorePassword` is the TLS keystore's under `tls:` and the signing keystore's
 * under `operations:`.
 *
 * It throws a [ConfigLoadException] for such a name, whose message [ConfigDocument] passes on, and
 * returns `false` for every other unknown property. That tells Jackson the property was not handled,
 * so the load fails as it does for any unknown key. It never returns `true`, with which Jackson would
 * take the property as handled and go on.
 *
 * The set of intercepted names overlaps deliberately with `OMNISIGN_OIDC_<NAME>_CLIENT_SECRET`
 * derivation: `clientSecret` appears in every OIDC provider entry, so a YAML attempt to
 * set it triggers this handler regardless of which provider it belongs to. The targeted
 * error names the env-var convention rather than the specific provider's env var,
 * because at this point in Jackson's pipeline we cannot reliably look up the surrounding
 * provider context.
 */
class RemovedSecretFieldHandler : DeserializationProblemHandler() {

    override fun handleUnknownProperty(
        ctxt: DeserializationContext,
        p: JsonParser,
        deserializer: ValueDeserializer<*>?,
        beanOrClass: Any?,
        propertyName: String,
    ): Boolean {
        when (propertyName) {
            "keystorePassword", "signingKeystorePassword" -> {
                if (parentLooksLike(beanOrClass, "OperationsConfig")) {
                    throw ConfigLoadException(
                        "operations.$propertyName cannot be set in YAML. Set the " +
                            "${ServerSecrets.SIGNING_KEYSTORE_PASSWORD_ENV} environment variable instead.",
                    )
                }
                if (propertyName == "keystorePassword" && parentLooksLike(beanOrClass, "TlsConfig")) {
                    throw ConfigLoadException(
                        "tls.keystorePassword cannot be set in YAML. Set the " +
                            "${ServerSecrets.TLS_KEYSTORE_PASSWORD_ENV} environment variable instead.",
                    )
                }
            }
            "privateKeyPassword" -> {
                if (parentLooksLike(beanOrClass, "TlsConfig")) {
                    throw ConfigLoadException(
                        "tls.privateKeyPassword cannot be set in YAML. Set the " +
                            "${ServerSecrets.TLS_PRIVATE_KEY_PASSWORD_ENV} environment variable instead " +
                            "(or omit it to fall back to the keystore password).",
                    )
                }
            }
            "secret" -> {
                if (parentLooksLike(beanOrClass, "SessionConfig")) {
                    throw ConfigLoadException(
                        "auth.session.secret cannot be set in YAML. Set the " +
                            "${ServerSecrets.JWT_SECRET_ENV} environment variable instead.",
                    )
                }
            }
            "password" -> {
                if (parentLooksLike(beanOrClass, "OutboundProxyConfig")) {
                    throw ConfigLoadException(
                        "outboundProxy.password cannot be set in YAML. Set the " +
                            "${ServerSecrets.PROXY_PASSWORD_ENV} environment variable instead.",
                    )
                }
            }
            "clientSecret" -> throw ConfigLoadException(
                "OIDC provider clientSecret cannot be set in YAML. Set the per-provider " +
                    "OMNISIGN_OIDC_<NAME>_CLIENT_SECRET environment variable instead — " +
                    "the <NAME> portion is the provider's `name` field uppercased with " +
                    "non-alphanumeric characters replaced by `_` (e.g. name: \"google\" → " +
                    "OMNISIGN_OIDC_GOOGLE_CLIENT_SECRET).",
            )
        }
        return false
    }

    /**
     * Cheap class-name probe used to scope a field name to the block whose secret it names: the
     * keystore passwords to `TlsConfig` and `OperationsConfig`, and the generic `secret` and
     * `password` to `SessionConfig` and `OutboundProxyConfig`. Under another block the message
     * would name the wrong variable, and a future config addition might use the same key name
     * legitimately.
     */
    private fun parentLooksLike(beanOrClass: Any?, simpleName: String): Boolean {
        val cls = when (beanOrClass) {
            is Class<*> -> beanOrClass
            null -> null
            else -> beanOrClass::class.java
        }
        return cls?.simpleName == simpleName
    }
}

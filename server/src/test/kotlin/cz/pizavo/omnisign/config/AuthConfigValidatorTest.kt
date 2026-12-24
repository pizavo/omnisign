package cz.pizavo.omnisign.config

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/**
 * Unit tests for [validateAuthConfig] — startup-time misconfiguration checks for OIDC
 * provider blocks and for the durations of the `session` block.
 */
class AuthConfigValidatorTest : FunSpec({

    /** A provider named [name] that signs in users of [allowedEmailDomains] who carry [requiredClaims]. */
    fun oidc(
        name: String,
        allowedEmailDomains: List<String>,
        requiredClaims: Map<String, List<String>>? = null,
    ) = OidcProviderConfig(
        name = name,
        clientId = "id",
        discoveryUrl = "https://idp.example/.well-known/openid-configuration",
        allowedEmailDomains = allowedEmailDomains,
        requiredClaims = requiredClaims,
    )

    test("accepts a null AuthConfig (auth disabled)") {
        validateAuthConfig(null)
    }

    test("accepts an AuthConfig with no providers") {
        validateAuthConfig(AuthConfig(providers = emptyList()))
    }

    test("accepts an OIDC provider with the wildcard allowedEmailDomains") {
        validateAuthConfig(AuthConfig(providers = listOf(oidc("g", listOf("*")))))
    }

    test("accepts an OIDC provider with a concrete allowedEmailDomains list") {
        validateAuthConfig(AuthConfig(providers = listOf(oidc("g", listOf("contoso.com", "fabrikam.com")))))
    }

    test("rejects a provider name longer than the sessions database holds, and says what to change") {
        validateAuthConfig(AuthConfig(providers = listOf(oidc("p".repeat(64), listOf("*")))))

        val name = "p".repeat(65)
        val ex = shouldThrow<IllegalArgumentException> {
            validateAuthConfig(AuthConfig(providers = listOf(oidc(name, listOf("*")))))
        }
        ex.message!! shouldContain "provider '$name' has a name of more than 64 characters"
        ex.message!! shouldContain "Shorten the name"
    }

    test("rejects \"*\" beside other allowedEmailDomains entries and names the provider") {
        for (domains in listOf(listOf("*", "osu.cz"), listOf("osu.cz", "*"))) {
            val ex = shouldThrow<IllegalArgumentException> {
                validateAuthConfig(AuthConfig(providers = listOf(oidc("keycloak", domains))))
            }
            ex.message!! shouldContain "keycloak"
            ex.message!! shouldContain "beside other entries"
        }
    }

    test("rejects an allowedEmailDomains entry no address can match and names the provider and the entry") {
        val entries = listOf("@osu.cz", "*.osu.cz", "https://osu.cz", " osu.cz", "osu.cz.", "claß.com", "")
        for (entry in entries) {
            val ex = shouldThrow<IllegalArgumentException> {
                validateAuthConfig(AuthConfig(providers = listOf(oidc("eduid", listOf("muni.cz", entry)))))
            }
            ex.message!! shouldContain "eduid"
            ex.message!! shouldContain "'$entry'"
        }
    }

    test("accepts internationalised domains in either spelling, and the wildcard given twice") {
        validateAuthConfig(
            AuthConfig(providers = listOf(oidc("g", listOf("bücher.de", "xn--bcher-kva.de", "xn--cla-pia.com")))),
        )
        validateAuthConfig(AuthConfig(providers = listOf(oidc("h", listOf("*", "*")))))
    }

    test("rejects an OIDC provider with an empty allowedEmailDomains list and names the provider") {
        val ex = shouldThrow<IllegalArgumentException> {
            validateAuthConfig(AuthConfig(providers = listOf(oidc("acme-idp", emptyList()))))
        }
        ex.message!! shouldContain "acme-idp"
        ex.message!! shouldContain "allowedEmailDomains"
        ex.message!! shouldContain "[\"*\"]"
    }

    test("rejects a requiredClaims entry with an empty accepted-values list and names the offending key") {
        val ex = shouldThrow<IllegalArgumentException> {
            validateAuthConfig(
                AuthConfig(
                    providers = listOf(
                        oidc(
                            name = "eduid",
                            allowedEmailDomains = listOf("*"),
                            requiredClaims = mapOf("schac_home_organization" to emptyList()),
                        ),
                    ),
                ),
            )
        }
        ex.message!! shouldContain "eduid"
        ex.message!! shouldContain "schac_home_organization"
        ex.message!! shouldContain "no accepted values"
    }

    test("validates every OIDC provider in the list (failure on the second provider surfaces)") {
        val good = oidc("good", listOf("*"))
        val bad = oidc("bad", emptyList())
        val ex = shouldThrow<IllegalArgumentException> {
            validateAuthConfig(AuthConfig(providers = listOf(good, bad)))
        }
        ex.message!! shouldContain "bad"
    }

    test("accepts an empty allowedRedirectUris (no browser hand-off configured)") {
        validateAuthConfig(AuthConfig(providers = listOf(oidc("g", listOf("*"))), allowedRedirectUris = emptyList()))
    }

    test("accepts an https allowedRedirectUris entry") {
        validateAuthConfig(
            AuthConfig(
                providers = listOf(oidc("g", listOf("*"))),
                allowedRedirectUris = listOf("https://omnisign.example.com/"),
            ),
        )
    }

    test("accepts an http allowedRedirectUris entry on a loopback host (local development)") {
        validateAuthConfig(
            AuthConfig(
                providers = listOf(oidc("g", listOf("*"))),
                allowedRedirectUris = listOf("http://localhost:8080/", "http://127.0.0.1:3000/app"),
            ),
        )
    }

    test("rejects a non-absolute allowedRedirectUris entry") {
        val ex = shouldThrow<IllegalArgumentException> {
            validateAuthConfig(
                AuthConfig(
                    providers = listOf(oidc("g", listOf("*"))),
                    allowedRedirectUris = listOf("/app"),
                ),
            )
        }
        ex.message!! shouldContain "/app"
        ex.message!! shouldContain "absolute URL"
    }

    test("rejects a plain-http allowedRedirectUris entry on a non-loopback host") {
        val ex = shouldThrow<IllegalArgumentException> {
            validateAuthConfig(
                AuthConfig(
                    providers = listOf(oidc("g", listOf("*"))),
                    allowedRedirectUris = listOf("http://omnisign.example.com/"),
                ),
            )
        }
        ex.message!! shouldContain "omnisign.example.com"
        ex.message!! shouldContain "https"
    }

    test("names a rejected allowedRedirectUris entry without the credentials in it") {
        val shownEntries = mapOf(
            "http://user:secret@host/path?key=token#x" to "http://...@host/path?...",
            "ftp://user:secret@host/path?key=token#x" to "ftp://...@host/path?...",
            "https://user:secret^@host/path?key=token#x" to "https://...@host/path?...",
            "http://user:12/secret@host/path" to "http://...",
            "http://host/path" to "http://host/path",
        )
        for ((entry, shown) in shownEntries) {
            val ex = shouldThrow<IllegalArgumentException> {
                validateAuthConfig(
                    AuthConfig(providers = listOf(oidc("g", listOf("*"))), allowedRedirectUris = listOf(entry)),
                )
            }
            ex.message!! shouldContain "auth.allowedRedirectUris entry '$shown' "
            listOf("secret", "token", "user:", "'user'", "#x").forEach { ex.message!! shouldNotContain it }
        }
    }

    test("rejects a non-http(s) scheme in an allowedRedirectUris entry") {
        shouldThrow<IllegalArgumentException> {
            validateAuthConfig(
                AuthConfig(
                    providers = listOf(oidc("g", listOf("*"))),
                    allowedRedirectUris = listOf("ftp://omnisign.example.com/"),
                ),
            )
        }
    }

    test("accepts an http allowedRedirectUris entry on the IPv6 loopback or an upper-case localhost") {
        validateAuthConfig(
            AuthConfig(
                providers = listOf(oidc("g", listOf("*"))),
                allowedRedirectUris = listOf("http://[::1]:8080/", "http://LOCALHOST:3000/app"),
            ),
        )
    }

    /** A Sign in with Apple provider requesting [scopes]. */
    fun apple(scopes: List<String>) = OidcProviderConfig(
        name = "apple",
        preset = SsoProviderPreset.APPLE,
        clientId = "com.example.omnisign",
        allowedEmailDomains = listOf("contoso.com"),
        scopes = scopes,
    )

    test("accepts an Apple provider requesting only the scopes Apple offers") {
        for (scopes in listOf(listOf("openid", "email"), listOf("openid", "name", "email"), listOf("openid"))) {
            validateAuthConfig(AuthConfig(providers = listOf(apple(scopes))))
        }
    }

    test("rejects an Apple provider requesting a scope Apple does not offer, the default profile included") {
        val defaults = OidcProviderConfig(
            name = "apple",
            preset = SsoProviderPreset.APPLE,
            clientId = "com.example.omnisign",
            allowedEmailDomains = listOf("contoso.com"),
        ).scopes
        val cases = listOf(
            defaults to "profile",
            listOf("openid", "email", "offline_access") to "offline_access",
        )
        for ((scopes, unsupported) in cases) {
            val ex = shouldThrow<IllegalArgumentException> {
                validateAuthConfig(AuthConfig(providers = listOf(apple(scopes))))
            }
            ex.message!! shouldContain "'apple'"
            ex.message!! shouldContain "requests the scopes $unsupported,"
            ex.message!! shouldContain "scopes: [openid, email]"
        }
    }

    test("leaves the scopes of a provider that is not Apple to the provider") {
        val provider = oidc("g", listOf("*")).copy(scopes = listOf("openid", "profile", "offline_access"))
        validateAuthConfig(AuthConfig(providers = listOf(provider)))
    }

    test("accepts session durations of one second, and an access token meant to outlast its session") {
        val oneSecond =
            SessionConfig(tokenExpirySeconds = 1, refreshTokenLifetimeSeconds = 1, maxSessionSeconds = 1)
        shouldNotThrowAny {
            validateAuthConfig(AuthConfig(session = oneSecond))
            validateAuthConfig(AuthConfig(session = SessionConfig(tokenExpirySeconds = 28_801)))
        }
    }

    test("rejects a session duration of 0 or less, naming the setting, its value and what it would do") {
        for (seconds in listOf(0L, -1L)) {
            val refused = listOf(
                Triple(
                    "tokenExpirySeconds",
                    SessionConfig(tokenExpirySeconds = seconds),
                    "let every access token expire as it is issued",
                ),
                Triple(
                    "refreshTokenLifetimeSeconds",
                    SessionConfig(refreshTokenLifetimeSeconds = seconds),
                    "let every refresh token expire as it is issued",
                ),
                Triple(
                    "maxSessionSeconds",
                    SessionConfig(maxSessionSeconds = seconds),
                    "end every session as it starts",
                ),
            )
            for ((setting, session, effect) in refused) {
                for (enabled in listOf(true, false)) {
                    withClue("$setting $seconds, enabled $enabled") {
                        val ex = shouldThrow<IllegalArgumentException> {
                            validateAuthConfig(AuthConfig(enabled = enabled, session = session))
                        }
                        ex.message!! shouldContain "auth.session.$setting is $seconds, which would $effect"
                        ex.message!! shouldContain "1 or more"
                    }
                }
            }
        }
    }
})

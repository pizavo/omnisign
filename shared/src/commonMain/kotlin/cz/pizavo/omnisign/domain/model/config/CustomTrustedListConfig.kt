package cz.pizavo.omnisign.domain.model.config

import kotlinx.serialization.Serializable

/**
 * A registered external trusted list source.
 *
 * The [source] field is where the TL XML is read from: a URL DSS downloads it over, `https://`
 * above all, or `http://`, `ftp://` or `ldap://`, or the `file:` URL of a locally stored XML file.
 * The CLI's `config tl add` and the desktop app store a file path given to them as its `file:` URL,
 * and a URL with its scheme in lower case, which DSS matches only so.
 *
 * When [signingCertPath] is provided, the TL is used only while its own XML signature
 * verifies against that certificate: a TL that is unsigned, signed with another key or
 * changed after it was signed supplies no trust — strongly recommended for non-EU TLs
 * that are not reachable through the LOTL chain. Without it, the TL is trusted
 * unconditionally.
 */
@Serializable
data class CustomTrustedListConfig(
    /**
     * Human-readable label used to reference this trusted list in CLI commands and profiles.
     */
    val name: String,

    /**
     * Source of the trusted list XML.
     * Accepted formats:
     * - `https://…` — fetched online at validation time
     * - `http://…`, `ftp://…` or `ldap://…` — fetched online too, `http://` unencrypted, so that
     *   only [signingCertPath] keeps a change on the way from being trusted
     * - `file:///absolute/path/to/tl.xml` or `file:/absolute/path/to/tl.xml` — loaded from the
     *   local filesystem
     */
    val source: String,

    /**
     * Optional path to the PEM or DER certificate the TL's XML signature must verify against.
     * When null the TL signature is not verified (use only for internal/development TLs).
     */
    val signingCertPath: String? = null
)


package cz.pizavo.omnisign.domain.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.time.Instant

/**
 * Information about an available certificate from a token, used for listing and selection.
 *
 * [keyUsages] contains the X.509 key usage extension values such as `"digitalSignature"`
 * or `"nonRepudiation"`. The list is empty when the token does not expose usage bits.
 *
 * [isQualified] and [isQscd] are derived from the QCStatements X.509 extension at
 * discovery time; `null` means the extension was absent or unreadable on the certificate.
 *
 * [tokenName] is the human-readable name of the source the certificate was read from
 * (e.g. the hardware-token label or `"Windows Certificate Store (MY)"`); it lets the UI
 * distinguish the same certificate present on more than one source. [alias] embeds the
 * same provenance (`…@<sourceId>`) so selection and signing resolve to the chosen source.
 *
 * [subjectDN] and [issuerDN] are written as RFC 2253 specifies (`X500Principal.getName()`),
 * the form [alias] takes its common name from, so the name
 * [cz.pizavo.omnisign.domain.model.value.commonNameOf] reads from [subjectDN] is the one in
 * [alias].
 *
 * [otherAliases] are further aliases that name this certificate and no other one of its source, such as one
 * an earlier version listed it under, and signing takes them too. They serve to find a certificate by a saved
 * alias, as a server's list of allowed ones does, and are not part of the serialized form.
 *
 * [fingerprint] is the SHA-256 fingerprint of the certificate in lower-case hexadecimal digits, or `null`
 * when it is unknown, as in a listing a server sent, since it is not part of the serialized form either. The
 * UI hands it back as [cz.pizavo.omnisign.domain.model.parameters.SigningParameters.certificateFingerprint],
 * so that no other certificate with the same [alias] signs, such as one the token shows only after a login.
 *
 * [pkcs11SlotId] carries the PKCS#11 slot the certificate lives in (`null` for non-PKCS#11
 * sources) so the UI can hand it back as
 * [cz.pizavo.omnisign.domain.model.parameters.SigningParameters.certificateSlotId]; signing
 * then opens the slot that holds the chosen certificate's private key, which matters when a
 * card presents several token-present slots.
 *
 * Not to be confused with [cz.pizavo.omnisign.domain.model.signature.CertificateInfo],
 * which holds certificate details extracted during validation.
 */
@Serializable
data class AvailableCertificateInfo(
    val alias: String,
    val subjectDN: String,
    val issuerDN: String,
    val validFrom: Instant,
    val validTo: Instant,
    val tokenType: String,
    val tokenName: String = "",
    val keyUsages: List<String> = emptyList(),
    val isQualified: Boolean? = null,
    val isQscd: Boolean? = null,
    val pkcs11SlotId: Long? = null,
    @Transient val otherAliases: Set<String> = emptySet(),
    @Transient val fingerprint: String? = null,
)

/**
 * Whether this certificate can sign a document, the test every list of certificates offered for
 * signing applies, as [offeredForSigning] applies it.
 *
 * A certificate can sign when its X.509 key usage extension contains `digitalSignature` or
 * `nonRepudiation`, or when the extension is absent **and** the certificate is not self-signed, its
 * subject DN differing from its issuer DN. The second rule covers sources such as the Windows MY
 * store, whose MSCAPI bridge does not expose key usage bits, and leaves out self-signed device and
 * development certificates. A certificate whose key usage allows only encryption or key agreement
 * cannot sign.
 */
fun AvailableCertificateInfo.isSigningCapable(): Boolean =
    if (keyUsages.isNotEmpty()) {
        keyUsages.any { it == "digitalSignature" || it == "nonRepudiation" }
    } else {
        subjectDN != issuerDN
    }

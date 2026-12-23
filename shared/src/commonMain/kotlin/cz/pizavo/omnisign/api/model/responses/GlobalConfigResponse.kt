package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import kotlinx.serialization.Serializable

/**
 * Sanitized API representation of [GlobalConfig].
 *
 * The settings that only describe the server's host and how it runs are left out:
 * [GlobalConfig.customPkcs11Libraries], [GlobalConfig.pkcs11ProbeTimeoutSeconds],
 * [GlobalConfig.trustedListRefreshIntervalHours] and [GlobalConfig.proxy]. [validation] names the
 * server's files without their directories and shows the URLs of trusted lists without credentials
 * (see [withServerFileNames]). The timestamp server is replaced with [TimestampServerSummary] to
 * strip credential material.
 *
 * @property defaultHashAlgorithm Default hash algorithm for signing.
 * @property defaultEncryptionAlgorithm Default encryption algorithm override, or `null` for DSS inference.
 * @property defaultSignatureLevel Default PAdES signature level.
 * @property disabledHashAlgorithms Hash algorithms that are globally disabled.
 * @property disabledEncryptionAlgorithms Encryption algorithms that are globally disabled.
 * @property timestampServer Sanitized TSA configuration, or `null` when not configured.
 * @property ocsp OCSP configuration.
 * @property crl CRL configuration.
 * @property validation Validation configuration, its files named without their directories and its
 *   URLs shown without credentials.
 */
@Serializable
data class GlobalConfigResponse(
	val defaultHashAlgorithm: HashAlgorithm,
	val defaultEncryptionAlgorithm: EncryptionAlgorithm?,
	val defaultSignatureLevel: SignatureLevel,
	val disabledHashAlgorithms: Set<HashAlgorithm>,
	val disabledEncryptionAlgorithms: Set<EncryptionAlgorithm>,
	val timestampServer: TimestampServerSummary?,
	val ocsp: OcspConfig,
	val crl: CrlConfig,
	val validation: ValidationConfig,
)

/**
 * Map a [GlobalConfig] to a [GlobalConfigResponse], sanitizing sensitive fields.
 */
fun GlobalConfig.toResponse() = GlobalConfigResponse(
	defaultHashAlgorithm = defaultHashAlgorithm,
	defaultEncryptionAlgorithm = defaultEncryptionAlgorithm,
	defaultSignatureLevel = defaultSignatureLevel,
	disabledHashAlgorithms = disabledHashAlgorithms,
	disabledEncryptionAlgorithms = disabledEncryptionAlgorithms,
	timestampServer = timestampServer?.toSummary(),
	ocsp = ocsp,
	crl = crl,
	validation = validation.withServerFileNames(),
)

/**
 * Reverse-map a [GlobalConfigResponse] back into a [GlobalConfig].
 *
 * The fields the server intentionally omits from its sanitized response —
 * `customPkcs11Libraries`, `pkcs11ProbeTimeoutSeconds`,
 * `trustedListRefreshIntervalHours`, and `proxy` — are reconstructed with their domain defaults
 * since they only describe internal server state, and the files `validation` names are the server's,
 * without their directories, as its URLs are without credentials. The resulting `GlobalConfig` is
 * suitable for read-only consumption (UI surface, [cz.pizavo.omnisign.domain.model.config.ResolvedConfig.resolve]
 * downstream of a remote fetch) but not for round-tripping back into a server save.
 */
fun GlobalConfigResponse.toConfig() = GlobalConfig(
	defaultHashAlgorithm = defaultHashAlgorithm,
	defaultEncryptionAlgorithm = defaultEncryptionAlgorithm,
	defaultSignatureLevel = defaultSignatureLevel,
	disabledHashAlgorithms = disabledHashAlgorithms,
	disabledEncryptionAlgorithms = disabledEncryptionAlgorithms,
	timestampServer = timestampServer?.toConfig(),
	ocsp = ocsp,
	crl = crl,
	validation = validation,
)

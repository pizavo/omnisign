package cz.pizavo.omnisign.domain.model.parameters

import kotlinx.serialization.Serializable

/**
 * Format of a raw DSS validation report.
 */
@Serializable
enum class RawReportFormat {
	/** ETSI EN 319 102-1 detailed report XML as produced by the DSS library. */
	XML_DETAILED,

	/** DSS simple report XML — a concise summary suitable for human-readable tooling. */
	XML_SIMPLE,

	/** DSS diagnostic data XML — full low-level cryptographic evidence. */
	XML_DIAGNOSTIC,

	/** ETSI EN 319 102-1 SVR (signature validation report) as specified in ETSI TS 119 102-2. */
	XML_ETSI,
}

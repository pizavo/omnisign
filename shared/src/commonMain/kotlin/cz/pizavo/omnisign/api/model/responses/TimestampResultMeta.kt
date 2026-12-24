package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import kotlinx.serialization.Serializable

/**
 * Metadata returned alongside a timestamped/extended PDF binary.
 *
 * Carried in the `X-OmniSign-Result` header of the `POST /api/v1/timestamp` response; the
 * extended PDF itself is the response body. Lives in `shared` so both the server (which
 * encodes it) and the web client (which decodes it) reference one definition.
 *
 * @property newLevel The PAdES level after timestamping/extension. A client compares it with the level it
 *   asked for. When [achievedLevelUnknown] holds, it is not confirmed: the requested level, or for a
 *   document whose signatures have no baseline level the one whose additions they hold.
 * @property annotatedWarnings Warnings enriched with the DSS identifiers of the affected
 *   certificates or timestamps. Each [AnnotatedWarning.summary] is a localizable text a client
 *   renders in the active locale (falling back to English), and the per-warning identifier set
 *   backs tooltips or "show affected entity" affordances. When the document is below the level asked for,
 *   or what it reached could not be read back, the first says so, and why.
 * @property revocationDataMissing Whether the extension could not embed the revocation data the requested
 *   level needs, or refresh what is older than the signature or timestamp it has to cover
 *   ([cz.pizavo.omnisign.domain.model.result.ArchivingResult.revocationDataMissing]), or the
 *   document falls short of that level for any reason
 *   ([cz.pizavo.omnisign.domain.model.result.ArchivingResult.fallsShortOf]), so a client can warn — or
 *   refuse to store the result — without parsing warning strings. Older web apps know of a shortfall by
 *   this flag alone.
 * @property revocationNotRefreshed Whether the revocation data the extension embedded still does not
 *   postdate the signature it has to cover, so the run obtained nothing the document did not already
 *   have, though the document keeps its level. Mirrors
 *   [cz.pizavo.omnisign.domain.model.result.ArchivingResult.revocationNotRefreshed] so a client can
 *   say so before it offers to save the result, as the desktop app does.
 * @property achievedLevelUnknown Whether the level the returned document reached could not be read
 *   back from it, or none of its signatures has a PAdES baseline level. Mirrors a `null`
 *   [cz.pizavo.omnisign.domain.model.result.ArchivingResult.achievedLevel], so a client can refuse to
 *   act on an unconfirmed result rather than take [newLevel] for the level reached. A header without
 *   it, as a server older than this field sends, reads as a confirmed level.
 */
@Serializable
data class TimestampResultMeta(
	val newLevel: String,
	val annotatedWarnings: List<AnnotatedWarning> = emptyList(),
	val revocationDataMissing: Boolean = false,
	val revocationNotRefreshed: Boolean = false,
	val achievedLevelUnknown: Boolean = false,
)

package cz.pizavo.omnisign.data.archive

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Manifest bundled in a configuration export archive mapping trust scopes to the certificates they
 * reference. The certificate bytes live in `trusted-certs/<fingerprint>.der` sibling entries; this
 * manifest records which scope references each one and with what trust type, so an import can
 * replay [cz.pizavo.omnisign.domain.repository.TrustStore.add] per reference.
 *
 * @property version The format version the manifest is written in. It is always written, so that a
 *   build can tell a manifest in a format it does not read, as a newer build may write one, from a
 *   manifest it does; builds that left it out wrote version 1, which a manifest without one reads as.
 *   It goes up only when the manifest's format changes, not with every release, and an import refuses
 *   a manifest of a version above [CURRENT_VERSION], which only a newer OmniSign writes.
 * @property entries Flat list of scope → certificate references.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class TrustArchiveManifest(
	@EncodeDefault val version: Int = CURRENT_VERSION,
	val entries: List<TrustArchiveEntry> = emptyList(),
) {
	companion object {
		/** The format version this build writes, and the newest an import of this build reads. */
		const val CURRENT_VERSION = 1
	}
}

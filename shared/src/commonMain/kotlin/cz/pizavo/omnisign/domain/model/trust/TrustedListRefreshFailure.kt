package cz.pizavo.omnisign.domain.model.trust

import kotlin.time.Instant

/**
 * The aggregate outcome of a trusted-list refresh in which one or more sources could not
 * be refreshed — a source's list could not be downloaded, as when the app is offline, even
 * where an older copy still supplies its trust, or the source was left without trust.
 *
 * Carried by [cz.pizavo.omnisign.domain.port.TrustedListRefreshPort.lastFailure] so the
 * desktop can surface a single, source-appropriate notification instead of one toast per
 * failed list, and returned by [cz.pizavo.omnisign.domain.port.TrustedListRefreshPort.refreshNow]
 * so the CLI can name the lists its refresh failed to load, each with the reason, which the log holds
 * as well. A reason is in English and shows an address only as
 * [cz.pizavo.omnisign.domain.model.text.shownUrl] does, without the credentials it may hold; it is left
 * out of the desktop's notification, which is short. A whole refresh session collapses
 * to one value via [of], and the EU LOTL is prioritised: whenever it is among the failures it
 * leads the message — alone, or as "and other lists" when custom lists failed too — because
 * losing the LOTL removes every EU trust anchor at once.
 *
 * @property at When the failure was recorded. A distinct instant per failure keeps a
 *   `StateFlow` observer re-firing even on a repeated, otherwise-identical failure.
 */
sealed interface TrustedListRefreshFailure {

	val at: Instant

	/** Only the shared EU LOTL failed, for [reason]; no custom list did. */
	data class EuLotl(val reason: String, override val at: Instant) : TrustedListRefreshFailure

	/**
	 * The EU LOTL failed, for [reason], together with one or more custom trusted lists, which [lists]
	 * names with their reasons.
	 */
	data class EuLotlAndOthers(
		val reason: String,
		val lists: List<UnrefreshedTrustedList>,
		override val at: Instant,
	) : TrustedListRefreshFailure

	/**
	 * Exactly one custom trusted list failed, for [reason], and the EU LOTL did not; [name] is its
	 * human-readable label.
	 */
	data class CustomList(
		val name: String,
		val reason: String,
		override val at: Instant,
	) : TrustedListRefreshFailure

	/** Two or more custom trusted lists failed, which [lists] names with their reasons, and the EU LOTL did not. */
	data class Multiple(val lists: List<UnrefreshedTrustedList>, override val at: Instant) : TrustedListRefreshFailure

	companion object {
		/**
		 * Collapse a refresh session's failures into a single [TrustedListRefreshFailure],
		 * prioritising the EU LOTL over any custom-list failures, or `null` when nothing failed.
		 * A LOTL failure alongside custom-list failures resolves to [EuLotlAndOthers].
		 *
		 * @param lotlReason Why the shared EU LOTL failed to load, or `null` when it did not.
		 * @param failedCustomLists The custom lists that failed.
		 * @param at When the session's failures were finalised.
		 */
		fun of(
			lotlReason: String?,
			failedCustomLists: List<UnrefreshedTrustedList>,
			at: Instant,
		): TrustedListRefreshFailure? = when {
			lotlReason != null && failedCustomLists.isNotEmpty() -> EuLotlAndOthers(lotlReason, failedCustomLists, at)
			lotlReason != null -> EuLotl(lotlReason, at)
			failedCustomLists.size == 1 -> failedCustomLists.single().let { CustomList(it.name, it.reason, at) }
			failedCustomLists.isNotEmpty() -> Multiple(failedCustomLists, at)
			else -> null
		}
	}
}

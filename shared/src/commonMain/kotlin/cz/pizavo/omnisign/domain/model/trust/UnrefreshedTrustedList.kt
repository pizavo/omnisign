package cz.pizavo.omnisign.domain.model.trust

/**
 * A custom trusted list that a refresh could not refresh.
 *
 * @property name The human-readable name of the list.
 * @property reason Why it could not be refreshed, in English, as [TrustedListRefreshFailure] gives it.
 */
data class UnrefreshedTrustedList(val name: String, val reason: String)

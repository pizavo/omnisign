package cz.pizavo.omnisign.domain.model.trust

/**
 * Live progress of loading the trusted lists during a refresh.
 *
 * Counts every trusted list the refresh has scheduled: the member-state lists of the EU LOTL and the
 * custom lists, but not the LOTL itself. The member-state lists are known only once the LOTL has been
 * downloaded and parsed. Until the first list is scheduled, [total] is `0` and [fraction] is `null`,
 * signalling that callers should render an indeterminate indicator. From then on, [total] holds the
 * number of lists scheduled so far and [loaded] climbs to it. A refresh of several sources adds the
 * lists of each to the same count.
 *
 * @property loaded Number of trusted lists that have finished loading this refresh.
 * @property total Number of trusted lists scheduled so far for this refresh, or `0` before the first
 *   one is (and when no refresh is in flight).
 */
data class TrustedListLoadProgress(
    val loaded: Int = 0,
    val total: Int = 0,
) {
    /**
     * Completion fraction in `0f..1f`, or `null` when [total] is `0` — the caller should render an
     * indeterminate indicator in that case, because the number of lists is not yet known.
     */
    val fraction: Float?
        get() = if (total <= 0) null else (loaded.toFloat() / total).coerceIn(0f, 1f)
}

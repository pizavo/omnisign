package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate

/**
 * UI state for the read-only trusted certificates overview panel.
 *
 * Presents two distinct sections so the user can see at a glance which certificates
 * are referenced by the active profile scope and which come from the global scope.
 * The panel is view-only. On the desktop, adding and removing happens in Settings (global scope)
 * and the profile editor (profile scope), staged with the rest of those forms; on the web, the
 * certificates are the server's and its operator manages them.
 *
 * @property profileName Name of the active profile, or `null` when no profile is active or, as
 *   [configError] tells, it is not known which one is.
 * @property profileCertificates Certificates referenced by the active profile scope, or `null` when they
 *   could not be read, as [error] tells, so that the panel does not say that there are none.
 * @property globalCertificates Certificates referenced by the global scope, or `null` when they could not
 *   be read, as [error] tells.
 * @property available Whether a [cz.pizavo.omnisign.domain.repository.TrustStore] is bound: the
 *   desktop's own, or on the web the server's, read through a read-only remote store. `false` only
 *   where neither is bound, where the panel shows an explanatory message instead of the lists.
 * @property readOnly Whether the bound store refuses changes, as the server's does on the web. The
 *   panel then says who manages the certificates instead of where to add and remove them.
 * @property loading Whether a store read is currently in progress.
 * @property error Why the store could not be read the last time, which the panel shows in the UI's
 *   language, or `null` when it was read.
 * @property configError Why the configuration, which names the active profile, could not be read the
 *   last time, or `null` when it was read. The panel shows it in the UI's language and says that the
 *   certificates of an active profile are missing.
 */
data class TrustedCertsPanelState(
    val profileName: String? = null,
    val profileCertificates: List<TrustedCertificate>? = emptyList(),
    val globalCertificates: List<TrustedCertificate>? = emptyList(),
    val available: Boolean = true,
    val readOnly: Boolean = false,
    val loading: Boolean = false,
    val error: LocalizableText? = null,
    val configError: LocalizableText? = null,
)

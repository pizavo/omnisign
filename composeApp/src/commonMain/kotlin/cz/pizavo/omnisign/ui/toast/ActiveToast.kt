package cz.pizavo.omnisign.ui.toast

/**
 * Internal envelope around a currently visible [ToastMessage].
 *
 * Published by [ToastService] as the value of its `active: StateFlow<ActiveToast?>`.  Every call to
 * [ToastService.show] creates one, and it equals only itself.  That is the contract that makes
 * superseding-toast bookkeeping correct: the auto-dismiss coroutine launched for *this* toast
 * swaps exactly this envelope for `null` — so a toast displaced by a newer one (or by an explicit
 * [ToastService.dismiss]) cannot retroactively clear the newer one when its own delay expires.
 *
 * Not a data class intentionally: two consecutive [ToastService.show] calls with the same
 * [ToastMessage] still produce different envelopes, so [kotlinx.coroutines.flow.StateFlow]
 * (which conflates equal values) re-emits and live [ToastHost]s correctly re-animate.
 *
 * @property message The user-facing payload.
 */
class ActiveToast(val message: ToastMessage)

package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cz.pizavo.omnisign.ui.model.SignOutStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * ViewModel behind the toolbar's sign-out button, which waits for the server to confirm a sign-out.
 *
 * A sign-out that only looked done while the server still held the session would let the next app
 * opened in the same browser resume that session from the refresh cookie. So [start] keeps [status]
 * at [SignOutStatus.SIGNING_OUT] until [signOut] returns. `true` means the server has ended the
 * session, and the caller has by then taken the user out of the app; `false`, like a failure of
 * [signOut] itself, means it has not and the user is still signed in, which [status] reports as
 * [SignOutStatus.FAILED] until the user tries again or [dismiss]es it.
 *
 * @param signOut Signs the user out, returning whether the server confirmed it.
 * @param dispatcher Dispatcher [signOut] runs on.
 */
class SignOutViewModel(
	private val signOut: suspend () -> Boolean,
	private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

	private val _status = MutableStateFlow(SignOutStatus.IDLE)

	/** Where the sign-out stands. */
	val status: StateFlow<SignOutStatus> = _status.asStateFlow()

	/**
	 * Start a sign-out, or start it again after one failed; does nothing while one is under way.
	 */
	fun start() {
		if (_status.value == SignOutStatus.SIGNING_OUT) return
		_status.value = SignOutStatus.SIGNING_OUT
		viewModelScope.launch(dispatcher) {
			val confirmed = try {
				signOut()
			} catch (e: CancellationException) {
				throw e
			} catch (_: Throwable) {
				false
			}
			_status.value = if (confirmed) SignOutStatus.IDLE else SignOutStatus.FAILED
		}
	}

	/**
	 * Close the report of a failed sign-out, leaving the user signed in; does nothing otherwise.
	 */
	fun dismiss() {
		if (_status.value == SignOutStatus.FAILED) _status.value = SignOutStatus.IDLE
	}
}

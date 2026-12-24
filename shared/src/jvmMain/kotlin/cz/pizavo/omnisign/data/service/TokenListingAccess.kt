package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * How a listing gets at the certificates of a token ([TokenListingLimit]).
 *
 * Searches may share a listing only when its access is equal, PIN included, as a listing with one PIN says nothing of
 * another. A PIN that is stored and one that was typed are not handled the same way even when they are equal: the
 * first is remembered when the token refuses it, and the second leaves the token unlocked.
 */
sealed interface TokenListingAccess {

	/** The listing needs no PIN, as that of a certificate store of the operating system. */
	data object NoPin : TokenListingAccess

	/**
	 * The listing logs in with the PIN stored for the token.
	 *
	 * @property pin The stored PIN.
	 */
	data class StoredPin(val pin: Sensitive<String>) : TokenListingAccess

	/**
	 * The listing logs in with the PIN the user has entered for it.
	 *
	 * @property pin The entered PIN.
	 */
	data class TypedPin(val pin: Sensitive<String>) : TokenListingAccess
}

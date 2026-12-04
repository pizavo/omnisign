package cz.pizavo.omnisign.ui.model

/**
 * Where a sign-out from the web app stands.
 */
enum class SignOutStatus {
	/** No sign-out is under way, and none has failed since the last failure was dismissed. */
	IDLE,

	/** The server has been asked to end the session and has not confirmed it yet. */
	SIGNING_OUT,

	/** The server did not confirm the sign-out, so the user is still signed in. */
	FAILED,
}

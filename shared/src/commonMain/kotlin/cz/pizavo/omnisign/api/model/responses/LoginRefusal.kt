package cz.pizavo.omnisign.api.model.responses

/**
 * Why the server refused a sign-in through an identity provider.
 *
 * The server names the entry in two places, so the names are part of its contract with the clients: in
 * [ApiError.error] when it answers the callback with JSON, and in the query parameter [PARAMETER] of the page it
 * returns the browser to when a browser app started the sign-in. No text of the identity provider goes along with it.
 */
enum class LoginRefusal {
	/** The user cancelled the sign-in at the identity provider, or the provider refused it. */
	ACCESS_DENIED,

	/** The identity provider reported another error, or did not redeem the code it had sent. */
	OAUTH_FAILED,

	/**
	 * The server could not reach the identity provider, because the proxy of its network did not let a request pass.
	 * The provider had no part in it.
	 */
	PROXY_FAILED,

	/** The identity provider returned no id_token, which the server needs to identify the user. */
	ID_TOKEN_MISSING,

	/** The identity provider's id_token failed verification. */
	ID_TOKEN_INVALID,

	/** The id_token and the identity provider's UserInfo endpoint name different users. */
	ID_TOKEN_SUB_MISMATCH,

	/** The server could not read who signed in from the identity provider. */
	USERINFO_FAILED,

	/** The server does not accept accounts from the domain of the user's address. */
	DOMAIN_NOT_ALLOWED,

	/** The identity provider does not vouch for the user's address, which the server requires. */
	EMAIL_NOT_VERIFIED,

	/** The user's account does not have the claims the server requires. */
	CLAIMS_NOT_SATISFIED;

	companion object {
		/** Query parameter in which a refused sign-in returns to the browser app that started it. */
		const val PARAMETER: String = "error"

		/**
		 * The refusal a server reports as [code].
		 *
		 * @param code The value of [PARAMETER], which anyone can put into a link.
		 * @return The refusal, or `null` for a code this version does not know, such as one a newer server sends.
		 */
		fun ofCode(code: String?): LoginRefusal? = entries.find { it.name == code }
	}
}

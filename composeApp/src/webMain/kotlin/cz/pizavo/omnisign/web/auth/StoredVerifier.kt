package cz.pizavo.omnisign.web.auth

/**
 * What the tab's storage holds of the sign-in the browser returns from, as [takeStoredVerifier] reads it.
 */
sealed interface StoredVerifier {

    /**
     * The verifier the sign-in was started with, which redeems its hand-off code.
     *
     * @property value The PKCE verifier.
     */
    data class Kept(val value: String) : StoredVerifier

    /** There is none, as when the sign-in was started in another tab. */
    data object Missing : StoredVerifier

    /** The browser does not let the app read its storage, as when it is set to block the data of sites. */
    data object Blocked : StoredVerifier
}

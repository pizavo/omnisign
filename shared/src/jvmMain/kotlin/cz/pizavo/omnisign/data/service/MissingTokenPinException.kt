package cz.pizavo.omnisign.data.service

/**
 * Thrown to a PKCS#11 login that asks for a PIN when none is known, in place of an empty PIN, which the
 * token would count as a wrong one.
 *
 * SunPKCS11 asks for the PIN only when the token is not logged in yet and its reader has no PIN pad of
 * its own (`CKF_PROTECTED_AUTHENTICATION_PATH`), and it does so before `C_Login`, so this exception ends
 * the login before anything is sent to the token. It reaches whoever reads the token's keys as the cause
 * of other exceptions, as SunPKCS11, the JDK's key store and DSS each wrap it; [missingTokenPin] finds it.
 */
class MissingTokenPinException :
	RuntimeException("The token has no PIN pad of its own, so it needs its PIN from OmniSign, and none was given")

/**
 * The [MissingTokenPinException] that this exception is, or that one of its causes is, or null when the
 * token failed for another reason than that no PIN was known for it.
 */
internal fun Throwable.missingTokenPin(): MissingTokenPinException? =
	generateSequence(this) { it.cause }.filterIsInstance<MissingTokenPinException>().firstOrNull()

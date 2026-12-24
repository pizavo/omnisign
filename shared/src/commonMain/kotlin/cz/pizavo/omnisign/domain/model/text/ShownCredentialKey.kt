package cz.pizavo.omnisign.domain.model.text

/** The scheme that starts the URL in a credential key. */
private val URL_IN_KEY = Regex("""[A-Za-z][A-Za-z0-9+.-]*://""")

/**
 * The credential key [key], the name a credential store keeps a password under, as a log line or a message
 * shows it: the URL in it as [shownUrl] shows it, and the rest as it is. The key of a timestamp server's
 * password is its username and its URL, `alice@https://user:secret@tsa.example.org/tsr?key=1`, which is
 * shown as `alice@https://...@tsa.example.org/tsr?...`.
 *
 * A key without the scheme of a URL, such as the `alice@proxy.example.org:3128` of a proxy or the identity
 * of a token, is shown as it is too, unless what follows its last `@` has a query, which is left out as
 * that of a URL is, or what stands before it holds a `:`, as the user information of an address written
 * without its scheme does: then only `...` is shown.
 */
fun shownCredentialKey(key: String): String {
	val url = URL_IN_KEY.find(key)?.range?.first
	if (url != null) return key.take(url) + shownUrl(key.substring(url))
	val address = key.lastIndexOf('@') + 1
	return when {
		address == 0 -> key
		':' in key.take(address) -> LEFT_OUT_OF_URL
		else -> key.take(address) + shownUrl(key.substring(address))
	}
}

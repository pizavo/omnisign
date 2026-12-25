package cz.pizavo.omnisign.domain.model.config

/** A URL: its scheme, the user, host and port it names, and the rest without a fragment, which no request carries. */
private val URL = Regex("""([A-Za-z][A-Za-z0-9+.-]+):(?://([^/?#]*))?([^#]*)(?:#.*)?""")

/** The port a URL of each scheme leads to when it names none. */
private val DEFAULT_PORTS = mapOf("https" to ":443", "http" to ":80", "ftp" to ":21", "ldap" to ":389")

/** The path of a `file:` URL that starts with a drive, which only Windows has. */
private val PATH_ON_DRIVE = Regex("/[A-Za-z]:/.*")

/**
 * Those of these trusted lists that are loaded from the same address as [list] and used beside it. The one with the
 * name of [list] is not among them, since that is [list] itself or what it replaces.
 *
 * Such lists supply the same certificates, so removing one of them alone changes nothing. They may still both be
 * wanted, as while the signing certificate of a trusted list changes.
 *
 * The addresses are compared as they are loaded: the case of the scheme and the host, the port a scheme stands for
 * and a fragment make no difference, nor does the case of the path to a file on a Windows drive.
 *
 * @param replacing When these are the global lists, those of the profile that takes them over: one of theirs stands
 *   in for the global list of the same name, which is not used then.
 */
fun List<CustomTrustedListConfig>.sharingAddressOf(
	list: CustomTrustedListConfig,
	replacing: List<CustomTrustedListConfig> = emptyList(),
): List<CustomTrustedListConfig> {
	val address = addressOf(list.source)
	val replaced = replacing.map { it.name } + list.name
	return filter { it.name !in replaced && addressOf(it.source) == address }
}

/** The address [source] leads to, the same for each way to write it. What is no URL stands for itself. */
private fun addressOf(source: String): String {
	val (written, authority, rest) = URL.matchEntire(source)?.destructured ?: return source
	val scheme = written.lowercase()
	val user = authority.substringBeforeLast('@', missingDelimiterValue = "")
	val host = authority.substringAfterLast('@').lowercase().removeSuffix(DEFAULT_PORTS[scheme].orEmpty())
	val path = if (rest.startsWith('/')) rest else "/$rest"
	return "$scheme://$user@$host" + if (scheme == "file" && PATH_ON_DRIVE.matches(path)) path.lowercase() else path
}

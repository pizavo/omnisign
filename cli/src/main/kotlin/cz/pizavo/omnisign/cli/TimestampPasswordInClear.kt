package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.text.shownUrl

/**
 * The warning the CLI prints when the timestamp server at [url], which [username] logs in to,
 * receives its password in clear text, as [TimestampServerConfig.sendsPasswordInClear] decides,
 * or `null` when it does not. Nothing is refused: the warning only says what travels unencrypted
 * and what to do about it. It shows the URL without the credentials it may hold ([shownUrl]), as the
 * output of a command that runs unattended is often kept.
 *
 * @param url The server's URL, or `null` for none.
 * @param username The username, or `null` for none.
 * @param setIn The configurations that set the server, such as `profile 'archive'`, which tell the user
 *   which of several to change, or empty when the command has only one.
 */
fun timestampPasswordInClearWarning(url: String?, username: String?, setIn: List<String> = emptyList()): String? =
	if (url != null && TimestampServerConfig.sendsPasswordInClear(url, username)) {
		val origin = if (setIn.isEmpty()) "" else " (set in ${setIn.joinToString()})"
		"⚠️ The timestamp server ${shownUrl(url.trim())}$origin is reached over plain http, so the password of " +
			"'$username' goes over the network in clear text with every request. Use an https URL " +
			"if the server offers one."
	} else {
		null
	}

/**
 * Print [timestampPasswordInClearWarning] for [url] and [username] to stderr, when there is one.
 *
 * @param url The server's URL, or `null` for none.
 * @param username The username, or `null` for none.
 */
fun CliktCommand.warnIfTimestampPasswordInClear(url: String?, username: String?) {
	timestampPasswordInClearWarning(url, username)?.let { echo(it, err = true) }
}

/**
 * Print [timestampPasswordInClearWarning] to stderr for each timestamp server of an imported configuration that
 * has one, naming the configurations that set it. Two that set the same URL and username share one warning.
 *
 * @param global The global timestamp server, or `null` when it is unset or not imported.
 * @param profiles The timestamp server of each imported profile, by the profile's name, `null` for one left unset.
 */
fun CliktCommand.warnIfTimestampPasswordInClear(
	global: TimestampServerConfig?,
	profiles: Map<String, TimestampServerConfig?>,
) {
	val servers = listOf("the global configuration" to global) +
			profiles.map { (name, server) -> "profile '${shownInReport(name)}'" to server }
	servers.groupBy({ (_, server) -> server?.url to server?.username }, { (setIn, _) -> setIn })
		.mapNotNull { (login, setIn) -> timestampPasswordInClearWarning(login.first, login.second, setIn) }
		.forEach { echo(it, err = true) }
}

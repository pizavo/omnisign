package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig

/**
 * The warning the CLI prints when the timestamp server at [url], which [username] logs in to,
 * receives its password in clear text, as [TimestampServerConfig.sendsPasswordInClear] decides,
 * or `null` when it does not. Nothing is refused: the warning only says what travels unencrypted
 * and what to do about it.
 *
 * @param url The server's URL, or `null` for none.
 * @param username The username, or `null` for none.
 */
fun timestampPasswordInClearWarning(url: String?, username: String?): String? =
	if (TimestampServerConfig.sendsPasswordInClear(url, username)) {
		"⚠️ The timestamp server ${url?.trim()} is reached over plain http, so the password of " +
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
 * Print [timestampPasswordInClearWarning] to stderr for each of [servers] that has one, a warning
 * that two of them share printed once.
 *
 * @param servers The timestamp servers a command set or uses, `null` for one left unset.
 */
fun CliktCommand.warnIfTimestampPasswordInClear(servers: List<TimestampServerConfig?>) {
	servers.mapNotNull { timestampPasswordInClearWarning(it?.url, it?.username) }
		.distinct()
		.forEach { echo(it, err = true) }
}

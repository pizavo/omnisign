package cz.pizavo.omnisign.cli

import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.data.secret.SecretSource
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore

/**
 * Store the [password] that [username] uses at the timestamp server at [url] in [credentialStore], under
 * [TimestampServerConfig.CREDENTIAL_SERVICE], before the command saves a configuration that refers to it.
 *
 * The password is keyed by the server's URL and the username together
 * ([TimestampServerConfig.credentialKeyFor]), so storing it never replaces the password another server
 * that shares the username uses.
 *
 * The saved configuration names the stored password by a `credentialKey` only. Saved after the store
 * failed, that key would point at no password, or at one stored there before, so the command stops
 * here instead, having saved nothing — not even the other settings it was given. It stops the same
 * way when no URL is set yet ([requireTimestampServerUrl]).
 *
 * @param credentialStore The store to save the password to.
 * @param url The URL of the timestamp server the password belongs to.
 * @param username The timestamp server username the password belongs to.
 * @param password The password to store.
 * @return The `credentialKey` the password is stored under.
 * @throws ProgramResult with status 1, after printing why and what to do instead, when [url] is
 *   blank or the store does not keep the password.
 */
fun CliktCommand.storeTimestampPassword(
	credentialStore: CredentialStore,
	url: String,
	username: String,
	password: Sensitive<String>,
): String {
	requireTimestampServerUrl(url)
	val key = TimestampServerConfig.credentialKeyFor(url, username)
	credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, password).getOrElse { error ->
		echo("❌ ${error.message}, so nothing was saved.", err = true)
		error.details?.let { echo("Details: ${shownLines(it)}", err = true) }
		error.cause?.message?.takeIf { it != error.details }?.let { echo("Cause: ${shownLines(it)}", err = true) }
		echo("If the keyring is locked, unlock it and run the command again.", err = true)
		echo(
			"Otherwise, save the other settings without --timestamp-password, and pass the password on each " +
					"run instead: --timestamp-password, ${OperationConfigOptions.TIMESTAMP_PASSWORD_ENVVAR}, or a " +
					"file named by ${OperationConfigOptions.TIMESTAMP_PASSWORD_ENVVAR}${SecretSource.FILE_SUFFIX}, " +
					"on sign, timestamp and validate.",
			err = true
		)
		throw ProgramResult(1)
	}
	return key
}

/**
 * The timestamp server to save: [server], naming the password [newPassword] once that is stored in
 * [credentialStore] ([storeTimestampPassword]), or [server] as it is when there is no new password, or when
 * the server has no username, which a command refuses together with a password before
 * ([requireTimestampUsername]).
 *
 * A command calls it last, after every check that can refuse the settings it was given and once it has asked
 * for every password it stores, so that neither settings that are refused nor a prompt that the user
 * interrupts leave a password in the store. The save follows it: a password the store does not keep stops the
 * command with nothing saved.
 *
 * @param server The timestamp server with every other option applied, or `null` for none.
 * @param newPassword The password given for the server, as [resolvePasswordOption] read it, or `null` for none.
 * @param credentialStore The store to save the password to.
 * @throws ProgramResult with status 1, after printing why, when the store does not keep the password.
 */
fun CliktCommand.withNewTimestampPassword(
	server: TimestampServerConfig?,
	newPassword: Sensitive<String>?,
	credentialStore: CredentialStore,
): TimestampServerConfig? {
	val username = server?.username ?: return server
	if (newPassword == null) return server
	return server.copy(credentialKey = storeTimestampPassword(credentialStore, server.url, username, newPassword))
}

/**
 * This timestamp server, naming the password stored under [newKey] when that is the key of its URL and username
 * ([TimestampServerConfig.credentialKeyFor]), or as it is for any other key and for `null`.
 *
 * A command stores a new password before it changes the configuration, so another program may have pointed the
 * configuration at another server by the time it does. The password is not that server's, which then keeps the key
 * it has.
 */
fun TimestampServerConfig.namingNewPassword(newKey: String?): TimestampServerConfig =
	if (newKey != null && username?.let { TimestampServerConfig.credentialKeyFor(url, it) } == newKey) {
		copy(credentialKey = newKey)
	} else {
		this
	}

/**
 * Stop the command, having saved nothing, when timestamp server settings would be stored while no timestamp
 * server URL is set. Saved without one, they would make a timestamp server that every timestamp fails
 * against, and a profile's timestamp server replaces the global one with all its settings. A password is
 * stored for its server, moreover ([TimestampServerConfig.credentialKeyFor]), so its key would name none,
 * and setting the URL later would leave the password behind.
 *
 * [storeTimestampPassword] calls it before it stores a password, and a command calls it before it builds the
 * settings it was given, a password given as `-` among them, so that nobody types a password the command then
 * refuses.
 *
 * @param url The URL of the timestamp server the settings would be stored for, given or already stored.
 * @param note A further line on what to do instead, printed after the reason, or `null` for none.
 * @throws ProgramResult with status 1, after printing why and what to do instead, when [url] is blank.
 */
fun CliktCommand.requireTimestampServerUrl(url: String, note: String? = null) {
	if (url.isNotBlank()) return
	echo(
		"❌ Timestamp server settings are stored for their server, and no timestamp server URL is set, so " +
				"nothing was saved. Give the URL with --timestamp-url, in the same command or an earlier one.",
		err = true
	)
	note?.let { echo(it, err = true) }
	throw ProgramResult(1)
}

/**
 * The [requireTimestampServerUrl] note of the profile commands: a profile with timestamp server settings of
 * its own uses them instead of the global timestamp server, all of them, so even a profile that only needs
 * another username or timeout names the server's URL too.
 */
const val PROFILE_TIMESTAMP_SERVER_NOTE: String =
	"A profile with timestamp server settings of its own uses them instead of the global timestamp server, so " +
			"give its URL too, even if it is the global one's, or leave them out to use the global server."

/**
 * Stop the command, having saved nothing, when a timestamp server password would be stored while no timestamp
 * server username is set. The password is stored for its username and server together
 * ([TimestampServerConfig.credentialKeyFor]), so without a username it would be dropped, and the command would
 * report the settings saved while the timestamp server went on refusing the requests it is sent.
 *
 * A command calls it before it asks for a password given as `-`, so that nobody types a password the command then
 * refuses.
 *
 * @param username The username the password would be stored for, given or already stored, or `null` for none.
 * @param note A further line on what to do instead, printed after the reason, or `null` for none.
 * @throws ProgramResult with status 1, after printing why and what to do instead, when [username] is `null` or
 *   blank.
 */
fun CliktCommand.requireTimestampUsername(username: String?, note: String? = null) {
	if (!username.isNullOrBlank()) return
	echo(
		"❌ A timestamp server password is stored for its username, and no timestamp server username is set, so " +
				"nothing was saved. Give the username with --timestamp-username, in the same command or an " +
				"earlier one.",
		err = true
	)
	note?.let { echo(it, err = true) }
	throw ProgramResult(1)
}

/**
 * The [requireTimestampUsername] note of the profile commands: a profile with timestamp server settings of its
 * own takes none of the global timestamp server's, so its password needs the profile's own username.
 */
const val PROFILE_TIMESTAMP_USERNAME_NOTE: String =
	"A profile with timestamp server settings of its own takes none of the global timestamp server's, its " +
			"username included, so give the username with the profile's settings."

/**
 * Warn, after a save, that the timestamp server password [before] named is no longer used, because the saved
 * configuration, [after], points at another server: a password stored for one server is never sent to another
 * ([TimestampServerConfig.credentialKeyKeptFor]), so the user gives the new server's with `--timestamp-password`.
 * A password that an earlier version stored while no URL was set is left behind the same way once one is set, and
 * one that belonged to another server than [before]'s already ([TimestampServerConfig.ownCredentialKey]), as an
 * imported configuration may name it, is left behind by any save that sets the timestamp server. The warning shows
 * both URLs without the credentials they may hold ([shownUrl]).
 *
 * @param before The timestamp server configuration as it was before the save.
 * @param after The timestamp server configuration the save wrote.
 */
fun CliktCommand.warnIfTimestampPasswordLeftBehind(before: TimestampServerConfig?, after: TimestampServerConfig?) {
	if (before?.credentialKey == null || after == null || after.credentialKey != null) return
	val server = shownUrl(after.url)
	val leftBehind = when {
		before.ownCredentialKey() == null ->
			"the configuration named belonged to another server, so it no longer names it and none is sent to $server"
		TimestampServerConfig.sameServer(after.url, before.url) -> return
		before.url.isBlank() -> "stored while no server URL was set is not sent to $server"
		else -> "stored for ${shownUrl(before.url)} is not sent to $server, which is another server"
	}
	echo(
		"⚠️ The timestamp server password $leftBehind. To use one there, run the command again with " +
				"--timestamp-password.",
		err = true
	)
}

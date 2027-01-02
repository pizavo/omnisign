package cz.pizavo.omnisign.cli

import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.platform.PasswordCallback

/**
 * The options of `config set` that set the HTTP proxy every online request goes through, the
 * timestamp server's, the OCSP and CRL requests, the trusted lists' and the issuers'
 * ([cz.pizavo.omnisign.domain.model.config.GlobalConfig.proxy]). Set, it takes the place of the proxy
 * the JVM's proxy properties name.
 *
 * Only the options given change the stored proxy, as with the other settings of `config set`. The
 * password is stored in the OS keychain under [HttpProxyConfig.CREDENTIAL_SERVICE], keyed by the
 * username, host and port ([HttpProxyConfig.credentialKeyFor]), and never in the configuration
 * file. A command checks the options with [check] before it stores anything, reads the password with
 * [newPassword], and stores it with [updated], which builds the proxy to save. As another program may have
 * changed the stored proxy by the time the command saves, it applies the options to that one then
 * ([appliedTo]).
 */
class ProxyOptions : OptionGroup(
	name = "Proxy",
	help = "The HTTP proxy that timestamp, OCSP, CRL, trusted list and issuer requests go through"
) {
	/** The proxy's host name or IP address. */
	val host by option(
		"--proxy-host",
		help = "Host name or IP address of the HTTP proxy, without a scheme or a port"
	)

	/** The proxy's port. */
	val port by option(
		"--proxy-port",
		help = "Port of the HTTP proxy (${HttpProxyConfig.MIN_PORT}–${HttpProxyConfig.MAX_PORT})"
	).int()

	/** The username the proxy asks for; a blank one removes the stored username and password. */
	val username by option(
		"--proxy-username",
		help = "Username the proxy asks for; an empty one removes the username and the password"
	)

	/** The password the proxy asks for, or `-` to prompt for it with hidden input. */
	val password by option(
		"--proxy-password",
		help = "Password the proxy asks for (stored in OS keychain; use '-' to prompt with hidden input)"
	).asSensitive()

	/** The hosts reached directly, which replace the stored list. */
	val bypass by option(
		"--proxy-bypass",
		help = "Host reached directly rather than through the proxy: a host name, *.domain for every name " +
				"in a domain, or * for every host. Repeatable; replaces the stored list"
	).multiple()

	/** Whether to remove every host the proxy is bypassed for. */
	val clearBypass by option(
		"--clear-proxy-bypass",
		help = "Remove every host the proxy is bypassed for"
	).flag(default = false)

	/** Whether to remove the proxy. */
	val clear by option(
		"--clear-proxy",
		help = "Remove the proxy, so that online requests go through the one the JVM's proxy properties name"
	).flag(default = false)

	/** Whether any option of the group was given. */
	val given: Boolean
		get() = host != null || port != null || username != null || password != null || bypass.isNotEmpty() ||
				clearBypass || clear

	/**
	 * Each clear flag given, paired with the options given that set what it removes, for the command to
	 * refuse together with its own clashes.
	 */
	fun clashes(): List<Pair<String?, List<String>>> = listOf(
		"--clear-proxy".takeIf { clear } to listOfNotNull(
			"--proxy-host".takeIf { host != null },
			"--proxy-port".takeIf { port != null },
			"--proxy-username".takeIf { username != null },
			"--proxy-password".takeIf { password != null },
			"--proxy-bypass".takeIf { bypass.isNotEmpty() },
		),
		"--clear-proxy-bypass".takeIf { clearBypass } to
				listOfNotNull("--proxy-bypass".takeIf { bypass.isNotEmpty() }),
	)

	/**
	 * Stop [command] with status 1, before anything is stored or saved, when the options cannot make a
	 * proxy out of [existing], the stored one: the host or the port is missing or not valid, a bypass
	 * entry is not a host name, `*.` and a domain, or `*`, a password comes without a username, or a
	 * password would be stored while [credentialStore] keeps nothing past this process.
	 */
	fun check(command: CliktCommand, existing: HttpProxyConfig?, credentialStore: CredentialStore) {
		checkProxy(command, existing)
		if (!clear && password != null && !credentialStore.isPersistent) {
			refuse(
				command,
				"Cannot store the proxy password: no keyring is available, so it would be lost when this " +
						"command exits. On Linux, the keyring is a Secret Service provider such as GNOME Keyring, " +
						"KWallet or KeePassXC"
			)
		}
	}

	/**
	 * Stop [command] with status 1 when the options cannot make a proxy out of [existing], as [check]
	 * describes, the credential store aside.
	 */
	private fun checkProxy(command: CliktCommand, existing: HttpProxyConfig?) {
		if (clear || !given) return
		val effectiveHost = host?.trim() ?: existing?.host
		when {
			effectiveHost.isNullOrEmpty() -> refuse(
				command,
				"No proxy host is set. Give it with --proxy-host, in the same command or an earlier one"
			)
			!HttpProxyConfig.isValidHost(effectiveHost) -> refuse(
				command,
				"'$effectiveHost' is not a host name or an IP address. Give the proxy's host alone, without a " +
						"scheme or a port, and the port with --proxy-port"
			)
		}
		val effectivePort = port ?: existing?.port ?: refuse(
			command,
			"No proxy port is set. Give it with --proxy-port, in the same command or an earlier one"
		)
		if (!HttpProxyConfig.isValidPort(effectivePort)) {
			refuse(
				command,
				"The proxy port $effectivePort is not between ${HttpProxyConfig.MIN_PORT} and " +
						"${HttpProxyConfig.MAX_PORT}"
			)
		}
		bypass.firstOrNull { !HttpProxyConfig.isValidBypassEntry(it.trim()) }?.let { entry ->
			refuse(command, "'$entry' is not a host name, *. and a domain, or *, so it cannot bypass the proxy")
		}
		if (password != null && effectiveUsername(existing) == null) {
			refuse(
				command,
				"A proxy password is stored for its username, and no proxy username is set. Give the username " +
						"with --proxy-username, in the same command or an earlier one"
			)
		}
	}

	/**
	 * The new password of the proxy: the one given, or the one typed at a prompt of [passwordCallback]
	 * for `-`, and `null` when none was given or typed.
	 *
	 * A command calls it once [check] has passed, and before it stores any password, so that a prompt
	 * that the user interrupts leaves none in the store.
	 */
	fun newPassword(passwordCallback: PasswordCallback): Sensitive<String>? =
		resolvePasswordOption(password, passwordCallback, PASSWORD_PROMPT, PASSWORD_TITLE)

	/**
	 * The proxy to save: `null` for [clear], [existing] when no option of the group was given, and
	 * otherwise [existing] with the options given applied. The password [newPassword] is stored in
	 * [credentialStore] first; [command] stops with status 1, having saved no setting, when the store
	 * does not keep it. Without a new password, the stored one is kept while the proxy stays at the same
	 * host and port with the same username ([HttpProxyConfig.credentialKeyKeptFor]).
	 *
	 * [check] must have passed first. [alreadyStored] names the password that the command has stored
	 * before this one, or is `null` for none, so that a command that stops here says what it left in the
	 * store.
	 */
	fun updated(
		command: CliktCommand,
		existing: HttpProxyConfig?,
		newPassword: Sensitive<String>?,
		credentialStore: CredentialStore,
		alreadyStored: String?,
	): HttpProxyConfig? {
		val patched = patched(existing)
		val user = patched?.username
		if (!given || newPassword == null || user == null) return patched
		return patched.copy(
			credentialKey = storePassword(
				command, credentialStore, patched.host, patched.port, user, newPassword, alreadyStored
			)
		)
	}

	/**
	 * The proxy to save over [existing], the one that is stored at the moment of the save, as [updated]
	 * builds it over the one read before. [command] stops with status 1, having saved no setting, when the
	 * options no longer make a proxy out of it, as when another program has just removed it.
	 *
	 * @param newKey The key [updated] has stored a new password under, or `null` for none. The proxy names
	 *   it only when it is the key of its own host, port and username.
	 */
	fun appliedTo(command: CliktCommand, existing: HttpProxyConfig?, newKey: String?): HttpProxyConfig? {
		checkProxy(command, existing)
		val patched = patched(existing) ?: return null
		val ownKey = patched.username?.let { HttpProxyConfig.credentialKeyFor(patched.host, patched.port, it) }
		return if (given && newKey != null && newKey == ownKey) patched.copy(credentialKey = newKey) else patched
	}

	/**
	 * [existing] with the options given applied, the new password aside: `null` for [clear], and [existing]
	 * when no option of the group was given.
	 */
	private fun patched(existing: HttpProxyConfig?): HttpProxyConfig? {
		if (clear) return null
		if (!given) return existing
		val effectiveHost = host?.trim() ?: existing?.host.orEmpty()
		val effectivePort = port ?: existing?.port ?: HttpProxyConfig.MIN_PORT
		val effectiveUsername = effectiveUsername(existing)
		return HttpProxyConfig(
			host = effectiveHost,
			port = effectivePort,
			username = effectiveUsername,
			credentialKey = effectiveUsername?.let {
				existing?.credentialKeyKeptFor(effectiveHost, effectivePort, it)
			},
			bypassHosts = when {
				clearBypass -> emptyList()
				bypass.isNotEmpty() -> bypass.map { it.trim() }
				else -> existing?.bypassHosts.orEmpty()
			},
		)
	}

	/**
	 * Warn on [command]'s stderr, after a save, that no password is sent to the saved proxy, [after],
	 * although the configuration named a stored one for [before]: the proxy is at another host or port
	 * now, or has another username, or the password named belonged to neither before
	 * ([HttpProxyConfig.ownCredentialKey]), and the command was given no new password. A file may have
	 * given the hosts and usernames, so the warning shows them as [shownInReport] writes them.
	 */
	fun warnIfPasswordLeftBehind(command: CliktCommand, before: HttpProxyConfig?, after: HttpProxyConfig?) {
		val newUsername = after?.username
		if (before?.credentialKey == null || newUsername == null || after.credentialKey != null) return
		val now = "$newUsername at ${after.hostAndPort()}"
		val notSent = if (before.ownCredentialKey() == null) {
			"The proxy password the configuration named belongs to another proxy or username, so it is not sent for $now"
		} else {
			"The proxy password stored for ${before.username} at ${before.hostAndPort()} is not sent for $now"
		}
		val shown = shownInReport(notSent)
		command.echo("⚠️ $shown. To use one there, run the command again with --proxy-password.", err = true)
	}

	/** The username the saved proxy gets: the one given, or [existing]'s, and `null` for a blank one. */
	private fun effectiveUsername(existing: HttpProxyConfig?): String? =
		(username ?: existing?.username)?.trim()?.takeIf { it.isNotEmpty() }

	/**
	 * Store [password] for [user] at the proxy at [proxyHost] and [proxyPort] in [credentialStore], and
	 * return the key it is stored under. When the store does not keep it, [command] stops with status 1,
	 * having saved no setting, so that the configuration never names a password that is not there, and
	 * says that [alreadyStored] was stored before, unless that is `null`.
	 */
	private fun storePassword(
		command: CliktCommand,
		credentialStore: CredentialStore,
		proxyHost: String,
		proxyPort: Int,
		user: String,
		password: Sensitive<String>,
		alreadyStored: String?,
	): String {
		val key = HttpProxyConfig.credentialKeyFor(proxyHost, proxyPort, user)
		credentialStore.setPassword(HttpProxyConfig.CREDENTIAL_SERVICE, key, password).getOrElse { error ->
			val outcome = alreadyStored?.let { "no setting was saved. Only $it was stored in the keyring" }
			command.echo("❌ ${error.message}, so ${outcome ?: "nothing was saved"}.", err = true)
			error.details?.let { command.echo("Details: ${shownLines(it)}", err = true) }
			error.cause?.message?.takeIf { it != error.details }?.let { command.echo("Cause: ${shownLines(it)}", err = true) }
			command.echo("If the keyring is locked, unlock it and run the command again.", err = true)
			throw ProgramResult(1)
		}
		return key
	}

	/** Print [reason] on [command]'s stderr and end it with status 1, having saved nothing. */
	private fun refuse(command: CliktCommand, reason: String): Nothing {
		command.echo("❌ $reason, so nothing was saved.", err = true)
		throw ProgramResult(1)
	}

	private companion object {
		/** The prompt of a `--proxy-password -`. */
		const val PASSWORD_PROMPT = "Proxy password"

		/** The title of the prompt of a `--proxy-password -`. */
		const val PASSWORD_TITLE = "Proxy Password"
	}
}

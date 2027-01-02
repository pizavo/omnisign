package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.shownCredentialKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Startup migration of timestamp server passwords stored under the username alone.
 *
 * Earlier versions stored a timestamp server password in the credential store under
 * [TimestampServerConfig.CREDENTIAL_SERVICE] with the bare username as its account, and named that account as the
 * configuration's credential key. Two configurations whose servers shared a username therefore shared one password:
 * saving the one replaced the other's, which was then sent to the wrong server. A password is now stored under
 * [TimestampServerConfig.credentialKeyFor], the server's URL and the username together.
 *
 * A key that configurations on different servers ([TimestampServerConfig.sameServer]) name is the key of a password
 * that belongs to one of them at most. When the key names its server, the configurations on that server keep it and
 * the others no longer name it. When it names none, as one of an earlier version
 * ([TimestampServerConfig.isUsernameAlone]), nothing tells whose it is, so none of them names it any more. A warning
 * lists the configurations that lost their key, as each needs its password entered again. The entry stays in the
 * credential store. This needs no credential store, so it is done even while the store keeps passwords in memory
 * only, and [unshare] does it alone.
 *
 * Every other password that a configuration, the global one or a profile's, names by its own username, the key
 * earlier versions gave it, moves to the key of its server and username, and the configuration is pointed at it.
 * Another configuration that names the same key, as one whose username changed after its password was stored, moves
 * with it, to the key of its own username; one with no username keeps the old key, whose entry then stays. So does one
 * whose new key would not be its server's own ([TimestampServerConfig.ownCredentialKey]), as a username or a URL that
 * holds the URL of another server can make it: the credential store might take that key for one of the other server's,
 * which would then get the password. A key that no configuration on its server has as its username, as one written by
 * hand, is left as it is, as nothing tells which user its password was stored for. So is one that names a server, even
 * when it is the username too: its password was stored for that server, and must not move to the key of another.
 *
 * The credential store, which may wait for a keyring to be unlocked, is opened only when there is such a password to
 * move, and nothing is moved while it keeps passwords in memory only, as it then holds none from earlier runs. A
 * password the store cannot read, or will not take under its new key, stays where it is, still named, and the next
 * start tries again. The keys are then renamed in one change of the configuration
 * ([ConfigRepository.changeConfig]), which waits for no credential store; when the configuration cannot be read for
 * it, nothing is saved, and a timestamp server that changed meanwhile is left as it now is. An entry it moved is
 * deleted once the saved configuration no longer names its old key; one it did not move is never deleted.
 *
 * @property configRepository Reads the configuration and saves the changed keys.
 * @property credentialStore The credential store, resolved only when there is a password to move.
 */
class MigrateTsaCredentialKeysUseCase(
	private val configRepository: ConfigRepository,
	private val credentialStore: Lazy<CredentialStore>,
) {
	/**
	 * Take the keys that configurations on different servers share from those the password does not belong to, and
	 * move every other timestamp server password named by a username alone to the key of its server and username.
	 *
	 * @return The number of configurations that now name their password by its new key, or the
	 *   [cz.pizavo.omnisign.domain.model.error.ConfigurationError] of a save that failed, which leaves every
	 *   old entry in the credential store.
	 */
	suspend operator fun invoke(): OperationResult<Int> = migrate(movingPasswords = true)

	/**
	 * Take the keys that configurations on different servers share from those the password does not belong to, as
	 * [invoke] does, and leave every other key as it is, so that the credential store is not opened.
	 *
	 * @return [Unit], or the [cz.pizavo.omnisign.domain.model.error.ConfigurationError] of a save that failed.
	 */
	suspend fun unshare(): OperationResult<Unit> = migrate(movingPasswords = false).map { }

	/**
	 * Take the keys that configurations on different servers share from those the password does not belong to, and,
	 * when [movingPasswords] is set, move every other timestamp server password named by a username alone to the key
	 * of its server and username.
	 *
	 * @return The number of configurations that now name their password by its new key, or the
	 *   [cz.pizavo.omnisign.domain.model.error.ConfigurationError] of a save that failed.
	 */
	private suspend fun migrate(movingPasswords: Boolean): OperationResult<Int> {
		val servers = timestampServers(configRepository.getCurrentConfig())
		val changes = LinkedHashMap<NamedServer, String?>()
		val toMove = LinkedHashMap<String, List<NamedServer>>()
		for ((key, sharing) in servers.groupBy { it.server.credentialKey }) {
			if (key == null) continue
			val firstUrl = sharing.first().server.url
			val usernameAlone = TimestampServerConfig.isUsernameAlone(key)
			if (sharing.any { !TimestampServerConfig.sameServer(it.server.url, firstUrl) }) {
				sharing.filter { usernameAlone || it.server.ownCredentialKey() == null }.forEach { changes[it] = null }
			} else if (
				movingPasswords && usernameAlone && sharing.any { it.server.username == key && it.newKey != null }
			) {
				toMove[key] = sharing
			}
		}
		val store = if (toMove.isEmpty()) null else credentialStore.value.takeIf { it.isPersistent }
		val moved = mutableSetOf<String>()
		if (store != null) {
			for ((oldKey, sharing) in toMove) if (move(store, oldKey, sharing, changes)) moved += oldKey
		}
		if (changes.isEmpty()) return 0.right()

		var applied = emptyMap<NamedServer, String?>()
		return configRepository.changeConfig { stored ->
			val unchanged = timestampServers(stored).toSet()
			applied = changes.filterKeys { it in unchanged }
			rekeyed(stored, applied).right()
		}.map { updated ->
			if (applied.isEmpty()) return@map 0
			val stillNamed = timestampServers(updated).mapNotNullTo(HashSet()) { it.server.credentialKey }
			moved.filterNot { it in stillNamed }.forEach {
				store?.deletePassword(TimestampServerConfig.CREDENTIAL_SERVICE, it)
			}
			warnAboutShared(applied.filterValues { it == null }.keys)
			applied.count { it.value != null }
		}
	}

	/**
	 * Copy the password stored under [oldKey] to the new key ([NamedServer.newKey]) of each of the configurations
	 * [sharing] it, which all point at the same server, and record each one's new key in [changes].
	 *
	 * @return `true` when the password now sits under every new key; `false` when the store could not read it or
	 *   would not take it under one of them, which leaves [changes] as it was.
	 */
	private fun move(
		store: CredentialStore,
		oldKey: String,
		sharing: List<NamedServer>,
		changes: MutableMap<NamedServer, String?>,
	): Boolean {
		val password = store.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, oldKey) ?: run {
			logger.info {
				"The timestamp server password stored for '${shownKey(oldKey)}' could not be read; it is moved later"
			}
			return false
		}
		val newKeys = sharing.mapNotNull { named -> named.newKey?.let { named to it } }
		for (newKey in newKeys.map { it.second }.distinct()) {
			store.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, newKey, password).leftOrNull()?.let { error ->
				logger.warn {
					"The timestamp server password stored for '${shownKey(oldKey)}' stays there, as it could not be " +
						"stored for '${shownKey(newKey)}': ${error.message.removeSuffix(".")}" +
						error.details?.let { " ($it)" }.orEmpty()
				}
				return false
			}
		}
		newKeys.forEach { (named, newKey) -> changes[named] = newKey }
		return true
	}

	/**
	 * Warn that each configuration in [cleared] no longer names the password it shared with configurations on other
	 * servers, and needs its own entered again: because it cannot be told whose the password is, or because its key
	 * names another server, whose configurations keep it.
	 */
	private fun warnAboutShared(cleared: Set<NamedServer>) {
		cleared.groupBy { it.server.credentialKey }.forEach { (key, group) ->
			val names = group.joinToString { it.label }
			logger.warn {
				if (key != null && TimestampServerConfig.isUsernameAlone(key)) {
					"Configurations on different timestamp servers shared the password stored for '${shownKey(key)}': " +
						"$names. As it cannot be told whose it is, none of them uses it any more; enter each one's " +
						"password again."
				} else {
					"The timestamp server password stored for '${shownKey(key)}' belongs to another server than those " +
						"of $names, so they no longer name it; enter each one's password again."
				}
			}
		}
	}

	/**
	 * The credential key [key] as a log line shows it: without the credentials the URL in it may hold
	 * ([shownCredentialKey]), and with what garbles a line escaped ([shownInReport]).
	 */
	private fun shownKey(key: String?): String = shownInReport(shownCredentialKey(key.orEmpty()))

	/**
	 * The timestamp servers [config] names: the global one first, then each profile's.
	 */
	private fun timestampServers(config: AppConfig): List<NamedServer> =
		listOfNotNull(config.global.timestampServer?.let { NamedServer(null, it) }) +
			config.profiles.mapNotNull { (name, profile) -> profile.timestampServer?.let { NamedServer(name, it) } }

	/**
	 * [config] with the credential key of each timestamp server in [keys] replaced by the one [keys] gives it.
	 */
	private fun rekeyed(config: AppConfig, keys: Map<NamedServer, String?>): AppConfig {
		val global = config.global.timestampServer?.let { NamedServer(null, it) }
		return config.copy(
			global = config.global.copy(timestampServer = global?.rekeyed(keys) ?: config.global.timestampServer),
			profiles = config.profiles.mapValues { (name, profile) ->
				val named = profile.timestampServer?.let { NamedServer(name, it) } ?: return@mapValues profile
				profile.copy(timestampServer = named.rekeyed(keys))
			},
		)
	}

	/**
	 * A timestamp server [server] as one configuration names it.
	 *
	 * @property profile The name of the profile that names it, or `null` for the global configuration.
	 * @property server The timestamp server as the configuration was read.
	 */
	private data class NamedServer(val profile: String?, val server: TimestampServerConfig) {
		/** How a log message names the configuration and its server, whose URL it shows as [shownUrl] does. */
		val label: String
			get() = (profile?.let { "profile '${shownInReport(it)}'" } ?: "the global configuration") +
				" (${shownUrl(server.url)})"

		/**
		 * The key of the [server] and its username, to which a password named by a username alone moves, or `null`
		 * without a username, or when that key would not be the server's own.
		 */
		val newKey: String?
			get() = server.username
				?.let { server.copy(credentialKey = TimestampServerConfig.credentialKeyFor(server.url, it)) }
				?.ownCredentialKey()

		/** [server] with the credential key [keys] gives this configuration, or as it is when [keys] gives none. */
		fun rekeyed(keys: Map<NamedServer, String?>): TimestampServerConfig =
			if (this in keys) server.copy(credentialKey = keys[this]) else server
	}
}

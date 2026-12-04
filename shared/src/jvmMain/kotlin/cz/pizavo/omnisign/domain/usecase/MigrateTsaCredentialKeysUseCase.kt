package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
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
 * [TimestampServerConfig.credentialKeyFor], the server's URL and the username together. This use case moves every
 * password a configuration, the global one or a profile's, still names by its own username, the key earlier
 * versions gave it, there, and points the configuration at it. Another configuration that names the same key, as one
 * whose username changed after its password was stored, moves with it, to the key of its own username. A key that no
 * configuration has as its username, as one written by hand or one that every configuration naming it kept while
 * its username changed, is left as it is, as nothing tells which server its password was stored for.
 *
 * A key is moved only while every configuration that names it points at the same server
 * ([TimestampServerConfig.sameServer]), as the password is then that server's. Named by configurations on different
 * servers, the password cannot be told apart: none of them names it any more, so that it is sent to none, and a
 * warning lists them, as each needs its password entered again. Its entry stays in the credential store.
 *
 * The credential store, which may wait for a keyring to be unlocked, is opened only when a configuration names a key
 * of the old form, and nothing is moved while it keeps passwords in memory only, as it then holds none from earlier
 * runs. A password the store cannot read, or will not take under its new key, stays where it is, still named, and
 * the next start tries again. The configuration is read again just before it is saved, and a timestamp server that
 * changed meanwhile is left as it now is. An entry it moved is deleted once the saved configuration no longer names
 * its old key; one it did not move is never deleted.
 *
 * @property configRepository Reads the configuration and saves the moved keys.
 * @property credentialStore The credential store, resolved only when there is a key to move.
 */
class MigrateTsaCredentialKeysUseCase(
	private val configRepository: ConfigRepository,
	private val credentialStore: Lazy<CredentialStore>,
) {
	/**
	 * Move every timestamp server password named by a username alone to the key of its server and username.
	 *
	 * @return The number of configurations that now name their password by its new key, or the
	 *   [cz.pizavo.omnisign.domain.model.error.ConfigurationError] of a save that failed, which leaves every
	 *   old entry in the credential store.
	 */
	suspend operator fun invoke(): OperationResult<Int> {
		val servers = timestampServers(configRepository.getCurrentConfig())
		val oldKeys = servers.mapNotNullTo(LinkedHashSet()) { named ->
			named.server.credentialKey?.takeIf { it == named.server.username }
		}
		if (oldKeys.isEmpty()) return 0.right()
		val store = credentialStore.value
		if (!store.isPersistent) return 0.right()

		val changes = LinkedHashMap<NamedServer, String?>()
		val moved = mutableSetOf<String>()
		for (oldKey in oldKeys) {
			val sharing = servers.filter { it.server.credentialKey == oldKey }
			val firstUrl = sharing.first().server.url
			if (sharing.any { !TimestampServerConfig.sameServer(it.server.url, firstUrl) }) {
				sharing.forEach { changes[it] = null }
			} else if (move(store, oldKey, sharing, changes)) {
				moved += oldKey
			}
		}
		if (changes.isEmpty()) return 0.right()

		val fresh = configRepository.getCurrentConfig()
		val unchanged = timestampServers(fresh).toSet()
		val applied = changes.filterKeys { it in unchanged }
		if (applied.isEmpty()) return 0.right()
		val updated = rekeyed(fresh, applied)
		return configRepository.saveConfig(updated).map {
			val stillNamed = timestampServers(updated).mapNotNullTo(HashSet()) { it.server.credentialKey }
			moved.filterNot { it in stillNamed }.forEach {
				store.deletePassword(TimestampServerConfig.CREDENTIAL_SERVICE, it)
			}
			warnAboutShared(applied.filterValues { it == null }.keys)
			applied.count { it.value != null }
		}
	}

	/**
	 * Copy the password stored under [oldKey] to the new key of each of the configurations [sharing] it, which all
	 * point at the same server, and record each one's new key in [changes].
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
			logger.info { "The timestamp server password stored for '$oldKey' could not be read; it is moved later" }
			return false
		}
		val newKeys = sharing.mapNotNull { named ->
			named.server.username?.let { named to TimestampServerConfig.credentialKeyFor(named.server.url, it) }
		}
		for (newKey in newKeys.map { it.second }.distinct()) {
			store.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, newKey, password).leftOrNull()?.let { error ->
				logger.warn {
					"The timestamp server password stored for '$oldKey' stays there, as it could not be stored " +
						"for '$newKey': ${error.message.removeSuffix(".")}" + error.details?.let { " ($it)" }.orEmpty()
				}
				return false
			}
		}
		newKeys.forEach { (named, newKey) -> changes[named] = newKey }
		return true
	}

	/**
	 * Warn that each configuration in [cleared] no longer names the password it shared with configurations on other
	 * servers, and needs its own entered again.
	 */
	private fun warnAboutShared(cleared: Set<NamedServer>) {
		cleared.groupBy { it.server.credentialKey }.forEach { (oldKey, group) ->
			logger.warn {
				"Configurations on different timestamp servers shared the password stored for '$oldKey': " +
					group.joinToString { it.label } + ". As it cannot be told whose it is, none of them uses it " +
					"any more; enter each one's password again."
			}
		}
	}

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
		/** How a log message names the configuration and its server. */
		val label: String
			get() = (profile?.let { "profile '$it'" } ?: "the global configuration") + " (${server.url})"

		/** [server] with the credential key [keys] gives this configuration, or as it is when [keys] gives none. */
		fun rekeyed(keys: Map<NamedServer, String?>): TimestampServerConfig =
			if (this in keys) server.copy(credentialKey = keys[this]) else server
	}
}

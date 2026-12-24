package cz.pizavo.omnisign.data.service

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import io.github.oshai.kotlinlogging.KotlinLogging
import org.freedesktop.dbus.DBusPath
import org.purejava.secret.api.DBusMessageHandler.DBusResult
import org.purejava.secret.api.EncryptedSession
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * Linux [CredentialStore] implementation that communicates with the freedesktop
 * Secret Service D-Bus API (GNOME Keyring, KDE Wallet, KeePassXC, …) via the
 * [org.purejava:secret-service](https://github.com/purejava/secret-service) library.
 *
 * This library is built against `dbus-java 5.x`, which is compatible with the
 * `dbus-java` version transitively brought in by FileKit.
 *
 * Items are stored in the **default collection** (`/org/freedesktop/secrets/aliases/default`)
 * and identified by `service` + `account` attributes, matching the same attribute
 * schema that `secret-tool` uses. Storing a password replaces the item that held the old one.
 *
 * Each read and each store opens an encrypted session with the provider, for the password to travel
 * through, and closes it once done. A provider that refuses to open one makes the call fail for that
 * reason.
 *
 * A locked default collection is unlocked before it is used, and a locked item before its password is
 * read or it is deleted, as a provider that locks items one by one reports them, such as KeePassXC set
 * to confirm each access. When the provider wants the user to confirm an operation, such as typing the
 * keyring's password to unlock it, it shows its own prompt, and the store waits for the answer for at
 * most [PROMPT_TIMEOUT]; a prompt still open then is dismissed, so a session that cannot show it does
 * not hang. A password that is not stored, whether the call fails or the prompt goes unanswered, makes
 * [setPassword] return a [ConfigurationError.SaveFailed] saying why; a failed read or delete, an item
 * that stays locked included, is logged as a warning and otherwise treated as a missing value.
 *
 * @param client Makes the store's calls on the Secret Service.
 * @see KeyringCredentialStore
 */
class FreedesktopSecretServiceStore internal constructor(
    private val client: SecretServiceClient,
) : CredentialStore {

    /** A store that reaches the Secret Service on the session bus through the purejava/secret-service library. */
    constructor() : this(PurejavaSecretServiceClient())

    /**
     * Whether the D-Bus Secret Service is reachable.
     *
     * Checked once at construction time. When `false`, reads find nothing, deletes do nothing, and
     * [setPassword] reports that it stored nothing; the caller is expected to fall back to an
     * in-memory store.
     */
    val isAvailable: Boolean = client.isAvailable()

    /** Passwords are kept by the Secret Service provider, so they persist whenever it is [isAvailable]. */
    override val isPersistent: Boolean get() = isAvailable

    override fun setPassword(service: String, account: String, password: Sensitive<String>): OperationResult<Unit> {
        if (!isAvailable) {
            return ConfigurationError.passwordStoreFailed("No Secret Service provider is reachable on the session bus")
                .left()
        }

        return try {
            withEncryptedSession { session ->
                val defaultCollection = defaultCollection()
                    ?: return@withEncryptedSession ConfigurationError.passwordStoreFailed(
                        "The default Secret Service collection is missing, or locked and was not unlocked"
                    ).left()
                val secret = session.encrypt(password.value)
                val result = try {
                    client.createItem(
                        defaultCollection, "$service/$account", credentialAttributes(service, account), secret, true,
                    )
                } finally {
                    secret.clear()
                }

                when (result) {
                    is DBusResult.Success -> {
                        val item = result.value().a
                        val prompt = result.value().b
                        val stored = item.path != NO_OBJECT ||
                                (prompt.path != NO_OBJECT && !completePrompt(prompt).isNullOrEmpty())
                        if (stored) {
                            Unit.right()
                        } else {
                            ConfigurationError.passwordStoreFailed(
                                "The Secret Service provider did not create the item holding the password"
                            ).left()
                        }
                    }

                    is DBusResult.Failure ->
                        ConfigurationError.passwordStoreFailed(result.error().message, result.error()).left()
                }
            }
        } catch (e: Exception) {
            ConfigurationError.passwordStoreFailed(e.message, e).left()
        }
    }

    override fun getPassword(service: String, account: String): Sensitive<String>? {
        if (!isAvailable) return null

        return try {
            withEncryptedSession { session ->
                val itemPath = unlockedItemPath(service, account, "read") ?: return@withEncryptedSession null

                val secret = client.getSecret(itemPath, session.session) ?: return@withEncryptedSession null
                val chars = session.decrypt(secret)
                val result = String(chars).sensitive()
                secret.clear()
                result
            }
        } catch (e: Exception) {
            logger.warn(e) {
                "Failed to lookup credential via Secret Service for ${shownCredentialEntry(service, account)}"
            }
            null
        }
    }

    override fun deletePassword(service: String, account: String) {
        if (!isAvailable) return

        try {
            val itemPath = unlockedItemPath(service, account, "delete") ?: return
            when (val result = client.deleteItem(itemPath)) {
                is DBusResult.Success -> {
                    val prompt = result.value()
                    if (prompt.path != NO_OBJECT && completePrompt(prompt) == null) {
                        logger.warn {
                            "Did not delete credential via Secret Service for " +
                                    "${shownCredentialEntry(service, account)}: the deletion was not confirmed"
                        }
                    }
                }

                is DBusResult.Failure -> logger.warn(result.error()) {
                    "Failed to delete credential via Secret Service for ${shownCredentialEntry(service, account)}"
                }
            }
        } catch (e: Exception) {
            logger.warn(e) {
                "Failed to delete credential via Secret Service for ${shownCredentialEntry(service, account)}"
            }
        }
    }

    /** The attributes that identify the item holding the password of [service] and [account]. */
    private fun credentialAttributes(service: String, account: String): Map<String, String> =
        mapOf("service" to service, "account" to account)

    /**
     * Return the collection the `default` alias points to, unlocking it when it is locked, or
     * `null` when there is no default collection or it stays locked.
     */
    private fun defaultCollection(): DBusPath? {
        val alias = client.readAlias("default").valueOrNull()
        if (alias == null || alias.path == NO_OBJECT) return null

        if (client.isCollectionLocked(alias).valueOrNull() == true &&
            !unlock(alias) { client.isCollectionLocked(alias) }
        ) {
            return null
        }
        return alias
    }

    /**
     * Find the item in the default collection that holds the password of [service] and [account], and
     * unlock it when the provider reports it locked, as it does for an item it locks on its own.
     *
     * @param operation What the caller is about to do with the item, named in the warning logged when
     *   the item stays locked.
     * @return The item's path, or `null` when there is no such item or it stays locked.
     */
    private fun unlockedItemPath(service: String, account: String, operation: String): DBusPath? {
        val collection = defaultCollection() ?: return null
        val itemPath = findItemPath(collection, service, account) ?: return null
        val locked = client.isItemLocked(itemPath).valueOrNull() == true
        if (locked && !unlock(itemPath) { client.isItemLocked(itemPath) }) {
            logger.warn {
                "Did not $operation credential via Secret Service for " +
                        "${shownCredentialEntry(service, account)}: its item stayed locked"
            }
            return null
        }
        return itemPath
    }

    /**
     * Ask the Secret Service to unlock the collection or item at [path], going through the provider's
     * prompt when it shows one.
     *
     * @param isLocked Reads whether the object at [path] is locked.
     * @return Whether the object at [path] is unlocked now.
     */
    private fun unlock(path: DBusPath, isLocked: () -> DBusResult<Boolean>): Boolean {
        when (val result = client.unlock(listOf(path))) {
            is DBusResult.Success -> {
                val prompt = result.value().b
                if (prompt.path != NO_OBJECT) completePrompt(prompt)
            }

            is DBusResult.Failure -> {
                logger.warn(result.error()) { "Failed to unlock the Secret Service object ${path.path}" }
                return false
            }
        }
        return isLocked().valueOrNull() == false
    }

    /**
     * Show the provider's prompt at [path] and wait for the user to answer it, for at most
     * [PROMPT_TIMEOUT].
     *
     * @return The paths of the objects the prompt returned, or `null` when it was dismissed or not
     *   answered in time.
     */
    private fun completePrompt(path: DBusPath): List<String>? = client.completePrompt(path, PROMPT_TIMEOUT)

    /** Find the item in [collection] that holds the password of [service] and [account]. */
    private fun findItemPath(collection: DBusPath, service: String, account: String): DBusPath? {
        val attributes = credentialAttributes(service, account)
        return client.searchItems(collection, attributes).valueOrNull()?.firstOrNull()
    }

    /**
     * The value of a successful D-Bus call, or `null` when the call failed — every caller treats
     * a failed call the same as a missing value.
     */
    private fun <T> DBusResult<T>.valueOrNull(): T? = when (this) {
        is DBusResult.Success -> value()
        is DBusResult.Failure -> null
    }

    /**
     * Run [block] in a newly opened encrypted session with the Secret Service. The session's keys are
     * cleared after, and the session is closed on the provider, which would otherwise keep it as long as
     * the process stays connected to the bus.
     *
     * @throws IllegalStateException When the provider refuses to open the session.
     */
    private fun <T> withEncryptedSession(block: (EncryptedSession) -> T): T {
        val session = client.newSession()
        try {
            session.initialize()
            check(session.openSession()) { SESSION_REFUSED }
            session.generateSessionKey()
            return block(session)
        } finally {
            session.clear()
            session.session?.let { closeSession(it) }
        }
    }

    /**
     * Close the session at [path] on the provider. A failure is logged as a warning rather than thrown,
     * so that it never takes the place of what the call made in the session returned.
     */
    private fun closeSession(path: DBusPath) {
        try {
            client.closeSession(path)
        } catch (e: Exception) {
            logger.warn(e) { "Failed to close the Secret Service session ${path.path}" }
        }
    }

    private companion object {
        /** The path the Secret Service API uses for no object, such as a prompt that is not needed. */
        const val NO_OBJECT = "/"

        /** How long the store waits for the user to answer the provider's prompt before dismissing it. */
        val PROMPT_TIMEOUT = 2.minutes

        /** Why a call fails when the provider refuses to open the encrypted session it needs. */
        const val SESSION_REFUSED = "The Secret Service provider refused to open an encrypted session"
    }
}

package cz.pizavo.omnisign.data.service

import org.freedesktop.dbus.DBusPath
import org.purejava.secret.api.DBusMessageHandler.DBusResult
import org.purejava.secret.api.EncryptedSession
import org.purejava.secret.api.Secret
import kotlin.time.Duration
import org.purejava.secret.api.Pair as DBusPair

/**
 * The calls [FreedesktopSecretServiceStore] makes on the freedesktop Secret Service, each on the object
 * at a D-Bus path, with the results the purejava/secret-service library gives them.
 *
 * The library's objects reach the session bus as soon as their classes load, so a test plays the
 * provider through a mock of this interface, and [PurejavaSecretServiceClient] makes the calls through
 * the library.
 */
internal interface SecretServiceClient {

	/** Whether a Secret Service provider answers on the session bus. Never throws. */
	fun isAvailable(): Boolean

	/**
	 * A new encrypted session with the provider, for secrets to travel through. It is not open yet: the
	 * caller makes its key pair, opens it and agrees its key, then clears it and closes it with
	 * [closeSession] once done.
	 */
	fun newSession(): EncryptedSession

	/** Close the session at [session] on the provider, which then forgets the key agreed for it. */
	fun closeSession(session: DBusPath)

	/** The collection the alias [name] points to, `/` when it points to none. */
	fun readAlias(name: String): DBusResult<DBusPath>

	/**
	 * Ask the provider to unlock [objects], collections or items: the objects it unlocked at once, and
	 * the prompt that unlocks the others, `/` when none is needed.
	 */
	fun unlock(objects: List<DBusPath>): DBusResult<DBusPair<List<DBusPath>, DBusPath>>

	/** Whether the collection at [collection] is locked. */
	fun isCollectionLocked(collection: DBusPath): DBusResult<Boolean>

	/** The items in [collection] whose attributes include all of [attributes]. */
	fun searchItems(collection: DBusPath, attributes: Map<String, String>): DBusResult<List<DBusPath>>

	/**
	 * Create an item labelled [label] in [collection] that holds [secret] under [attributes], replacing
	 * the item there with the same attributes when [replace] is set: the new item, `/` when a prompt has
	 * to create it, and that prompt, `/` when none is needed.
	 */
	fun createItem(
		collection: DBusPath,
		label: String,
		attributes: Map<String, String>,
		secret: Secret,
		replace: Boolean,
	): DBusResult<DBusPair<DBusPath, DBusPath>>

	/**
	 * Whether the item at [item] is locked. A provider that locks items one by one, as KeePassXC does
	 * when it asks the user to confirm each access, reports an item locked while its collection is not.
	 */
	fun isItemLocked(item: DBusPath): DBusResult<Boolean>

	/**
	 * The secret of the item at [item], encrypted for [session], or `null` when the call fails.
	 *
	 * @throws org.purejava.secret.api.errors.SecretIsLockedException When the item is locked.
	 */
	fun getSecret(item: DBusPath, session: DBusPath): Secret?

	/** Delete the item at [item]: the prompt that confirms the deletion, `/` when none is needed. */
	fun deleteItem(item: DBusPath): DBusResult<DBusPath>

	/**
	 * Show the provider's prompt at [prompt] and wait for the user to answer it, for at most [timeout]; a
	 * prompt still open then is dismissed.
	 *
	 * @return The paths of the objects the prompt returned, such as the objects it unlocked or the item
	 *   it created, or `null` when it was dismissed or not answered in time.
	 */
	fun completePrompt(prompt: DBusPath, timeout: Duration): List<String>?
}

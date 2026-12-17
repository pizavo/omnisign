package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.freedesktop.dbus.DBusPath
import org.purejava.secret.api.Collection
import org.purejava.secret.api.ConnectionManager
import org.purejava.secret.api.DBusMessageHandler.DBusResult
import org.purejava.secret.api.EncryptedSession
import org.purejava.secret.api.Item
import org.purejava.secret.api.Prompt
import org.purejava.secret.api.Secret
import org.purejava.secret.api.Service
import org.purejava.secret.api.Static
import org.purejava.secret.api.handlers.CompletedHandler
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import org.purejava.secret.api.Pair as DBusPair
import org.purejava.secret.interfaces.Session as DBusSession

private val logger = KotlinLogging.logger {}

/**
 * [SecretServiceClient] that makes its calls on the session bus through the
 * [org.purejava:secret-service](https://github.com/purejava/secret-service) library.
 *
 * The library connects to the session bus when its classes load, so on a machine without one they do
 * not load, and [isAvailable] reports that no provider answers. The service and each collection are
 * built once and kept, as the library registers signal handlers for them that it never removes, and
 * every session is opened through that one service. A session is closed through the D-Bus object at
 * its own path, since the library's `Session` class reaches no particular session.
 */
internal class PurejavaSecretServiceClient : SecretServiceClient {

	/** The Secret Service, built on first use. */
	private val service: Service by lazy { Service() }

	/** The collections calls were made on, by path. */
	private val collections = ConcurrentHashMap<String, Collection>()

	override fun isAvailable(): Boolean = try {
		service.isAvailable
	} catch (_: Throwable) {
		false
	}

	override fun newSession(): EncryptedSession = EncryptedSession(service)

	override fun closeSession(session: DBusPath) {
		ConnectionManager.getInstance().connection
			.getRemoteObject(Static.Service.SECRETS, session.path, DBusSession::class.java)
			.Close()
	}

	override fun readAlias(name: String): DBusResult<DBusPath> = service.readAlias(name)

	override fun unlock(objects: List<DBusPath>): DBusResult<DBusPair<List<DBusPath>, DBusPath>> =
		service.unlock(objects)

	override fun isCollectionLocked(collection: DBusPath): DBusResult<Boolean> = collection(collection).isLocked()

	override fun searchItems(collection: DBusPath, attributes: Map<String, String>): DBusResult<List<DBusPath>> =
		collection(collection).searchItems(attributes)

	override fun createItem(
		collection: DBusPath,
		label: String,
		attributes: Map<String, String>,
		secret: Secret,
		replace: Boolean,
	): DBusResult<DBusPair<DBusPath, DBusPath>> =
		collection(collection).createItem(Item.createProperties(label, attributes), secret, replace)

	override fun isItemLocked(item: DBusPath): DBusResult<Boolean> = Item(item).isLocked()

	override fun getSecret(item: DBusPath, session: DBusPath): Secret? = Item(item).getSecret(session)

	override fun deleteItem(item: DBusPath): DBusResult<DBusPath> = Item(item).delete()

	override fun completePrompt(prompt: DBusPath, timeout: Duration): List<String>? {
		val shown = Prompt(prompt)
		val answer = CompletableDeferred<List<String>?>()
		val handler = CompletedHandler { dismissed, result ->
			answer.complete(if (dismissed) null else objectPaths(result?.value))
		}
		shown.addCompletedHandler(handler)
		try {
			shown.prompt(PROMPT_WINDOW_ID)
			val paths = runBlocking { withTimeoutOrNull(timeout) { answer.await() } }
			when {
				!answer.isCompleted -> {
					shown.dismiss()
					logger.warn {
						"Dismissed the Secret Service prompt ${prompt.path}, which was not answered within $timeout"
					}
				}

				paths == null -> logger.info { "The Secret Service prompt ${prompt.path} was dismissed" }
			}
			return paths
		} finally {
			shown.removeCompletedHandler(handler)
		}
	}

	/** The collection at [path], built the first time a call is made on it. */
	private fun collection(path: DBusPath): Collection = collections.computeIfAbsent(path.path) { Collection(path) }

	/** The object paths a prompt returned as its [result]: one path, a list of them, or none. */
	private fun objectPaths(result: Any?): List<String> = when (result) {
		is DBusPath -> listOf(result.path)
		is List<*> -> result.filterIsInstance<DBusPath>().map { it.path }
		else -> emptyList()
	}

	private companion object {
		/**
		 * The window the provider's prompt is shown for. `0` names none, so the prompt opens on its own;
		 * the library refuses an empty one.
		 */
		const val PROMPT_WINDOW_ID = "0"
	}
}

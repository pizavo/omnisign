package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.replaceStateFile
import cz.pizavo.omnisign.data.serializer.decodeDocument
import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * [RenewalCheckCache] backed by a JSON file (`path` → entry) in the OmniSign config directory.
 *
 * The map is loaded once into memory; entries for files that no longer exist are pruned on load, so
 * transient verification temp-files never accumulate. Reads and writes are best-effort: a missing or
 * unparseable file yields an empty cache, and a write failure is logged rather than propagated — so
 * a cache problem can never break a renewal run; at worst the next run re-validates.
 *
 * The file holds every entry, and the first run over an archive changes one for each document, so
 * writing it at each change would write it as many times as there are documents. Changes are kept in
 * memory instead, and the first one made [WRITE_INTERVAL] or more after the oldest that the file
 * lacks writes them all, as [flush] does at the end of a run. Putting an entry the cache already
 * holds, or removing one it does not, changes nothing and so writes nothing.
 *
 * A run killed before it ends loses the changes since the last write, which were all made within
 * [WRITE_INTERVAL], or more of them when that write failed. The file itself is not lost, as it is
 * replaced in one step ([replaceStateFile]). Only where Windows goes on refusing that step is it
 * rewritten in place, and one that a kill cuts short in that instant counts as empty. The next run
 * then finds no entry for a document whose change was lost and validates it again, or finds the
 * former one. The killed run had looked past that one because the document had changed, the entry was
 * due, or another profile or other algorithm dates had reached it, and the next run judges it by the
 * same conditions, so it skips no document that has to be validated.
 *
 * Only a renewal run uses the entries, from its first check to [flush], and it holds the
 * [RenewalLock][cz.pizavo.omnisign.domain.port.RenewalLock] all that time, so no process reads the
 * file while another writes it. The desktop app's window, which keeps an instance for as long as it
 * is open, runs no renewal and never opens the file.
 *
 * The timestamp servers whose certificates could not be checked ([doubtedServer]) and those that nobody trusts
 * ([untrustedServer]) are kept in [serverFile], as versions without them share [file] and read nothing but documents in
 * it. That is rare and concerns every document that is due next, so it is written at once. A server is known there by a
 * digest of its URL, which can hold credentials.
 *
 * An extension by hand uses that file too, in the window or on a server, where several can run at once, and takes no
 * lock. So the file is read whenever it is asked about, and the methods for it wait for each other. When two processes
 * change it in the same instant, one change may be lost, which costs a timestamp at most. While the file cannot be read
 * or written, this instance goes by what it knows itself.
 *
 * @param file Path to the JSON cache file.
 * @param timeSource Measures the age of the changes that [file] lacks; specs pass one they move themselves.
 * @param serverFile Path to the JSON file of the timestamp servers, beside [file] by default.
 * @param clock Tells for how long a timestamp server has been in doubt.
 * @param write Replaces a file's contents with a text, as [replaceStateFile] does; specs pass one that
 *   counts the writes or fails.
 */
class FileRenewalCheckCache(
	private val file: Path,
	private val timeSource: TimeSource = TimeSource.Monotonic,
	private val serverFile: Path = file.resolveSibling(SERVER_FILE_NAME),
	private val clock: Clock = Clock.System,
	private val write: (Path, String) -> Unit = { target, text -> replaceStateFile(target, text) },
) : RenewalCheckCache {

	private val entries: MutableMap<String, RenewalCheckCacheEntry> by lazy { loadEntries() }

	/**
	 * When the oldest change that [file] lacks was made, or when writing it last failed; `null` while [file]
	 * lacks none.
	 */
	private var unwrittenSince: TimeMark? = null

	/**
	 * The timestamp servers as this instance knows them since [serverFile] could not be read or written, or `null`
	 * while the file tells them.
	 */
	private var serversInMemory: Map<String, KnownServer>? = null

	override fun get(path: String): RenewalCheckCacheEntry? = entries[path]

	override fun put(path: String, entry: RenewalCheckCacheEntry) {
		if (entries.put(path, entry) != entry) entriesChanged()
	}

	override fun remove(path: String) {
		if (entries.remove(path) != null) entriesChanged()
	}

	override fun flush() {
		if (unwrittenSince != null) persist()
	}

	@Synchronized
	override fun doubtedServer(url: String): List<ByteArray> =
		servers()[keyOf(url)]
			?.takeIf { clock.now() - it.since in Duration.ZERO..<RenewalCheckCache.SERVER_DOUBT_LASTS }
			?.certificates.orEmpty().decoded()

	@Synchronized
	override fun keepDoubtedServer(url: String, certificates: List<ByteArray>) = changeServer(url) { known ->
		if (certificates.isEmpty()) {
			known?.copy(certificates = emptyList())?.takeIf { it.untrusted.isNotEmpty() }
		} else {
			KnownServer(certificates.map { Base64.encode(it) }, clock.now(), known?.untrusted.orEmpty())
		}
	}

	@Synchronized
	override fun untrustedServer(url: String): List<ByteArray> =
		servers()[keyOf(url)]?.untrusted.orEmpty().decoded()

	@Synchronized
	override fun keepUntrustedServer(url: String, certificates: List<ByteArray>) = changeServer(url) { known ->
		val server = known ?: KnownServer(certificates = emptyList(), since = clock.now())
		server.copy(untrusted = (server.untrusted + certificates.map { Base64.encode(it) }).distinct())
	}

	/** The certificates that these texts hold in Base64, without those that cannot be read. */
	private fun List<String>.decoded(): List<ByteArray> =
		mapNotNull { text -> runCatching { Base64.decode(text) }.getOrNull() }

	/**
	 * Replace what is kept of the timestamp server at [url] by what [change] makes of it, or by nothing where that is
	 * `null`, and write [serverFile] when that is anything new.
	 */
	private fun changeServer(url: String, change: (KnownServer?) -> KnownServer?) {
		val before = servers()
		val key = keyOf(url)
		val server = change(before[key])
		if (server == before[key]) return
		val servers = if (server == null) before - key else before + (key to server)
		serversInMemory = try {
			write(serverFile, JSON.encodeToString(SERVER_SERIALIZER, servers))
			null
		} catch (e: Throwable) {
			logger.warn(e) { "Could not write the timestamp servers known so far to $serverFile" }
			servers
		}
	}

	/** What stands for [url] in [serverFile]: a digest, as the URL can hold credentials. */
	private fun keyOf(url: String): String =
		MessageDigest.getInstance("SHA-256").digest(url.encodeToByteArray()).toHexString()

	/**
	 * What is known of the timestamp servers. A [serverFile] that cannot be read yields nothing, so the next renewal
	 * asks its server.
	 */
	private fun servers(): Map<String, KnownServer> {
		serversInMemory?.let { return it }
		if (!serverFile.exists()) return emptyMap()
		return try {
			JSON.decodeDocument(SERVER_SERIALIZER, serverFile.readText())
		} catch (e: Exception) {
			logger.warn(e) { "Could not read the timestamp servers known so far from $serverFile" }
			emptyMap<String, KnownServer>().also { serversInMemory = it }
		}
	}

	/**
	 * Note a change of [entries], and write [file] when it has lacked one for [WRITE_INTERVAL].
	 */
	private fun entriesChanged() {
		val since = unwrittenSince ?: timeSource.markNow().also { unwrittenSince = it }
		if (since.elapsedNow() >= WRITE_INTERVAL) persist()
	}

	/**
	 * Load the persisted map, dropping entries whose file no longer exists so deleted documents and
	 * transient verification temp-files do not accumulate. Any failure yields an empty cache.
	 */
	private fun loadEntries(): MutableMap<String, RenewalCheckCacheEntry> {
		if (!file.exists()) return mutableMapOf()
		return try {
			JSON.decodeDocument(SERIALIZER, file.readText())
				.filterKeys { leadsToFile(it) }
				.toMutableMap()
		} catch (e: Exception) {
			logger.warn(e) { "Could not read the renewal check cache at $file" }
			mutableMapOf()
		}
	}

	/**
	 * Whether a file exists at [path]. There is none at a text that is no path on this system, which only a damaged
	 * or edited cache holds.
	 */
	private fun leadsToFile(path: String): Boolean = try {
		Path.of(path).exists()
	} catch (_: InvalidPathException) {
		false
	}

	/**
	 * Replace [file] with the in-memory map. A failure is logged and otherwise ignored, an [Error] such as
	 * running out of memory included, since [flush] is called where nothing catches one. The changes are
	 * then kept, and tried again after another [WRITE_INTERVAL] or by [flush], rather than at every change.
	 */
	private fun persist() {
		unwrittenSince = try {
			write(file, JSON.encodeToString(SERIALIZER, entries))
			null
		} catch (e: Throwable) {
			logger.warn(e) { "Could not write the renewal check cache at $file" }
			timeSource.markNow()
		}
	}

	/**
	 * What is known of a timestamp server. Its certificates are DER-encoded and in Base64.
	 *
	 * @property certificates What it signed with when a renewal could not check its certificate, which comes first.
	 *   Earlier versions know this and [since] alone, and read no file that lacks one of them.
	 * @property since When it did, or when the server was first kept.
	 * @property untrusted What it signed with while nobody trusted it.
	 */
	@Serializable
	private data class KnownServer(
		val certificates: List<String>,
		val since: Instant,
		val untrusted: List<String> = emptyList(),
	)

	companion object {
		/** Name of the file, beside that of the entries, that keeps the timestamp servers. */
		internal const val SERVER_FILE_NAME: String = "renewal-timestamp-servers.json"

		/** How long a change may wait in memory for others to be written with it. */
		internal val WRITE_INTERVAL: Duration = 10.seconds

		/** Serializer for the map from the key of a URL to its server. */
		private val SERVER_SERIALIZER: KSerializer<Map<String, KnownServer>> =
			MapSerializer(String.serializer(), KnownServer.serializer())

		/** Serializer for the `path` → entry map. */
		private val SERIALIZER: KSerializer<Map<String, RenewalCheckCacheEntry>> =
			MapSerializer(String.serializer(), RenewalCheckCacheEntry.serializer())

		/**
		 * JSON format for the cache file: compact, as only OmniSign reads it, and tolerant of unknown keys. It
		 * reads the indented file of earlier versions too. The file is read through [decodeDocument], whose errors,
		 * which the log keeps, repeat nothing of it: it lists the user's documents.
		 */
		@OptIn(ExperimentalSerializationApi::class)
		private val JSON = Json {
			ignoreUnknownKeys = true
			encodeDefaults = true
			exceptionsWithDebugInfo = false
		}
	}
}

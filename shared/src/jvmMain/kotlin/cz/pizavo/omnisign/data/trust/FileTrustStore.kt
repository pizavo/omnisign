package cz.pizavo.omnisign.data.trust

import arrow.core.Either
import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.InterProcessLock
import cz.pizavo.omnisign.data.file.moveOver
import cz.pizavo.omnisign.data.file.movedWithin
import cz.pizavo.omnisign.data.file.writeFully
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.data.repository.failureDetails
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.ReadableTrust
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.trust.UnreadableTrustedCertificate
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readBytes
import kotlin.io.path.setPosixFilePermissions
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Filesystem [TrustStore] backed by a content-addressed directory and a CBOR index.
 *
 * Layout under [trustDir]:
 * - `contents.cbor` - the [TrustStoreIndex] (scopes, references, cached metadata).
 * - `sha256-<hex>.der` - one canonical-DER file per distinct certificate.
 * - `contents.lock` - the file of the [InterProcessLock], always empty.
 *
 * Identity is the certificate's SHA-256 fingerprint, so dedup is structural (a file either exists
 * or it does not) and a file can be verified against its own name. Every file is written atomically
 * (temp + rename); the directory and files are restricted to the owner on POSIX systems.
 *
 * The desktop app, the CLI and the scheduled renewal share the directory, so every operation works on the
 * index as it is on the disk now, and nothing of it is kept in memory. An operation that changes the store
 * reads, changes and writes it while it holds the [InterProcessLock], so that it builds on what the last one
 * wrote, in whatever process, and fails with [TrustStoreError.busy] when another process does not release the
 * lock in time. An operation that only reads needs no lock, since the index is replaced in one step. A
 * certificate can be removed by another process between the reading of the index and that of its file, so
 * [resolveReadable] looks at both again before it calls a certificate unreadable.
 *
 * An index file that cannot be read or decoded, or that is in a format version this build does
 * not read, as one a newer build wrote may be, is left as it is, and so is every certificate file:
 * each operation fails with [TrustStoreError.indexUnreadable], and once the file is restored or moved
 * away the store works. Only a file the file system reports missing counts as no index: one whose
 * existence cannot be told, as in a directory this user may not search, is one that cannot be read.
 * Without an index file the store is empty and deletes nothing, as the certificate files it finds may be
 * all that is left of an index moved away, which may yet be put back. The certificate files that no entry
 * of an index names are deleted the first time the store finds one and can lock the directory: without the
 * lock, such a file may be one another process has just written, whose entry follows. A change that drops a
 * certificate writes the index before it deletes the file, so that no index names a file that is gone.
 *
 * An entry whose certificate file is missing, damaged or cannot be read stays in the index, so that the
 * certificate is still listed and does not cease to be trusted without a word: [resolve] fails and names
 * it, [resolveReadable] gives it beside those that can be read, and it can be removed or added again,
 * which writes the file anew or says that it cannot be replaced. Each file read is checked against its
 * name. It is taken for missing only when the file system reports it missing: a certificate whose file
 * cannot be read, or whose existence cannot be told, can still be referenced.
 *
 * An error's details name the class of an I/O failure, as the message of one often holds only the
 * path, and give the message of any other failure.
 *
 * Thread-safe: a [Mutex] orders the changes made through this instance, and the reads need no order.
 *
 * @property trustDir The app-managed trust directory.
 * @property lock The lock that the changes of other processes respect too.
 * @property move Moves a new file over the old one, as [moveOver] does; specs pass one that is refused.
 */
@OptIn(ExperimentalSerializationApi::class)
class FileTrustStore(
	private val trustDir: Path = defaultTrustDir(),
	private val lock: InterProcessLock = InterProcessLock(trustDir.resolve(LOCK_FILE), guarded = "trust store"),
	private val move: (Path, Path) -> Unit = ::moveOver,
) : TrustStore {

	private val cbor = Cbor { ignoreUnknownKeys = true }
	private val mutex = Mutex()

	/** Whether the certificate files that no entry names have been dealt with, which is done once. */
	@Volatile
	private var strayFilesHandled = false

	override suspend fun add(
		scope: TrustScope,
		certBytes: ByteArray,
		type: TrustedCertificateType,
		source: String?,
	): OperationResult<TrustedCertificate> {
		val x509 = runCatching { parse(certBytes) }.getOrElse {
			return TrustStoreError.parseFailed(
				details = it.message,
				cause = it,
			).left()
		}
		val notStored = { e: Exception -> TrustStoreError.storageFailed(details = e.failureDetails(), cause = e) }
		try {
			if (trustDir.notExists()) prepareDirectory()
		} catch (e: IOException) {
			return notStored(e).left()
		}
		return change(notStored) { index ->
			val der = x509.encoded
			val fingerprint = certFingerprint(der)
			storeCopy(fingerprint, der)?.let { return@change it.left() }

			val existing = index.certs[fingerprint]
			val entry = when {
				existing == null -> CertEntry(
					subjectDN = x509.subjectX500Principal.name,
					notBefore = x509.notBefore.time,
					notAfter = x509.notAfter.time,
					sources = listOfNotNull(source),
				)

				source != null && source !in existing.sources ->
					existing.copy(sources = existing.sources + source)

				else -> existing
			}
			val key = scope.key()
			val refs = index.scopes[key].orEmpty().filterNot { it.fingerprint == fingerprint } +
				CertRef(fingerprint, type)
			persist(
				index.copy(
					certs = index.certs + (fingerprint to entry),
					scopes = index.scopes + (key to refs),
				)
			)
			toReadModel(fingerprint, entry, type).right()
		}
	}

	override suspend fun remove(scope: TrustScope, fingerprint: String): OperationResult<Unit> = change { index ->
		val key = scope.key()
		val refs = index.scopes[key].orEmpty()
		if (refs.none { it.fingerprint == fingerprint }) {
			return@change notFound(fingerprint, scope)
		}
		val remaining = refs.filterNot { it.fingerprint == fingerprint }
		val scopes = if (remaining.isEmpty()) index.scopes - key else index.scopes + (key to remaining)
		persistReferenced(index.copy(scopes = scopes))
		Unit.right()
	}

	override suspend fun list(scope: TrustScope): OperationResult<List<TrustedCertificate>> = read { index ->
		index.scopes[scope.key()].orEmpty().mapNotNull { ref ->
			index.certs[ref.fingerprint]?.let { toReadModel(ref.fingerprint, it, ref.type) }
		}
	}

	override suspend fun inspect(certBytes: ByteArray): OperationResult<TrustedCertificate> {
		val x509 = runCatching { parse(certBytes) }.getOrElse {
			return TrustStoreError.parseFailed(
				details = it.message,
				cause = it,
			).left()
		}
		val der = x509.encoded
		return TrustedCertificate(
			fingerprint = certFingerprint(der),
			subjectDN = x509.subjectX500Principal.name,
			notBefore = Instant.fromEpochMilliseconds(x509.notBefore.time),
			notAfter = Instant.fromEpochMilliseconds(x509.notAfter.time),
			type = TrustedCertificateType.ANY,
		).right()
	}

	override suspend fun setType(
		scope: TrustScope,
		fingerprint: String,
		type: TrustedCertificateType,
	): OperationResult<Unit> = change { index ->
		val key = scope.key()
		val refs = index.scopes[key].orEmpty()
		if (refs.none { it.fingerprint == fingerprint }) {
			return@change notFound(fingerprint, scope)
		}
		val updated = refs.map { if (it.fingerprint == fingerprint) it.copy(type = type) else it }
		persist(index.copy(scopes = index.scopes + (key to updated)))
		Unit.right()
	}

	override suspend fun clearProfileScope(profileName: String): OperationResult<Unit> = change { index ->
		val key = TrustScope.Profile(profileName).key()
		if (key in index.scopes) persistReferenced(index.copy(scopes = index.scopes - key))
		Unit.right()
	}

	override suspend fun resolveReadable(scope: TrustScope): OperationResult<ReadableTrust> {
		try {
			var index = currentIndex().getOrElse { return it.left() }
			var trust = trustOf(index, scope)
			var settled = false
			var looks = 1
			while (trust.unreadable.isNotEmpty() && !settled && looks < MAX_LOOKS) {
				val current = currentIndex().getOrElse { return it.left() }
				trust = trustOf(current, scope)
				settled = current == index
				index = current
				looks++
			}
			trust.unreadable.forEach { logger.warn { "A trusted certificate cannot be read: ${it.reason}" } }
			return trust.right()
		} catch (e: Exception) {
			return fail(e)
		}
	}

	override suspend fun reference(
		scope: TrustScope,
		fingerprint: String,
		type: TrustedCertificateType,
	): OperationResult<Unit> = change { index ->
		if (fingerprint !in index.certs || !hasStoredCopy(fingerprint)) {
			return@change TrustStoreError.noStoredCertificate(fingerprint, scope).left()
		}
		val key = scope.key()
		val refs = index.scopes[key].orEmpty().filterNot { it.fingerprint == fingerprint } +
			CertRef(fingerprint, type)
		persist(index.copy(scopes = index.scopes + (key to refs)))
		Unit.right()
	}

	override suspend fun findBySource(source: String): OperationResult<List<String>> = read { index ->
		index.certs.filterValues { source in it.sources }.keys.toList()
	}

	override suspend fun scopes(): OperationResult<Set<TrustScope>> = read { index ->
		index.scopes.keys.mapTo(mutableSetOf()) { key ->
			if (key == GLOBAL_KEY) TrustScope.Global else TrustScope.Profile(key.removePrefix("profile:"))
		}
	}

	/** What [read] takes from the index as it is on the disk now, or the error that kept it from being read. */
	private fun <T> read(read: (TrustStoreIndex) -> T): OperationResult<T> =
		try {
			currentIndex().map(read)
		} catch (e: Exception) {
			fail(e)
		}

	/**
	 * Run [change] on the index as it is on the disk now, while no other operation of this instance changes
	 * the store, nor any other process, where the directory can be locked.
	 *
	 * @param failure The error for an exception that cuts the change short.
	 * @param change The change, which writes the index itself when there is something to write.
	 */
	private suspend fun <T> change(
		failure: (Exception) -> TrustStoreError = ::operationFailed,
		change: (TrustStoreIndex) -> OperationResult<T>,
	): OperationResult<T> = mutex.withLock {
		val hold = lock.acquire()
			?: return@withLock TrustStoreError.busy(lock.lockFile.toAbsolutePath().toString()).left()
		hold.use {
			try {
				readIndex().flatMap { stored ->
					if (stored != null) deleteStrayFilesOnce(stored, hold)
					strayFilesHandled = true
					change(stored ?: TrustStoreIndex())
				}
			} catch (e: Exception) {
				failure(e).left()
			}
		}
	}

	/** The trust set of [scope] under [index], with every certificate read from its file now. */
	private fun trustOf(index: TrustStoreIndex, scope: TrustScope): ReadableTrust {
		val merged = LinkedHashMap<String, TrustedCertificateType>()
		index.scopes[GLOBAL_KEY].orEmpty().forEach { merged[it.fingerprint] = it.type }
		if (scope != TrustScope.Global) {
			index.scopes[scope.key()].orEmpty().forEach { merged[it.fingerprint] = it.type }
		}
		val anchors = mutableListOf<ResolvedTrustAnchor>()
		val unreadable = mutableListOf<UnreadableTrustedCertificate>()
		merged.forEach { (fingerprint, type) ->
			storedCertificate(fingerprint).fold(
				ifLeft = { reason ->
					val subject = index.certs[fingerprint]?.subjectDN ?: fingerprint
					unreadable += UnreadableTrustedCertificate(fingerprint, subject, reason)
				},
				ifRight = { der -> anchors += ResolvedTrustAnchor(fingerprint, type, der) },
			)
		}
		return ReadableTrust(anchors, unreadable)
	}

	/**
	 * Parse [bytes], PEM or DER, as one X.509 certificate.
	 */
	private fun parse(bytes: ByteArray): X509Certificate =
		bytes.inputStream().use {
			CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
		}

	/**
	 * The file that holds the certificate [fingerprint] names.
	 */
	private fun certFile(fingerprint: String): Path = trustDir.resolve("$fingerprint.der")

	/**
	 * Make sure that the file of the certificate [fingerprint] names holds [der], writing it unless it does.
	 * A file that holds other bytes, as one left behind by an index that was moved away and damaged since may,
	 * or that cannot be read, is replaced.
	 *
	 * @return The error of a file that is there, cannot be used and could not be replaced, or `null`.
	 * @throws IOException when a file that is missing cannot be written.
	 */
	private fun storeCopy(fingerprint: String, der: ByteArray): TrustStoreError? {
		val file = certFile(fingerprint)
		val missing = try {
			if (certFingerprint(file.readBytes()) == fingerprint) return null
			false
		} catch (_: NoSuchFileException) {
			true
		} catch (_: IOException) {
			false
		}
		if (!missing) logger.warn { "Replacing the trust file for $fingerprint, which is damaged or cannot be read" }
		try {
			replaceFile(file, der)
		} catch (e: IOException) {
			if (missing) throw e
			return TrustStoreError.copyNotReplaced(file.toAbsolutePath().toString(), e.failureDetails(), e)
		}
		return null
	}

	/**
	 * Whether an intact copy of the certificate [fingerprint] names is stored: `false` when the file
	 * system reports its file missing or the file does not hold that certificate. A file that cannot
	 * be read now, or whose existence cannot be told, is taken for one that is there, with a warning,
	 * as a later read may succeed.
	 */
	private fun hasStoredCopy(fingerprint: String): Boolean {
		val bytes = try {
			certFile(fingerprint).readBytes()
		} catch (_: NoSuchFileException) {
			return false
		} catch (e: IOException) {
			logger.warn { "Could not read trust file for $fingerprint; referencing it all the same: $e" }
			return true
		}
		return holdsCertificate(fingerprint, bytes)
	}

	/**
	 * The certificate [fingerprint] names, read from its file, or what is wrong with that file: the file
	 * system reports it missing, it cannot be read now, or it does not hold that certificate.
	 */
	private fun storedCertificate(fingerprint: String): Either<String, ByteArray> {
		val file = certFile(fingerprint).toAbsolutePath()
		val failure = try {
			val bytes = file.readBytes()
			if (certFingerprint(bytes) == fingerprint) return bytes.right()
			"does not hold the certificate it is named after"
		} catch (e: IOException) {
			e.failureDetails()
		}
		return "$file: $failure".left()
	}

	/**
	 * Whether [bytes], read from the certificate file [fingerprint] names, hold that certificate,
	 * with a warning when they do not.
	 */
	private fun holdsCertificate(fingerprint: String, bytes: ByteArray): Boolean {
		val intact = certFingerprint(bytes) == fingerprint
		if (!intact) logger.warn { "Trust file for $fingerprint fails its own checksum" }
		return intact
	}

	/**
	 * The key this scope's references are stored under in the index.
	 */
	private fun TrustScope.key(): String = when (this) {
		TrustScope.Global -> GLOBAL_KEY
		is TrustScope.Profile -> "profile:$name"
	}

	/**
	 * The error for a [fingerprint] that [scope] does not reference.
	 */
	private fun notFound(fingerprint: String, scope: TrustScope): Either<TrustStoreError, Nothing> =
		TrustStoreError.notFoundInScope(fingerprint, scope).left()

	/**
	 * The error for an operation that [e] cut short.
	 */
	private fun fail(e: Exception): Either<TrustStoreError, Nothing> = operationFailed(e).left()

	/**
	 * The error for a change or another operation that [e] cut short.
	 */
	private fun operationFailed(e: Exception): TrustStoreError =
		TrustStoreError.operationFailed(details = e.failureDetails(), cause = e)

	/**
	 * The certificate an index [entry] and a scope's [type] for it describe.
	 */
	private fun toReadModel(
		fingerprint: String,
		entry: CertEntry,
		type: TrustedCertificateType,
	): TrustedCertificate = TrustedCertificate(
		fingerprint = fingerprint,
		subjectDN = entry.subjectDN,
		notBefore = Instant.fromEpochMilliseconds(entry.notBefore),
		notAfter = Instant.fromEpochMilliseconds(entry.notAfter),
		type = type,
	)

	/**
	 * The index as it is on the disk now, for an operation that only reads it, or an empty one when there is
	 * no index file. The first index this instance finds also has the certificate files no entry names
	 * deleted, unless a change is under way here or in another process, which the next operation then does.
	 */
	private fun currentIndex(): OperationResult<TrustStoreIndex> = readIndex().map { stored ->
		if (stored != null && !strayFilesHandled && mutex.tryLock()) {
			try {
				lock.tryAcquire()?.use { hold ->
					readIndex().getOrNull()?.let { deleteStrayFilesOnce(it, hold) }
				}
			} finally {
				mutex.unlock()
			}
		}
		stored ?: TrustStoreIndex()
	}

	/**
	 * Read and decode the index file, refusing one in a format version other than
	 * [TrustStoreIndex.CURRENT_VERSION], or give `null` when the file system reports that there is
	 * no such file. A file whose existence cannot be told, as one in a directory this user may not
	 * search, is one that cannot be read, not a missing one. The warning of a file that cannot be read
	 * is one line, without a stack trace, as every operation reads the file again and gives it again.
	 */
	private fun readIndex(): OperationResult<TrustStoreIndex?> {
		val file = trustDir.resolve(INDEX_FILE)
		val path = file.toAbsolutePath().toString()
		val index = try {
			cbor.decodeFromByteArray(TrustStoreIndex.serializer(), file.readBytes())
		} catch (_: NoSuchFileException) {
			return null.right()
		} catch (e: Exception) {
			logger.warn { "Could not read trust index $file; leaving the trust store as it is: $e" }
			return TrustStoreError.indexUnreadable(path, details = e.failureDetails(), cause = e).left()
		}
		if (index.version != TrustStoreIndex.CURRENT_VERSION) {
			logger.warn { "Trust index $file is in format version ${index.version}; leaving the trust store as it is" }
			return TrustStoreError.indexUnreadable(
				path,
				details = "Format version ${index.version}; this build reads version ${TrustStoreIndex.CURRENT_VERSION}",
			).left()
		}
		return index.right()
	}

	/**
	 * Delete the certificate files in the directory that no entry of [index] names, once in the life of this
	 * instance and only under an exclusive [hold]: without one, such a file may be a certificate that another
	 * process is adding, whose entry is not written yet.
	 */
	private fun deleteStrayFilesOnce(index: TrustStoreIndex, hold: InterProcessLock.Hold) {
		if (strayFilesHandled) return
		strayFilesHandled = true
		if (!hold.exclusive) return
		runCatching {
			trustDir.listDirectoryEntries("*.der").forEach { file ->
				if (file.name.removeSuffix(".der") !in index.certs) {
					logger.warn { "Deleting orphan trust file ${file.name}" }
					file.deleteIfExists()
				}
			}
		}.onFailure { logger.warn(it) { "Failed to scan for orphan trust files" } }
	}

	/**
	 * Write [index] without the certificates that no scope references any more, and then delete their files.
	 * The index comes first: a change that is cut short in between leaves a file no entry names, which is
	 * deleted later, rather than an entry without its file, which would keep its scope from being resolved.
	 */
	private fun persistReferenced(index: TrustStoreIndex) {
		val referenced = index.scopes.values.flatten().mapTo(mutableSetOf()) { it.fingerprint }
		val unreferenced = index.certs.keys - referenced
		persist(index.copy(certs = index.certs - unreferenced))
		unreferenced.forEach { fingerprint ->
			runCatching { certFile(fingerprint).deleteIfExists() }
				.onFailure { logger.warn(it) { "Failed to delete unreferenced trust file $fingerprint" } }
		}
	}

	/**
	 * Replace the index file with [index].
	 */
	private fun persist(index: TrustStoreIndex): Unit =
		replaceFile(trustDir.resolve(INDEX_FILE), cbor.encodeToByteArray(TrustStoreIndex.serializer(), index))

	/**
	 * Replace or create [file] with [bytes] in one step, through a temporary file beside it that is forced to
	 * disk and moved over it, so that a reader in any process finds what the file held or [bytes]. Windows
	 * refuses to replace a file that another program has just opened, so the move is tried again for a moment.
	 */
	private fun replaceFile(file: Path, bytes: ByteArray) {
		prepareDirectory()
		val replacement = createTempFile(trustDir, ".${file.name}.", ".tmp")
		try {
			FileChannel.open(replacement, StandardOpenOption.WRITE).use { it.writeFully(bytes, sync = true) }
			restrictFilePermissions(replacement)
			if (!movedWithin(MOVE_ATTEMPTS) { move(replacement, file) }) move(replacement, file)
		} finally {
			replacement.deleteIfExists()
		}
	}

	/**
	 * Create the directory when it does not exist yet, and keep it to its owner.
	 */
	private fun prepareDirectory() {
		trustDir.createDirectories()
		restrictDirPermissions(trustDir)
	}

	/**
	 * Restrict the file at [path] to owner-read and owner-write (POSIX 600); ignored where the file
	 * system has no POSIX permissions.
	 */
	private fun restrictFilePermissions(path: Path) {
		try {
			path.setPosixFilePermissions(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
		} catch (_: UnsupportedOperationException) {
		}
	}

	/**
	 * Restrict the directory at [path] to its owner (POSIX 700); ignored where the file system has
	 * no POSIX permissions.
	 */
	private fun restrictDirPermissions(path: Path) {
		try {
			path.setPosixFilePermissions(
				setOf(
					PosixFilePermission.OWNER_READ,
					PosixFilePermission.OWNER_WRITE,
					PosixFilePermission.OWNER_EXECUTE,
				),
			)
		} catch (_: UnsupportedOperationException) {
		}
	}

	companion object {
		private const val INDEX_FILE = "contents.cbor"
		private const val LOCK_FILE = "contents.lock"

		/** How often a new file is moved into place before the last refusal counts, some 20 ms apart. */
		private const val MOVE_ATTEMPTS = 30

		/** How often [resolveReadable] looks at the store while a certificate cannot be read and the index changes. */
		private const val MAX_LOOKS = 5

		private const val GLOBAL_KEY = "global"

		/**
		 * The default trust directory: `trusted-certs/` beside the app config file.
		 */
		fun defaultTrustDir(): Path =
			FileConfigRepository.getDefaultConfigPath().parent!!.resolve("trusted-certs")
	}
}

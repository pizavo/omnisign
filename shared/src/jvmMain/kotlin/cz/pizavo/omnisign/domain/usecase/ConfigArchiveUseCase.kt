package cz.pizavo.omnisign.domain.usecase

import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.archive.TrustArchiveEntry
import cz.pizavo.omnisign.data.archive.TrustArchiveManifest
import cz.pizavo.omnisign.data.serializer.decodeDocument
import cz.pizavo.omnisign.data.serializer.withoutByteOrderMark
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.UnreadableTrustedCertificate
import cz.pizavo.omnisign.domain.port.ConfigArchivePort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.repository.ownedProfileScopeNames
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Packs and unpacks configuration **export archives** — a ZIP that pairs the serialized
 * configuration with the directly-trusted certificates it depends on, which no longer live inside
 * the config text but in the [TrustStore].
 *
 * The archive layout is stable regardless of what it contains:
 * - `config.<ext>` — the exported app / global / profile in the chosen JSON / XML / YAML text.
 * - `trusted-certs/<fingerprint>.der` — one canonical DER per distinct referenced certificate.
 * - `trust-manifest.json` — the scope → `{fingerprint, type}` map, so an import can replay
 *   [TrustStore.add] per reference.
 *
 * An archive is always emitted, even when no certificate is referenced, so the outer container is a
 * stable contract, and an import refuses one without the manifest, as [readManifest] explains, and one
 * whose manifest a newer OmniSign wrote in a newer format, as [checkManifestVersion] explains. On
 * import the certificate bytes are re-added through [TrustStore.add], whose content-addressed dedup
 * absorbs anything already present, and the certificates the imported scopes held besides are then
 * removed, so that an import replaces their trust, as [keepOnly] describes.
 * Entries are sorted and given a fixed timestamp, so two exports of identical state that the same JDK
 * writes are byte-for-byte identical, whatever the machine's time zone.
 *
 * This wraps the platform-agnostic [ExportImportConfigUseCase] (config text only) with the
 * JVM-only ZIP and trust-store handling.
 *
 * @property configRepository Used to enumerate the profile scopes for a full-application export.
 * @property exportImport Serializes / deserializes the configuration text inside the archive.
 * @property trustStore Source and destination of the bundled trust material.
 */
class ConfigArchiveUseCase(
	private val configRepository: ConfigRepository,
	private val exportImport: ExportImportConfigUseCase,
	private val trustStore: TrustStore,
) : ConfigArchivePort {
	/**
	 * Build the full-configuration archive in the default JSON format ([ConfigArchivePort]).
	 */
	override suspend fun exportFullConfig(): OperationResult<ByteArray> = exportApp(ConfigFormat.JSON)

	/**
	 * Replace the entire configuration from a full-configuration [archive] ([ConfigArchivePort]).
	 */
	override suspend fun importFullConfig(archive: ByteArray): OperationResult<Unit> = importApp(archive)

	/**
	 * Export the full application configuration (global + every profile) and the trust material of
	 * all of their scopes as an archive.
	 *
	 * A profile's scopes are those [ownedProfileScopeNames] gives: that of its key and that of its
	 * name, which differ for a profile kept under another key than its name. Both are listed, so that
	 * [importApp], which replaces the trust of every scope, keeps both.
	 */
	suspend fun exportApp(format: ConfigFormat): OperationResult<ByteArray> {
		val configText = exportImport.exportApp(format).getOrElse { return it.left() }
		val config = configRepository.loadConfig().getOrElse { return it.left() }
		val scopes = listOf(TrustScope.Global) +
			config.profiles.ownedProfileScopeNames().map { TrustScope.Profile(it) }
		return buildArchive(format, configText, scopes)
	}

	/**
	 * Export the global configuration section and the global trust scope as an archive.
	 */
	suspend fun exportGlobal(format: ConfigFormat): OperationResult<ByteArray> {
		val configText = exportImport.exportGlobal(format).getOrElse { return it.left() }
		return buildArchive(format, configText, listOf(TrustScope.Global))
	}

	/**
	 * Export a single named profile and the trust material of its scopes as an archive.
	 *
	 * A profile the configuration keeps under another key than its name has two scopes, as [exportApp]
	 * describes, and both are exported. The manifest lists their certificates under the name the exported
	 * profile carries, which [importProfile] finds them by. A certificate both scopes hold gets the role
	 * that the scope of the name gives it, as that is the scope signing reads.
	 */
	suspend fun exportProfile(profileName: String, format: ConfigFormat): OperationResult<ByteArray> {
		val configText = exportImport.exportProfile(profileName, format).getOrElse { return it.left() }
		val config = configRepository.loadConfig().getOrElse { return it.left() }
		val ownName = config.profiles[profileName]?.name ?: profileName
		val scopes = listOf(ownName, profileName).distinct().map { TrustScope.Profile(it) }
		return buildArchive(format, configText, scopes) { TrustScope.Profile(ownName) }
	}

	/**
	 * Import a full-application archive: replace the configuration, then replace the trust of every
	 * scope with the archive's.
	 *
	 * The archive's certificates are restored into the [TrustStore], and then every certificate the
	 * store holds that neither the archive nor the configuration put there, as a certificate it
	 * carries inline, is removed, as [keepOnly] describes.
	 *
	 * The archive is checked before anything is changed. One that holds the global settings or a
	 * profile instead of a full configuration, or no configuration, is refused, because
	 * [ExportImportConfigUseCase.importApp] refuses its configuration, and so is one whose manifest is
	 * of a newer format, as [checkManifestVersion] checks before anything else, and one that holds no
	 * manifest, or whose manifest or a certificate it lists cannot be read, as [readTrust] checks
	 * first. Only a failure to store
	 * a certificate, to drop the trust scope of a profile the import leaves out, as
	 * [ExportImportConfigUseCase.importApp] does, or to remove a certificate the archive replaces can
	 * leave the import half done, with the configuration already saved; the certificates the store
	 * held are removed last, so such a failure leaves them beside those the import restored.
	 */
	suspend fun importApp(archive: ByteArray): OperationResult<Unit> {
		val entries = readZip(archive).getOrElse { return it.left() }
		checkManifestVersion(entries).getOrElse { return it.left() }
		val (configText, format) = readConfigEntry(entries).getOrElse { return it.left() }
		val certificates = readTrust(entries) { true }.getOrElse { return it.left() }
		val moved = exportImport.importAppMovingTrust(configText, format).getOrElse { return it.left() }
		val restored = restoreTrust(certificates) { parseScope(it) }.getOrElse { return it.left() }
		val scopes = trustStore.scopes().getOrElse { return it.left() }
		return keepOnly(scopes, moved + restored)
	}

	/**
	 * Import a global archive: replace the global section, then replace the trust of the global
	 * scope with the archive's, as [importApp] replaces that of every scope.
	 *
	 * Only the manifest's global entries are restored; a profile's certificates belong to an import
	 * of that profile, and the profiles' scopes are left as they are. The archive is checked before
	 * anything is changed, as [importApp] describes, and one that holds a full configuration or a
	 * profile instead of the global settings is refused.
	 */
	suspend fun importGlobal(archive: ByteArray): OperationResult<Unit> {
		val entries = readZip(archive).getOrElse { return it.left() }
		checkManifestVersion(entries).getOrElse { return it.left() }
		val (configText, format) = readConfigEntry(entries).getOrElse { return it.left() }
		val certificates = readTrust(entries) { it == GLOBAL_SCOPE }.getOrElse { return it.left() }
		val moved = exportImport.importGlobalMovingTrust(configText, format).getOrElse { return it.left() }
		val restored = restoreTrust(certificates) { TrustScope.Global }.getOrElse { return it.left() }
		return keepOnly(listOf(TrustScope.Global), moved + restored)
	}

	/**
	 * Import a profile archive: upsert the profile (optionally renamed via [overrideName]), then
	 * replace the trust of the scope of the name it is saved under with the archive's, as
	 * [importApp] replaces that of every scope.
	 *
	 * Only the manifest's entries for the profile the archive's configuration holds are restored,
	 * found by the name that configuration gives it, not by [overrideName]; the global certificates
	 * belong to an import of the global settings, and another profile's to an import of that
	 * profile, so their scopes are left as they are. The archive is checked before anything is
	 * changed, as [importApp] describes, and one that holds a full configuration or the global
	 * settings instead of a profile is refused.
	 *
	 * @return The name the profile was saved under.
	 */
	suspend fun importProfile(archive: ByteArray, overrideName: String? = null): OperationResult<String> {
		val entries = readZip(archive).getOrElse { return it.left() }
		checkManifestVersion(entries).getOrElse { return it.left() }
		val (configText, format) = readConfigEntry(entries).getOrElse { return it.left() }
		val profile = exportImport.readProfile(configText, format).getOrElse { return it.left() }
		val ownScope = scopeKey(TrustScope.Profile(profile.name))
		val certificates = readTrust(entries) { it == ownScope }.getOrElse { return it.left() }
		val (savedName, moved) = exportImport.saveProfileMovingTrust(profile, overrideName)
			.getOrElse { return it.left() }
		val scope = TrustScope.Profile(savedName)
		val restored = restoreTrust(certificates) { scope }.getOrElse { return it.left() }
		keepOnly(listOf(scope), moved + restored).getOrElse { return it.left() }
		return savedName.right()
	}

	/**
	 * Assemble the ZIP for [configText] plus the trust material referenced by [scopes].
	 *
	 * Per-scope membership and type come from [TrustStore.list]; the canonical DER for each
	 * referenced fingerprint is sourced from [TrustStore.resolveReadable] (whose union covers every
	 * referenced certificate). Certificates whose stored copy cannot be read stop the export with
	 * [TrustStoreError.certificatesUnreadable], which names them as every other operation does, so that no
	 * archive is written without them. One that is gone by then, as when another process has just removed it,
	 * stops it with [ConfigurationError.missingCertificateBytes]. The manifest lists each scope's certificates
	 * under the scope [listedAs] gives for it, the scope itself unless an export says otherwise. Of two scopes
	 * listed as one that hold the same certificate, the first in [scopes] gives its type.
	 */
	private suspend fun buildArchive(
		format: ConfigFormat,
		configText: String,
		scopes: List<TrustScope>,
		listedAs: (TrustScope) -> TrustScope = { it },
	): OperationResult<ByteArray> {
		val manifestEntries = mutableListOf<TrustArchiveEntry>()
		val derByFingerprint = mutableMapOf<String, ByteArray>()
		val unreadable = mutableMapOf<String, UnreadableTrustedCertificate>()
		for (scope in scopes) {
			trustStore.list(scope).getOrElse { return it.left() }
				.forEach { manifestEntries += TrustArchiveEntry(scopeKey(listedAs(scope)), it.fingerprint, it.type) }
			val trust = trustStore.resolveReadable(scope).getOrElse { return it.left() }
			trust.anchors.forEach { derByFingerprint.putIfAbsent(it.fingerprint, it.der) }
			trust.unreadable.forEach { unreadable.putIfAbsent(it.fingerprint, it) }
		}

		val files = sortedMapOf<String, ByteArray>()
		files["config.${format.extension}"] = configText.encodeToByteArray()
		val sortedEntries = manifestEntries.distinctBy { it.scope to it.fingerprint }
			.sortedWith(compareBy({ it.scope }, { it.fingerprint }))
		files[MANIFEST_ENTRY] = json.encodeToString(
			TrustArchiveManifest.serializer(),
			TrustArchiveManifest(entries = sortedEntries),
		).encodeToByteArray()
		val fingerprints = sortedEntries.map { it.fingerprint }.toSortedSet()
		val lacking = fingerprints.filter { it !in derByFingerprint }.mapNotNull { unreadable[it] }
		if (lacking.isNotEmpty()) return TrustStoreError.certificatesUnreadable(lacking).left()
		for (fingerprint in fingerprints) {
			val der = derByFingerprint[fingerprint]
				?: return ConfigurationError.missingCertificateBytes(fingerprint).left()
			files["$TRUSTED_CERTS_DIR/$fingerprint.der"] = der
		}
		return writeZip(files).right()
	}

	/**
	 * The certificates the manifest lists under the scope keys [accept] takes, each checked to be in
	 * the archive and to parse, so that an archive whose trust material is missing or broken is refused
	 * before an import changes anything.
	 */
	private suspend fun readTrust(
		entries: Map<String, ByteArray>,
		accept: (String) -> Boolean,
	): OperationResult<List<ArchivedCertificate>> {
		val manifest = readManifest(entries).getOrElse { return it.left() }
		return manifest.entries.filter { accept(it.scope) }.map { entry ->
			val der = entries["$TRUSTED_CERTS_DIR/${entry.fingerprint}.der"]
				?: return ConfigurationError.missingDerEntry(entry.fingerprint).left()
			trustStore.inspect(der).getOrElse { return it.left() }
			ArchivedCertificate(entry.scope, der, entry.type)
		}.right()
	}

	/**
	 * Re-add [certificates] to the [TrustStore], each into the scope [scopeOf] maps its scope key to.
	 *
	 * @return The scope and the fingerprint the store gives each certificate, or the error of the first
	 *   the store did not take, with those before it restored.
	 */
	private suspend fun restoreTrust(
		certificates: List<ArchivedCertificate>,
		scopeOf: (String) -> TrustScope,
	): OperationResult<Set<Pair<TrustScope, String>>> {
		val restored = mutableSetOf<Pair<TrustScope, String>>()
		for (certificate in certificates) {
			val scope = scopeOf(certificate.scopeKey)
			val stored = trustStore.add(scope, certificate.der, certificate.type, source = ARCHIVE_SOURCE)
				.getOrElse { return it.left() }
			restored += scope to stored.fingerprint
		}
		return restored.right()
	}

	/**
	 * Remove from each of [scopes] every certificate that [kept] does not pair with it, so that the
	 * certificates an import put there replace those the scope held.
	 *
	 * An import calls it last, once the configuration is saved and every certificate restored, so that
	 * a failure before it leaves the certificates the scopes held beside the new ones instead of losing
	 * them. A failure while it removes them returns the error, with those before it removed.
	 */
	private suspend fun keepOnly(
		scopes: Collection<TrustScope>,
		kept: Set<Pair<TrustScope, String>>,
	): OperationResult<Unit> {
		for (scope in scopes) {
			val replaced = trustStore.list(scope).getOrElse { return it.left() }
				.filter { (scope to it.fingerprint) !in kept }
			for (certificate in replaced) {
				trustStore.remove(scope, certificate.fingerprint).getOrElse { return it.left() }
			}
		}
		return Unit.right()
	}

	/**
	 * Locate the single `config.<ext>` entry and resolve its [ConfigFormat] from the extension.
	 */
	private fun readConfigEntry(entries: Map<String, ByteArray>): OperationResult<Pair<String, ConfigFormat>> {
		val configEntry = entries.entries.firstOrNull { it.key.substringAfterLast('/').startsWith("config.") }
			?: return ConfigurationError.archiveMissingConfigEntry().left()
		val format = ConfigFormat.fromExtension(configEntry.key.substringAfterLast('.'))
			?: return ConfigurationError.archiveUnrecognizedFormat(configEntry.key).left()
		return (configEntry.value.decodeToString() to format).right()
	}

	/**
	 * Refuse an archive whose manifest is of a newer format than [TrustArchiveManifest.CURRENT_VERSION],
	 * which only a newer OmniSign writes, before an import reads anything else of it.
	 *
	 * Only the manifest's version is read here, so that a newer format is named as such even where this
	 * build could not read the rest of the manifest or of the configuration. A manifest that is missing,
	 * cannot be read or names no version is left to [readManifest]; one without a version, as builds
	 * before the version was written made, is of version 1.
	 */
	private fun checkManifestVersion(entries: Map<String, ByteArray>): OperationResult<Unit> {
		val version = entries[MANIFEST_ENTRY]?.let { manifestVersion(it) }
		return if (version != null && version > TrustArchiveManifest.CURRENT_VERSION) {
			ConfigurationError.archiveNewerVersion(version.toString()).left()
		} else {
			Unit.right()
		}
	}

	/** The whole-number version the manifest [bytes] name, or `null` when they name none or are not JSON. */
	private fun manifestVersion(bytes: ByteArray): Long? = try {
		val manifest = json.parseToJsonElement(bytes.decodeToString().withoutByteOrderMark()) as? JsonObject
		(manifest?.get(MANIFEST_VERSION_FIELD) as? JsonPrimitive)?.longOrNull
	} catch (_: SerializationException) {
		null
	}

	/**
	 * Parse [MANIFEST_ENTRY] from [entries].
	 *
	 * An archive without it is refused rather than read as one that holds no certificates. Every
	 * export writes it, an empty one when no certificate is trusted, so it is missing only from an
	 * archive that is damaged or that OmniSign did not write, and an import, which replaces the trust
	 * of what it imports, would otherwise remove every certificate there.
	 */
	private fun readManifest(entries: Map<String, ByteArray>): OperationResult<TrustArchiveManifest> {
		val bytes = entries[MANIFEST_ENTRY] ?: return ConfigurationError.archiveMissingManifest().left()
		return try {
			val text = bytes.decodeToString().withoutByteOrderMark()
			json.decodeDocument(TrustArchiveManifest.serializer(), text).right()
		} catch (e: SerializationException) {
			ConfigurationError.archiveCorruptManifest(details = e.message).left()
		}
	}

	/**
	 * Read every non-directory ZIP entry into a name → bytes map.
	 *
	 * An archive that unpacks to more than [MAX_UNPACKED_MIB] MiB is refused as soon as it does, so
	 * that a small archive that inflates without end cannot exhaust the memory. So is an archive with
	 * an entry name that is not valid UTF-8, which the ZIP reader reports as a
	 * [java.util.zip.ZipException], an [IOException].
	 */
	private fun readZip(archive: ByteArray): OperationResult<Map<String, ByteArray>> {
		val result = LinkedHashMap<String, ByteArray>()
		var unpacked = 0
		try {
			ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
				var entry = zip.nextEntry
				while (entry != null) {
					if (!entry.isDirectory) {
						val bytes = zip.readNBytes(MAX_UNPACKED_BYTES - unpacked + 1)
						unpacked += bytes.size
						if (unpacked > MAX_UNPACKED_BYTES) {
							return ConfigurationError.archiveUnreadable(
								details = "The archive unpacks to more than $MAX_UNPACKED_MIB MiB",
							).left()
						}
						result[entry.name] = bytes
					}
					entry = zip.nextEntry
				}
			}
		} catch (e: IOException) {
			return ConfigurationError.archiveUnreadable(details = e.message).left()
		}
		return result.right()
	}

	/**
	 * Write [files] (already sorted by name) into a deterministic ZIP: fixed entry timestamps and a
	 * stable order, so identical state produces byte-identical archives whatever the time zone of the
	 * machine that writes them.
	 */
	private fun writeZip(files: Map<String, ByteArray>): ByteArray {
		val buffer = ByteArrayOutputStream()
		ZipOutputStream(buffer).use { zip ->
			for ((name, bytes) in files) {
				zip.putNextEntry(ZipEntry(name).apply { timeLocal = FIXED_ENTRY_TIME.toJavaLocalDateTime() })
				zip.write(bytes)
				zip.closeEntry()
			}
		}
		return buffer.toByteArray()
	}

	/**
	 * Encode a [TrustScope] as a manifest scope key.
	 */
	private fun scopeKey(scope: TrustScope): String = when (scope) {
		is TrustScope.Global -> GLOBAL_SCOPE
		is TrustScope.Profile -> "$PROFILE_SCOPE_PREFIX${scope.name}"
	}

	/**
	 * Decode a manifest scope key back into a [TrustScope].
	 */
	private fun parseScope(key: String): TrustScope =
		if (key == GLOBAL_SCOPE) TrustScope.Global
		else TrustScope.Profile(key.removePrefix(PROFILE_SCOPE_PREFIX))

	/**
	 * A certificate an archive's manifest lists, read from the archive and checked to parse.
	 *
	 * @property scopeKey The manifest scope key the certificate was exported under.
	 * @property der The certificate's DER bytes.
	 * @property type The trust role the certificate had in that scope.
	 */
	private class ArchivedCertificate(val scopeKey: String, val der: ByteArray, val type: TrustedCertificateType)

	companion object {
		/**
		 * Magic-byte sniff for the local-file-header of a ZIP (`PK`), so a caller can
		 * route a legacy plain-text export to the text importer instead of this archive importer.
		 */
		fun isArchive(bytes: ByteArray): Boolean =
			bytes.size >= 4 &&
				bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
				bytes[2] == 3.toByte() && bytes[3] == 4.toByte()

		/** Archive entry holding the scope → `{fingerprint, type}` manifest. */
		private const val MANIFEST_ENTRY = "trust-manifest.json"

		/** The manifest's field that holds its format version, [TrustArchiveManifest.version]. */
		private const val MANIFEST_VERSION_FIELD = "version"

		/** Archive directory holding the content-addressed DER files. */
		private const val TRUSTED_CERTS_DIR = "trusted-certs"

		/** Manifest scope key for the global scope. */
		private const val GLOBAL_SCOPE = "global"

		/** Manifest scope key prefix for a profile scope. */
		private const val PROFILE_SCOPE_PREFIX = "profile:"

		/** Provenance recorded in the trust-store index for certificates restored from an archive. */
		private const val ARCHIVE_SOURCE = "archive"

		/**
		 * Fixed ZIP entry timestamp for reproducible archives: 2000-01-01 00:00, written as an MS-DOS
		 * date and time, which carry no time zone, so that the bytes do not depend on the machine's
		 * time zone.
		 */
		private val FIXED_ENTRY_TIME = LocalDateTime(2000, 1, 1, 0, 0)

		/** How many mebibytes an archive may unpack to before an import refuses it. */
		private const val MAX_UNPACKED_MIB = 64

		/** How many bytes an archive may unpack to before an import refuses it. */
		private const val MAX_UNPACKED_BYTES = MAX_UNPACKED_MIB * 1024 * 1024

		/**
		 * Pretty-printed JSON for the human-inspectable manifest. The error for one that cannot be read, which
		 * [decodeDocument] words, repeats none of the fingerprints and profile names it lists.
		 */
		@OptIn(ExperimentalSerializationApi::class)
		private val json = Json {
			prettyPrint = true
			exceptionsWithDebugInfo = false
		}
	}
}

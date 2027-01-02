package cz.pizavo.omnisign.domain.usecase

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.data.repository.readConfigText
import cz.pizavo.omnisign.data.serializer.decodeDocument
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path
import kotlin.io.encoding.Base64
import kotlin.io.path.exists

private val logger = KotlinLogging.logger {}

/**
 * One-shot startup migration of legacy inline trusted certificates into the [TrustStore].
 *
 * Earlier versions stored directly-trusted certificates as Base64-encoded DER inside the
 * configuration's `validation.trustedCertificates`, globally and per profile. That field is now a
 * declarative reference list ([cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef]) and
 * the certificate material lives in the [TrustStore]. Because the live schema no longer carries the
 * bytes, this use case reads any remaining inline entries straight from the on-disk config JSON,
 * imports them into the store, and then clears the inline lists from the configuration.
 *
 * It is idempotent and cheap to run on every startup: once the file holds no inline entries it only
 * parses the file and returns. When it holds some, they are read again in the change of the configuration
 * that clears them ([ConfigRepository.changeConfig]), and moved again when they are no longer the same, so
 * that no list is cleared that another program has just put a certificate in. Each certificate is migrated
 * independently — one whose Base64 cannot be decoded, or which the store rejects as not a certificate, is
 * logged and skipped. When the store cannot take a certificate for any other reason, as when its index
 * cannot be read, the migration stops and leaves the inline lists in the configuration, so that no
 * certificate is lost and the next run tries again. The store deduplicates by fingerprint, so a re-run
 * after a failed save or a stopped migration is safe.
 *
 * @property configRepository Changes the live configuration to clear the inline lists.
 * @property trustStore Destination store the inline certificates are imported into.
 * @property configPath On-disk config file read for the legacy inline bytes; defaults to the
 *   desktop/CLI config location.
 */
class MigrateTrustedCertificatesUseCase(
	private val configRepository: ConfigRepository,
	private val trustStore: TrustStore,
	private val configPath: Path = FileConfigRepository.getDefaultConfigPath(),
) {
	/**
	 * Migrate every inline trusted certificate found in the on-disk config into the [TrustStore]
	 * and clear the inline lists from the saved configuration.
	 *
	 * @return The number of certificates moved into the store; the [TrustStoreError] that stopped
	 *   the migration, with the inline lists left in the configuration; or a
	 *   [cz.pizavo.omnisign.domain.model.error.ConfigurationError] if persisting the cleared
	 *   configuration fails.
	 */
	suspend operator fun invoke(): OperationResult<Int> {
		val inline = readLegacyInlineCerts()
		if (inline.isEmpty()) return 0.right()
		var migrated = moveToTrustStore(inline).getOrElse { return it.left() }
		return configRepository.changeConfig { config ->
			val current = readLegacyInlineCerts()
			if (current != inline) migrated = moveToTrustStore(current).getOrElse { return@changeConfig it.left() }
			withoutInlineCerts(config).right()
		}.map { migrated }
	}

	/**
	 * Add the certificates of [inlineByScope] to the [TrustStore], each to its scope, skipping those that are no
	 * certificates.
	 *
	 * @return The number of certificates the store took, or the error of one that it could not take.
	 */
	private suspend fun moveToTrustStore(inlineByScope: Map<TrustScope, List<LegacyInlineCert>>): OperationResult<Int> {
		var migrated = 0
		for ((scope, certs) in inlineByScope) {
			for (cert in certs) {
				val der = runCatching { INLINE_BASE64.decode(cert.base64) }.getOrElse {
					logger.warn(it) { "Skipping legacy trusted certificate '${cert.name}' in $scope: invalid Base64" }
					continue
				}
				when (val added = trustStore.add(scope, der, cert.type, source = MIGRATION_SOURCE)) {
					is Either.Right -> {
						migrated++
						logger.info { "Migrated legacy trusted certificate '${cert.name}' into the trust store ($scope)" }
					}

					is Either.Left -> {
						val error = added.value
						if (error !is TrustStoreError.ParseFailed) {
							logger.warn {
								"Stopping the migration of legacy trusted certificates, which stay in the configuration: " +
									"'${cert.name}' in $scope could not be stored: ${error.message}"
							}
							return error.left()
						}
						logger.warn { "Skipping legacy trusted certificate '${cert.name}' in $scope: ${error.message}" }
					}
				}
			}
		}

		return migrated.right()
	}

	/**
	 * Parse [configPath] and extract the legacy inline certificates per scope, tolerating a missing
	 * or unparseable file (treated as nothing to migrate).
	 *
	 * The file is read as [FileConfigRepository] reads it, without a leading byte order mark: a file
	 * the repository loads and saves, dropping the inline bytes, must never be one this skips.
	 */
	private fun readLegacyInlineCerts(): Map<TrustScope, List<LegacyInlineCert>> {
		if (!configPath.exists()) return emptyMap()
		val root = runCatching {
			JSON.decodeDocument(JsonElement.serializer(), configPath.readConfigText()) as? JsonObject
		}.getOrElse {
			logger.warn(it) { "Could not parse $configPath for legacy trusted-certificate migration; skipping" }
			null
		} ?: return emptyMap()

		val result = LinkedHashMap<TrustScope, List<LegacyInlineCert>>()
		extractCerts((root["global"] as? JsonObject)?.get("validation") as? JsonObject)
			.takeIf { it.isNotEmpty() }?.let { result[TrustScope.Global] = it }
		(root["profiles"] as? JsonObject)?.forEach { (name, profile) ->
			extractCerts((profile as? JsonObject)?.get("validation") as? JsonObject)
				.takeIf { it.isNotEmpty() }?.let { result[TrustScope.Profile(name)] = it }
		}
		return result
	}

	/**
	 * Read the legacy `trustedCertificates` array out of a `validation` object, keeping only
	 * entries that carry a Base64 cert and a recognized type.
	 */
	private fun extractCerts(validation: JsonObject?): List<LegacyInlineCert> =
		(validation?.get("trustedCertificates") as? JsonArray).orEmpty().mapNotNull { element ->
			val obj = element as? JsonObject ?: return@mapNotNull null
			val base64 = (obj["certificateBase64"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
			val typeName = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
			val type = runCatching { TrustedCertificateType.valueOf(typeName) }.getOrNull() ?: return@mapNotNull null
			val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: "<unnamed>"
			LegacyInlineCert(name, type, base64)
		}

	/**
	 * [config] with its `trustedCertificates` lists (global and every profile) cleared, and the rest of it
	 * untouched.
	 */
	private fun withoutInlineCerts(config: AppConfig): AppConfig =
		config.copy(
			global = config.global.copy(
				validation = config.global.validation.copy(trustedCertificates = emptyList()),
			),
			profiles = config.profiles.mapValues { (_, profile) ->
				val validation = profile.validation ?: return@mapValues profile
				profile.copy(validation = validation.copy(trustedCertificates = emptyList()))
			},
		)

	/**
	 * A single legacy inline certificate read from the on-disk config.
	 */
	private data class LegacyInlineCert(
		val name: String,
		val type: TrustedCertificateType,
		val base64: String,
	)

	companion object {
		/**
		 * Provenance recorded in the trust-store index for certificates moved from inline config.
		 */
		private const val MIGRATION_SOURCE = "inline"

		/**
		 * The parser of the config file, which is read through [decodeDocument]: its errors, which the log keeps,
		 * repeat nothing of the file, whose URLs may hold credentials.
		 */
		@OptIn(ExperimentalSerializationApi::class)
		private val JSON = Json { exceptionsWithDebugInfo = false }

		/** The decoder of the inline certificates, which reads their Base64 with or without its padding. */
		private val INLINE_BASE64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
	}
}

package cz.pizavo.omnisign.domain.usecase

import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.disabledDefaultError
import cz.pizavo.omnisign.domain.model.config.disabledOverrideError
import cz.pizavo.omnisign.domain.model.config.invalidAlgorithmDateError
import cz.pizavo.omnisign.domain.model.config.isProfileClearingWord
import cz.pizavo.omnisign.domain.model.config.withoutPolicyUpdateDate
import cz.pizavo.omnisign.domain.model.config.withoutPolicyUpdateDates
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.port.ConfigSerializer
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.repository.clearOrphanedProfileScopes
import cz.pizavo.omnisign.domain.repository.ownedProfileScopeNames
import kotlin.io.encoding.Base64

/**
 * Use case for exporting and importing application and profile configurations
 * in a variety of text formats (JSON, XML, YAML).
 *
 * Export operations read from the active configuration and produce a serialized string. When it cannot be
 * read, they fail with the read ([ConfigRepository.loadConfig]): an export of what an operation falls back
 * to, the defaults for example, would replace the user's configuration once it is imported.
 * Import operations deserialize a string and merge the result into the stored configuration, in one change
 * of it ([ConfigRepository.changeConfig]), which nobody else changes meanwhile. What they change in the
 * [TrustStore] before the save belongs to that change.
 *
 * An import that adds or drops a profile keeps the [TrustStore] in step, as [ManageProfileUseCase]
 * does: a profile's directly trusted certificates are kept under a scope keyed by its name alone, so
 * every scope no profile owns is dropped before a profile of a new name is saved, and again once a
 * profile is gone, as [clearOrphanedProfileScopes] describes.
 *
 * The certificates the imported configuration carries inline, in the [TrustedCertificateRef.inline]
 * of a trusted certificate reference, are moved into the [TrustStore], as [inlineCertificates] and
 * [storeInline] describe. An export made before the trust store kept each trusted certificate in the
 * configuration that way, under the name `certificateBase64`, which the serializers read as
 * [TrustedCertificateRef.inline]. The desktop app and the CLI read trust from the store alone, so a
 * certificate left in the configuration would be saved there but trusted nowhere.
 *
 * A timestamp server that names its password by the username alone, as earlier versions did, is saved
 * naming it by the key of its URL and username, unless the stored configuration names that password
 * with the same URL and username already ([withServerInKey]), so that an imported file never decides
 * where a password stored here under a username alone is sent or moved.
 *
 * A policy update date among the algorithm settings of the imported configuration is left out as soon as the text
 * is read, whatever it holds, as neither the CLI nor the desktop app has a setting for it
 * ([withoutPolicyUpdateDates]).
 *
 * @param configRepository Store of the configuration that is exported and imported.
 * @param serializerRegistry Serializers of the supported text formats.
 * @param trustStore Store of the profiles' directly trusted certificates.
 */
class ExportImportConfigUseCase(
	private val configRepository: ConfigRepository,
	private val serializerRegistry: ConfigSerializerRegistry,
	private val trustStore: TrustStore,
) {
	/**
	 * Export the entire application configuration in the given format.
	 *
	 * @param format Target serialization format.
	 * @return Serialized configuration text or an error.
	 */
	suspend fun exportApp(format: ConfigFormat): OperationResult<String> {
		val serializer = serializerRegistry.get(format)
			?: return ConfigurationError.noSerializerForFormat(format.name).left()
		val config = configRepository.loadConfig().getOrElse { return it.left() }
		return serializer.serializeApp(config)
	}
	
	/**
	 * Import and replace the entire application configuration from serialized text.
	 *
	 * Text that holds the global settings or a profile instead, or no configuration, is refused and
	 * nothing is saved, as [ConfigSerializer.deserializeApp] describes. So is a configuration whose
	 * global defaults or a profile's overrides are among the algorithms the same layer disables, as
	 * [disabledDefaultError] and [disabledOverrideError] describe, and one with an algorithm
	 * constraint date that is not in the form `YYYY-MM-DD`, in the global settings or a profile, as
	 * [invalidAlgorithmDateError] describes.
	 *
	 * When the imported configuration names a profile the stored one does not, every trust scope no
	 * profile owns is dropped before it is saved, and when it lacks a stored profile, again after it is
	 * saved, so neither an imported profile nor one created later inherits the certificates of a profile
	 * that is gone. A failure before the save leaves the configuration as it was; one after it returns
	 * the error with the imported configuration saved. A stored configuration that cannot be read fails
	 * the import before any scope is dropped. By the time scopes are dropped after the save, another
	 * program may have created a profile, so the profiles are read again for that.
	 *
	 * The certificates the configuration carries inline are moved into the [TrustStore]: those of the
	 * global settings into the global scope, and those of a profile into the scope of its name, by
	 * which signing and validation look its trust up. Each is read before anything is changed, and one
	 * that cannot be read fails the import, as [inlineCertificates] describes. They are stored after the
	 * scopes no profile owns are dropped, and the configuration is saved without them once they are; a
	 * failure to store one leaves the configuration as it was, with the certificates before it stored.
	 *
	 * A timestamp server password that the global settings or a profile name by the username alone is
	 * named by the key of its server and username instead, unless the stored configuration names it with
	 * the same URL and username already ([withServerInKey]).
	 *
	 * @param text Serialized configuration text.
	 * @param format Format of the supplied text.
	 * @return Unit on success or an error.
	 */
	suspend fun importApp(text: String, format: ConfigFormat): OperationResult<Unit> =
		importAppMovingTrust(text, format).map { }

	/**
	 * Import and replace the entire application configuration from serialized text, as [importApp]
	 * does, for an archive import, which then replaces the trust of every scope.
	 *
	 * @param text Serialized configuration text.
	 * @param format Format of the supplied text.
	 * @return The scope and the fingerprint of each certificate the configuration carried inline and the
	 *   import moved into the [TrustStore], which such an import keeps; or an error.
	 */
	internal suspend fun importAppMovingTrust(
		text: String,
		format: ConfigFormat,
	): OperationResult<Set<Pair<TrustScope, String>>> {
		val serializer = serializerRegistry.get(format)
			?: return ConfigurationError.noSerializerForFormat(format.name).left()
		val config = serializer.deserializeApp(text).getOrElse { return it.left() }.withoutPolicyUpdateDates()
		config.global.disabledDefaultError()?.let { return it.left() }
		config.profiles.values.firstNotNullOfOrNull { it.disabledOverrideError() }?.let { return it.left() }
		config.global.invalidAlgorithmDateError()?.let { return it.left() }
		config.profiles.values.firstNotNullOfOrNull { it.invalidAlgorithmDateError() }?.let { return it.left() }
		val inline = inlineCertificates(config).getOrElse { return it.left() }
		val imported = config.profiles.ownedProfileScopeNames()
		var dropsProfile = false
		var moved = emptySet<Pair<TrustScope, String>>()
		configRepository.changeConfig { current ->
			val stored = current.profiles.ownedProfileScopeNames()
			dropsProfile = !imported.containsAll(stored)
			if (!stored.containsAll(imported)) {
				trustStore.clearOrphanedProfileScopes(stored).getOrElse { return@changeConfig it.left() }
			}
			moved = storeInline(inline).getOrElse { return@changeConfig it.left() }
			config.copy(
				global = config.global.asImportedOver(current),
				profiles = config.profiles.mapValues { (_, profile) -> profile.asImportedOver(current) },
			).right()
		}.getOrElse { return it.left() }
		if (dropsProfile) {
			trustStore.clearOrphanedProfileScopes {
				configRepository.loadConfig().map { it.profiles.ownedProfileScopeNames() }
			}.getOrElse { return it.left() }
		}
		return moved.right()
	}
	
	/**
	 * Export only the global configuration section in the given format.
	 *
	 * @param format Target serialization format.
	 * @return Serialized global configuration text or an error.
	 */
	suspend fun exportGlobal(format: ConfigFormat): OperationResult<String> {
		val serializer = serializerRegistry.get(format)
			?: return ConfigurationError.noSerializerForFormat(format.name).left()
		val config = configRepository.loadConfig().getOrElse { return it.left() }
		return serializer.serializeGlobal(config.global)
	}
	
	/**
	 * Import and replace the global configuration section from serialized text.
	 * All other configuration sections (profiles, renewal jobs, etc.) are preserved.
	 *
	 * Text that holds a full configuration or a profile instead, or no configuration, is refused and
	 * nothing is saved, as [ConfigSerializer.deserializeGlobal] describes. So is a global section
	 * whose default hash or encryption algorithm is among the algorithms it disables, as
	 * [disabledDefaultError] describes, and one with an algorithm constraint date that is not in the
	 * form `YYYY-MM-DD`, as [invalidAlgorithmDateError] describes.
	 *
	 * The certificates the global section carries inline are moved into the global scope of the
	 * [TrustStore], as [importApp] describes: each is read before anything is changed, all are stored
	 * before the section is saved without them, and a failure to store one leaves the configuration as
	 * it was. The timestamp server's password is named by the key of its server and username, unless the
	 * stored configuration names it by the username alone with the same URL and username, as [importApp]
	 * describes. A stored configuration that cannot be read fails the import before a certificate is
	 * stored.
	 *
	 * @param text Serialized global configuration text.
	 * @param format Format of the supplied text.
	 * @return Unit on success or an error.
	 */
	suspend fun importGlobal(text: String, format: ConfigFormat): OperationResult<Unit> =
		importGlobalMovingTrust(text, format).map { }

	/**
	 * Import and replace the global configuration section from serialized text, as [importGlobal]
	 * does, for an archive import, which then replaces the trust of the global scope.
	 *
	 * @param text Serialized global configuration text.
	 * @param format Format of the supplied text.
	 * @return The scope and the fingerprint of each certificate the global section carried inline and
	 *   the import moved into the [TrustStore], which such an import keeps; or an error.
	 */
	internal suspend fun importGlobalMovingTrust(
		text: String,
		format: ConfigFormat,
	): OperationResult<Set<Pair<TrustScope, String>>> {
		val serializer = serializerRegistry.get(format)
			?: return ConfigurationError.noSerializerForFormat(format.name).left()
		val global = serializer.deserializeGlobal(text).getOrElse { return it.left() }.withoutPolicyUpdateDate()
		global.disabledDefaultError()?.let { return it.left() }
		global.invalidAlgorithmDateError()?.let { return it.left() }
		val inline = inlineCertificates(TrustScope.Global, global.validation.trustedCertificates)
			.getOrElse { return it.left() }
		var moved = emptySet<Pair<TrustScope, String>>()
		return configRepository.changeConfig { current ->
			moved = storeInline(inline).getOrElse { return@changeConfig it.left() }
			current.copy(global = global.asImportedOver(current)).right()
		}.map { moved }
	}
	
	/**
	 * Export a single named profile in the given format.
	 *
	 * @param profileName Name of the profile to export.
	 * @param format Target serialization format.
	 * @return Serialized profile text or an error.
	 */
	suspend fun exportProfile(profileName: String, format: ConfigFormat): OperationResult<String> {
		val serializer = serializerRegistry.get(format)
			?: return ConfigurationError.noSerializerForFormat(format.name).left()
		val config = configRepository.loadConfig().getOrElse { return it.left() }
		val profile = config.profiles[profileName]
			?: return ConfigurationError.profileNotFound(profileName).left()
		return serializer.serializeProfile(profile)
	}
	
	/**
	 * Import a profile from serialized text and upsert it into the stored configuration.
	 * If [overrideName] is provided, it replaces the name embedded in the serialized profile.
	 *
	 * Text that holds a full configuration or the global settings instead, or no configuration, is
	 * refused and nothing is saved, as [ConfigSerializer.deserializeProfile] describes. So is a
	 * profile whose hash or encryption override is among the algorithms it disables, as
	 * [disabledOverrideError] describes, or that has an algorithm constraint date that is not in the
	 * form `YYYY-MM-DD`, as [invalidAlgorithmDateError] describes; the error names the profile as it
	 * would have been saved. So is a profile saved under a new name that stands for no profile, as
	 * [saveProfile] describes. The certificates the profile carries inline are moved into the trust
	 * store, as [saveProfile] describes.
	 *
	 * @param text Serialized profile text.
	 * @param format Format of the supplied text.
	 * @param overrideName Optional name to use instead of the one in the serialized text.
	 * @return The name under which the profile was saved, or an error.
	 */
	suspend fun importProfile(
		text: String,
		format: ConfigFormat,
		overrideName: String? = null
	): OperationResult<String> =
		readProfile(text, format).flatMap { saveProfile(it, overrideName) }

	/**
	 * Read the profile serialized [text] holds, without saving it: the first half of [importProfile],
	 * for an import that has more to check before it saves.
	 *
	 * Text that holds a full configuration or the global settings instead, or no configuration, is
	 * refused, as [ConfigSerializer.deserializeProfile] describes.
	 *
	 * @param text Serialized profile text.
	 * @param format Format of the supplied text.
	 * @return The profile, without a policy update date, or an error.
	 */
	fun readProfile(text: String, format: ConfigFormat): OperationResult<ProfileConfig> {
		val serializer = serializerRegistry.get(format)
			?: return ConfigurationError.noSerializerForFormat(format.name).left()
		return serializer.deserializeProfile(text).map { it.withoutPolicyUpdateDate() }
	}

	/**
	 * Upsert [profile] into the stored configuration, renamed to [overrideName] when it is given:
	 * the second half of [importProfile].
	 *
	 * A profile whose hash or encryption override is among the algorithms it disables is refused and
	 * nothing is saved, as [disabledOverrideError] describes, and so is one with an algorithm
	 * constraint date that is not in the form `YYYY-MM-DD`, as [invalidAlgorithmDateError] describes;
	 * the error names the profile as it would have been saved. A profile of a new name that is `none`
	 * in any case ([isProfileClearingWord]), the word that stands for no profile, is refused with
	 * [ConfigurationError.profileNameReserved], as [ManageProfileUseCase] refuses it, while one that
	 * replaces a stored profile of such a name is saved. Before a profile of a new name is
	 * saved, every trust scope no profile owns is dropped, as [clearOrphanedProfileScopes] describes,
	 * so it does not inherit the certificates of a removed profile of that name; when that fails,
	 * nothing is saved. A stored configuration that cannot be read fails the import before any scope is
	 * dropped.
	 *
	 * The certificates the profile carries inline are moved into the scope of the name it is saved
	 * under, as [importApp] describes: each is read before anything is changed, all are stored after
	 * the scopes no profile owns are dropped and before the profile is saved without them, and a
	 * failure to store one leaves the configuration as it was. The password of the profile's timestamp
	 * server is named by the key of its server and username, unless the stored configuration names it by
	 * the username alone with the same URL and username, as [importApp] describes.
	 *
	 * @param profile The profile [readProfile] read.
	 * @param overrideName Optional name to use instead of the profile's own.
	 * @return The name under which the profile was saved, or an error.
	 */
	suspend fun saveProfile(profile: ProfileConfig, overrideName: String? = null): OperationResult<String> =
		saveProfileMovingTrust(profile, overrideName).map { (savedName, _) -> savedName }

	/**
	 * Upsert [profile] into the stored configuration, renamed to [overrideName] when it is given, as
	 * [saveProfile] does, for an archive import, which then replaces the trust of the scope of the name
	 * it is saved under.
	 *
	 * @param profile The profile [readProfile] read.
	 * @param overrideName Optional name to use instead of the profile's own.
	 * @return The name under which the profile was saved, with the scope and the fingerprint of each
	 *   certificate the profile carried inline and the import moved into the [TrustStore], which such an
	 *   import keeps; or an error.
	 */
	internal suspend fun saveProfileMovingTrust(
		profile: ProfileConfig,
		overrideName: String?,
	): OperationResult<Pair<String, Set<Pair<TrustScope, String>>>> {
		val finalProfile = if (overrideName != null) profile.copy(name = overrideName) else profile
		finalProfile.disabledOverrideError()?.let { return it.left() }
		finalProfile.invalidAlgorithmDateError()?.let { return it.left() }
		val inline = inlineCertificates(
			TrustScope.Profile(finalProfile.name),
			finalProfile.validation?.trustedCertificates.orEmpty(),
		).getOrElse { return it.left() }
		var moved = emptySet<Pair<TrustScope, String>>()
		return configRepository.changeConfig { current ->
			val owned = current.profiles.ownedProfileScopeNames()
			if (finalProfile.name !in owned) {
				if (isProfileClearingWord(finalProfile.name)) {
					return@changeConfig ConfigurationError.profileNameReserved(finalProfile.name).left()
				}
				trustStore.clearOrphanedProfileScopes(owned).getOrElse { return@changeConfig it.left() }
			}
			moved = storeInline(inline).getOrElse { return@changeConfig it.left() }
			current.copy(
				profiles = current.profiles + (finalProfile.name to finalProfile.asImportedOver(current))
			).right()
		}.map { finalProfile.name to moved }
	}

	/**
	 * The certificates [config] carries inline, as [inlineCertificates] reads those of one scope: the
	 * global settings' for the global scope, and each profile's for the scope of its name.
	 */
	private suspend fun inlineCertificates(config: AppConfig): OperationResult<List<InlineCertificate>> {
		val global = inlineCertificates(TrustScope.Global, config.global.validation.trustedCertificates)
			.getOrElse { return it.left() }
		val profiles = config.profiles.values.flatMap { profile ->
			inlineCertificates(TrustScope.Profile(profile.name), profile.validation?.trustedCertificates.orEmpty())
				.getOrElse { return it.left() }
		}
		return (global + profiles).right()
	}

	/**
	 * The certificates [refs], the trusted certificate references of [scope] in a configuration being
	 * imported, carry inline, each read before an import changes anything.
	 *
	 * The value is decoded as the server decodes the `inline` value of its signing policy: its line
	 * breaks and spaces are ignored and its padding is optional. The bytes are then read with
	 * [TrustStore.inspect], and when the reference pins a fingerprint, the certificate must have it. A
	 * reference with no inline value, such as one with only a path, which the desktop app and the CLI
	 * do not read, or one with nothing, as imports that lost the certificate saved it, is left out, so
	 * that a configuration that holds one can still be restored.
	 *
	 * @return The certificates, in the order of [refs]; or, for the first that cannot be read, the error
	 *   [unreadable] gives, naming its place in [refs] and why.
	 */
	private suspend fun inlineCertificates(
		scope: TrustScope,
		refs: List<TrustedCertificateRef>,
	): OperationResult<List<InlineCertificate>> {
		return refs.mapIndexedNotNull { index, ref ->
			val inline = ref.inline?.takeUnless { it.isBlank() } ?: return@mapIndexedNotNull null
			val entry = "Trusted certificate ${index + 1}"
			val der = runCatching { INLINE_BASE64.decode(inline.filterNot { it.isWhitespace() }) }.getOrElse {
				return unreadable(scope, "$entry is not Base64, even with its line breaks and spaces ignored").left()
			}
			val certificate = trustStore.inspect(der).getOrElse { error ->
				return unreadable(scope, "$entry holds no certificate that can be read", error.cause).left()
			}
			val pinned = ref.fingerprint
			val actual = certificate.fingerprint
			if (pinned != null && pinned != actual) {
				return unreadable(scope, "$entry has the fingerprint $actual, not the one it pins").left()
			}
			InlineCertificate(scope, der, ref.type)
		}.right()
	}

	/**
	 * Add [certificates] to the [TrustStore], each to its own scope with its own trust role, recording
	 * [INLINE_SOURCE] as where it came from.
	 *
	 * @return The scope and the fingerprint the store gives each certificate once all are stored, or the
	 *   error of the first the store did not take, with those before it stored.
	 */
	private suspend fun storeInline(
		certificates: List<InlineCertificate>,
	): OperationResult<Set<Pair<TrustScope, String>>> {
		val stored = mutableSetOf<Pair<TrustScope, String>>()
		for (certificate in certificates) {
			val added = trustStore.add(certificate.scope, certificate.der, certificate.type, source = INLINE_SOURCE)
				.getOrElse { return it.left() }
			stored += certificate.scope to added.fingerprint
		}
		return stored.right()
	}

	/**
	 * The error for a trusted certificate of [scope] that cannot be read, for the reason [details]
	 * gives.
	 */
	private fun unreadable(scope: TrustScope, details: String, cause: Throwable? = null): ConfigurationError =
		when (scope) {
			TrustScope.Global -> ConfigurationError.trustedCertificateUnreadable(details, cause)
			is TrustScope.Profile -> ConfigurationError.profileTrustedCertificateUnreadable(scope.name, details, cause)
		}

	/**
	 * These global settings as an import saves them over the stored configuration [current]: without the
	 * trusted certificate references that carry a certificate inline, and with the timestamp server's
	 * password named for its server ([withServerInKey]).
	 */
	private fun GlobalConfig.asImportedOver(current: AppConfig): GlobalConfig =
		copy(validation = validation.withoutInline(), timestampServer = timestampServer?.withServerInKey(current))

	/** This profile as an import saves it over [current], as the global settings' [asImportedOver] describes. */
	private fun ProfileConfig.asImportedOver(current: AppConfig): ProfileConfig =
		copy(validation = validation?.withoutInline(), timestampServer = timestampServer?.withServerInKey(current))

	/**
	 * This timestamp server of an imported configuration, with a credential key of the username alone
	 * ([TimestampServerConfig.isUsernameAlone]) replaced by the key of its URL and username, or by none
	 * without a username or while the URL has no scheme, as the key would again name no server then.
	 *
	 * Such a key does not tell which server its password was stored for, so it would have the password an
	 * earlier version stored here for the user's own server sent to the one the imported file names, or
	 * the migration at the next start take the key from both. A key that names a server is kept, as it is
	 * used for that server only ([TimestampServerConfig.ownCredentialKey]).
	 *
	 * A key of the username alone is kept as well where [current], the stored configuration the import
	 * replaces, names it with the same URL and username ([usesPasswordOf]). The password may still be
	 * stored under that key only, as before the migration has moved it, or for good once the username
	 * changed, and a backup of this very configuration has to go on finding it.
	 *
	 * After an import, no timestamp server thus names a key of the username alone that the stored
	 * configuration did not name in exactly the same way, so the migration at the next start moves no
	 * password to a key that only the imported file gives. Being for the same server is not enough: the
	 * migration moves the password to a key made of the URL and the username, so a file that chose either
	 * could have it replace the password of another user, or stored under a key the credential store also
	 * finds for the URL of another server, as that of Windows, which reads a character its code page lacks
	 * as a question mark.
	 */
	private fun TimestampServerConfig.withServerInKey(current: AppConfig): TimestampServerConfig {
		if (credentialKey?.let(TimestampServerConfig::isUsernameAlone) != true) return this
		if (current.usesPasswordOf(this)) return this
		val named = username?.takeIf { it.isNotBlank() }?.let { TimestampServerConfig.credentialKeyFor(url, it) }
		return copy(credentialKey = named?.takeUnless(TimestampServerConfig::isUsernameAlone))
	}

	/**
	 * Whether the global settings or a profile of this configuration name a timestamp server with the very
	 * URL, username and credential key of [server].
	 */
	private fun AppConfig.usesPasswordOf(server: TimestampServerConfig): Boolean =
		(profiles.values.map { it.timestampServer } + global.timestampServer).filterNotNull().any {
			it.url == server.url && it.username == server.username && it.credentialKey == server.credentialKey
		}

	/**
	 * These validation settings without the trusted certificate references that carry a certificate
	 * inline, which an import moves into the [TrustStore]; those with only a path, or with nothing, stay.
	 */
	private fun ValidationConfig.withoutInline(): ValidationConfig =
		copy(trustedCertificates = trustedCertificates.filter { it.inline.isNullOrBlank() })

	/**
	 * A certificate a configuration being imported carries inline, decoded and read.
	 *
	 * @property scope The trust scope the certificate is stored in.
	 * @property der The certificate's bytes.
	 * @property type The trust role its reference grants.
	 */
	private class InlineCertificate(val scope: TrustScope, val der: ByteArray, val type: TrustedCertificateType)

	private companion object {
		/**
		 * The decoder of a certificate carried inline, which, like the server's for the `inline` value
		 * of its signing policy, accepts Base64 without its padding.
		 */
		val INLINE_BASE64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

		/** Where the trust store records that a certificate came from: the inline value of a reference. */
		const val INLINE_SOURCE = "inline"
	}
}


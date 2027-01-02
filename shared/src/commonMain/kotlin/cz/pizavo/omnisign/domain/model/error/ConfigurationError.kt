package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.config.ConfigLayer
import cz.pizavo.omnisign.domain.model.config.enums.ConfigDocumentKind
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownCredentialKey
import cz.pizavo.omnisign.domain.model.text.shownInMessage

/**
 * Configuration-related errors.
 *
 * The case (subtype) is the stable category used for handling — the server maps each to an
 * HTTP status in `StatusPages.kt`. The specific user-facing message is carried as localizable
 * [LocalizableError.text], and the English [OperationError.message] is derived from it. Use the
 * [Companion] factories for the keyed (translatable) messages; reach for [LocalizableText.Literal]
 * only for messages that embed a CLI instruction, propagate library/exception text, or are
 * computed at runtime.
 */
sealed interface ConfigurationError : OperationError, LocalizableError {

	/** English rendering of [text]; the fallback for non-localizing consumers (CLI, server, logs). */
	override val message: String get() = text.english()

	/**
	 * Configuration could not be loaded.
	 */
	data class LoadFailed(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ConfigurationError

	/**
	 * Configuration could not be saved.
	 */
	data class SaveFailed(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ConfigurationError

	/**
	 * Configuration validation failed.
	 */
	data class InvalidConfiguration(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ConfigurationError

	companion object {

		/** Loading the on-disk configuration failed for an unclassified reason. */
		fun loadFailed(details: String? = null, cause: Throwable? = null): LoadFailed =
			LoadFailed(LocalizableText.of(MessageKey.CONFIG_LOAD_FAILED), details, cause)

		/**
		 * The configuration file at [path] exists but cannot be read or decoded, so the operation that
		 * needed it stopped and left the file as it is: the user fixes the file, or moves it away to start
		 * over from the defaults.
		 */
		fun unreadable(path: String, details: String? = null, cause: Throwable? = null): LoadFailed =
			LoadFailed(LocalizableText.of(MessageKey.CONFIG_UNREADABLE, path), details, cause)

		/**
		 * There is no configuration file at [path] and none can be created there, for the reason
		 * [details] gives, so there is no configuration to show or change: the folder it belongs in may
		 * be away for a moment only, with the user's file in it.
		 */
		fun notCreated(path: String, details: String? = null, cause: Throwable? = null): LoadFailed =
			LoadFailed(LocalizableText.of(MessageKey.CONFIG_NOT_CREATED, path), details, cause)

		/** Saving the on-disk configuration failed for an unclassified reason. */
		fun saveFailed(details: String? = null, cause: Throwable? = null): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_SAVE_FAILED), details, cause)

		/**
		 * The configuration file at [path] exists but cannot be read, so a save that would replace it
		 * was refused: the file may hold profiles, renewal jobs and settings that the configuration
		 * being saved does not, and replacing it would lose them.
		 */
		fun unreadableNotOverwritten(path: String, details: String? = null, cause: Throwable? = null): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_UNREADABLE_NOT_OVERWRITTEN, path), details, cause)

		/**
		 * Another OmniSign process kept [lockFile] locked for as long as the change waited for it, so the
		 * change was not made.
		 */
		fun busy(lockFile: String): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_BUSY), details = lockFile)

		/** The configuration file at [path] is read-only, so a save that would replace it was refused. */
		fun readOnly(path: String): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_READ_ONLY, path))

		/** Serializing the configuration to the [format] text representation failed. */
		fun serializeFailed(format: String, details: String? = null, cause: Throwable? = null): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_SERIALIZE_FAILED, format), details, cause)

		/** Deserializing the configuration from the [format] text representation failed. */
		fun deserializeFailed(format: String, details: String? = null, cause: Throwable? = null): LoadFailed =
			LoadFailed(LocalizableText.of(MessageKey.CONFIG_DESERIALIZE_FAILED, format), details, cause)

		/**
		 * A document read as the [expected] kind holds a configuration of the [found] kind instead, or
		 * no OmniSign configuration at all when [found] is `null`, so it was refused: bound to the
		 * [expected] kind, it would lose its own settings and leave the defaults in their place.
		 * [found] is never [expected].
		 */
		fun documentKindMismatch(
			expected: ConfigDocumentKind,
			found: ConfigDocumentKind?,
			details: String? = null,
		): InvalidConfiguration {
			val key = when (found) {
				null -> MessageKey.CONFIG_DOCUMENT_NOT_CONFIGURATION
				ConfigDocumentKind.APP ->
					if (expected == ConfigDocumentKind.GLOBAL) MessageKey.CONFIG_DOCUMENT_APP_NOT_GLOBAL
					else MessageKey.CONFIG_DOCUMENT_APP_NOT_PROFILE
				ConfigDocumentKind.GLOBAL ->
					if (expected == ConfigDocumentKind.APP) MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_APP
					else MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_PROFILE
				ConfigDocumentKind.PROFILE ->
					if (expected == ConfigDocumentKind.APP) MessageKey.CONFIG_DOCUMENT_PROFILE_NOT_APP
					else MessageKey.CONFIG_DOCUMENT_PROFILE_NOT_GLOBAL
			}
			return InvalidConfiguration(LocalizableText.of(key), details)
		}

		/** Loading the configuration from the server over the API failed. */
		fun loadFromServerFailed(details: String? = null, cause: Throwable? = null): LoadFailed =
			LoadFailed(LocalizableText.of(MessageKey.CONFIG_LOAD_FROM_SERVER_FAILED), details, cause)

		/** Saving the configuration is not available on the web target. */
		fun saveNotSupportedOnWeb(details: String? = null): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_SAVE_NOT_SUPPORTED_WEB), details)

		/** The server's signing configuration is fixed at startup and cannot be mutated at runtime. */
		fun serverReadOnly(details: String? = null): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_SERVER_READ_ONLY), details)

		/**
		 * The system credential store did not keep a password the configuration would refer to, so
		 * the configuration must not be saved with a reference to it.
		 */
		fun passwordStoreFailed(details: String? = null, cause: Throwable? = null): SaveFailed =
			SaveFailed(LocalizableText.of(MessageKey.CONFIG_PASSWORD_STORE_FAILED), details, cause)

		/**
		 * A password was to be stored under [account], which holds a NUL character, so no keychain was asked
		 * to. The account is made of a username and an address, which a file may have given, so the details
		 * show it as [shownInMessage] writes it, without the credentials the address may hold
		 * ([shownCredentialKey]).
		 */
		fun passwordNameInvalid(account: String): SaveFailed =
			SaveFailed(
				LocalizableText.of(MessageKey.CONFIG_PASSWORD_NAME_INVALID),
				"The password would be stored under '${shownInMessage(shownCredentialKey(account))}'",
			)

		/** The trust store lacks the bytes for certificate [fingerprint] referenced by the archive. */
		fun missingCertificateBytes(fingerprint: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_MISSING_CERTIFICATE_BYTES, fingerprint))

		/** The archive references certificate [fingerprint] but its DER entry is absent. */
		fun missingDerEntry(fingerprint: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_MISSING_DER_ENTRY, fingerprint))

		/** The configuration archive does not contain a `config.*` entry. */
		fun archiveMissingConfigEntry(): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ARCHIVE_MISSING_CONFIG_ENTRY))

		/** The configuration archive's config entry [entryName] has an unrecognized format. */
		fun archiveUnrecognizedFormat(entryName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ARCHIVE_UNRECOGNIZED_FORMAT, entryName))

		/** The configuration archive's trust manifest could not be parsed. */
		fun archiveCorruptManifest(details: String? = null): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ARCHIVE_CORRUPT_MANIFEST), details)

		/**
		 * The configuration archive holds no trust manifest, which every export writes, so it cannot say
		 * which trusted certificates it carries.
		 */
		fun archiveMissingManifest(): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ARCHIVE_MISSING_MANIFEST))

		/**
		 * The configuration archive's trust manifest is of format [version], newer than this build reads, so
		 * a newer OmniSign made the archive.
		 */
		fun archiveNewerVersion(version: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ARCHIVE_NEWER_VERSION, version))

		/** The configuration archive could not be read. */
		fun archiveUnreadable(details: String? = null): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ARCHIVE_UNREADABLE), details)

		/** The default hash algorithm [algorithm] cannot be disabled while it is the default. */
		fun cannotDisableDefaultHash(algorithm: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_HASH, algorithm))

		/** The default encryption algorithm [algorithm] cannot be disabled while it is the default. */
		fun cannotDisableDefaultEncryption(algorithm: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_ENCRYPTION, algorithm))

		/** Profile [profileName] disables its own hash algorithm override [algorithm]. */
		fun profileDisablesOwnHash(profileName: String, algorithm: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, profileName, algorithm))

		/** Profile [profileName] disables its own encryption algorithm override [algorithm]. */
		fun profileDisablesOwnEncryption(profileName: String, algorithm: String): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_ENCRYPTION, profileName, algorithm)
			)

		/** The hash algorithm [algorithm] cannot be disabled while the timestamp server is set to it. */
		fun cannotDisableTimestampHash(algorithm: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_CANNOT_DISABLE_TIMESTAMP_HASH, algorithm))

		/** Profile [profileName] disables [algorithm], the hash algorithm its timestamp server is set to. */
		fun profileDisablesOwnTimestampHash(profileName: String, algorithm: String): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_TIMESTAMP_HASH, profileName, algorithm)
			)

		/**
		 * The field [field] of the global algorithm constraints holds [text], which is not a date in
		 * the form `YYYY-MM-DD`. Both come from the document being imported, so the message shows them
		 * as [shownInMessage] writes them.
		 */
		fun algorithmDateInvalid(field: String, text: String): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(
					MessageKey.CONFIG_ALGORITHM_DATE_INVALID,
					shownInMessage(field),
					shownInMessage(text),
				)
			)

		/**
		 * The field [field] of the algorithm constraints of profile [profileName] holds [text], which
		 * is not a date in the form `YYYY-MM-DD`. All three come from the document being imported, so
		 * the message shows them as [shownInMessage] writes them.
		 */
		fun profileAlgorithmDateInvalid(profileName: String, field: String, text: String): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(
					MessageKey.CONFIG_PROFILE_ALGORITHM_DATE_INVALID,
					shownInMessage(profileName),
					shownInMessage(field),
					shownInMessage(text),
				)
			)

		/**
		 * A trusted certificate that the global settings being imported carry inline cannot be read, for
		 * the reason [details] gives: its value is not Base64, it holds no certificate, or it is not the
		 * certificate whose fingerprint its reference pins.
		 */
		fun trustedCertificateUnreadable(details: String, cause: Throwable? = null): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_TRUSTED_CERTIFICATE_UNREADABLE), details, cause)

		/**
		 * A trusted certificate that profile [profileName], being imported, carries inline cannot be read,
		 * for the reason [details] gives, as [trustedCertificateUnreadable] describes. The name comes from
		 * the document being imported, so the message shows it as [shownInMessage] writes it.
		 */
		fun profileTrustedCertificateUnreadable(
			profileName: String,
			details: String,
			cause: Throwable? = null,
		): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(
					MessageKey.CONFIG_PROFILE_TRUSTED_CERTIFICATE_UNREADABLE,
					shownInMessage(profileName),
				),
				details,
				cause,
			)

		/** The hash algorithm [algorithm] to sign with is disabled in the configuration. */
		fun hashDisabled(algorithm: String, details: String? = null): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_HASH_DISABLED, algorithm), details)

		/** The encryption algorithm [algorithm] to sign with is disabled in the configuration. */
		fun encryptionDisabled(algorithm: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_ENCRYPTION_DISABLED, algorithm))

		/** The hash algorithm [algorithm] the timestamp server is set to is disabled in the configuration. */
		fun timestampHashDisabled(algorithm: String, details: String? = null): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_TIMESTAMP_HASH_DISABLED, algorithm), details)

		/** The hash algorithm [algorithm] is selected in the layer [selectedIn] but disabled in [disabledIn]. */
		fun hashSelectedButDisabled(
			algorithm: String,
			selectedIn: ConfigLayer,
			disabledIn: List<ConfigLayer>,
		): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(
					MessageKey.CONFIG_HASH_SELECTED_BUT_DISABLED,
					algorithm,
					ConfigLayer.phrase(listOf(selectedIn)),
					ConfigLayer.phrase(disabledIn),
				)
			)

		/** The encryption algorithm [algorithm] is selected in the layer [selectedIn] but disabled in [disabledIn]. */
		fun encryptionSelectedButDisabled(
			algorithm: String,
			selectedIn: ConfigLayer,
			disabledIn: List<ConfigLayer>,
		): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(
					MessageKey.CONFIG_ENCRYPTION_SELECTED_BUT_DISABLED,
					algorithm,
					ConfigLayer.phrase(listOf(selectedIn)),
					ConfigLayer.phrase(disabledIn),
				)
			)

		/** No profile named [profileName] exists. */
		fun profileNotFound(profileName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_PROFILE_NOT_FOUND, profileName))

		/** A profile named [profileName] exists already, so a new profile cannot take that name. */
		fun profileExists(profileName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_PROFILE_EXISTS, profileName))

		/**
		 * [profileName] is the word that stands for no profile
		 * ([cz.pizavo.omnisign.domain.model.config.isProfileClearingWord]), so a new profile cannot take that name.
		 */
		fun profileNameReserved(profileName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_PROFILE_NAME_RESERVED, profileName))

		/** No profile named [profileName] was found for a trusted-list operation. */
		fun noProfileNamed(profileName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_NO_PROFILE_NAMED, profileName))

		/** No trusted list named [name] exists in the global scope. */
		fun trustedListNotFound(name: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_TRUSTED_LIST_NOT_FOUND, name))

		/** No trusted list named [name] exists in profile [profileName]. */
		fun trustedListNotFoundInProfile(name: String, profileName: String): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(MessageKey.CONFIG_TRUSTED_LIST_NOT_FOUND_IN_PROFILE, name, profileName)
			)

		/** No TSP named [tspName] exists in draft [draftName]. */
		fun tspNotFound(tspName: String, draftName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_TSP_NOT_FOUND, tspName, draftName))

		/** No service named [serviceName] exists under TSP [tspName]. */
		fun serviceNotFound(serviceName: String, tspName: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_SERVICE_NOT_FOUND, serviceName, tspName))

		/** No TL builder draft named [name] exists. */
		fun draftNotFound(name: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_DRAFT_NOT_FOUND, name))

		/** The draft of the trusted list [name] could not be compiled, for the [reason] the failure gives. */
		fun trustedListCompileFailed(name: String, reason: String, cause: Throwable? = null): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(MessageKey.CONFIG_TRUSTED_LIST_COMPILE_FAILED, name, reason),
				cause = cause,
			)

		/** The compiled trusted list [name] could not be written to [path], for the [reason] the failure gives. */
		fun trustedListWriteFailed(name: String, path: String, reason: String, cause: Throwable? = null): SaveFailed =
			SaveFailed(
				LocalizableText.of(MessageKey.CONFIG_TRUSTED_LIST_WRITE_FAILED, name, path, reason),
				cause = cause,
			)

		/** No renewal job named [name] exists. */
		fun renewalJobNotFound(name: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_RENEWAL_JOB_NOT_FOUND, name))

		/** A renewal job was given a blank name. */
		fun renewalJobNameBlank(): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_RENEWAL_JOB_NAME_BLANK))

		/** Renewal job [name] was given a renewal buffer of [days] days, where it needs at least one. */
		fun renewalJobBufferDaysInvalid(name: String, days: Int): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(MessageKey.CONFIG_RENEWAL_JOB_BUFFER_DAYS_INVALID, name, days.toString())
			)

		/** Renewal job [name] was told to keep [count] backups, where it needs zero or more. */
		fun renewalJobBackupsInvalid(name: String, count: Int): InvalidConfiguration =
			InvalidConfiguration(
				LocalizableText.of(MessageKey.CONFIG_RENEWAL_JOB_BACKUPS_INVALID, name, count.toString())
			)

		/** No PKCS#11 library named [name] is registered. */
		fun pkcs11LibraryNotFound(name: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_PKCS11_LIBRARY_NOT_FOUND, name))

		/** No configuration serializer is registered for [format]. */
		fun noSerializerForFormat(format: String): InvalidConfiguration =
			InvalidConfiguration(LocalizableText.of(MessageKey.CONFIG_NO_SERIALIZER_FOR_FORMAT, format))
	}
}

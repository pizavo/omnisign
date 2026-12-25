package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * Validation-specific errors.
 *
 * The case (subtype) is the stable category used for handling — the server maps each to an
 * HTTP status in `StatusPages.kt`. The specific user-facing message is carried as localizable
 * [LocalizableError.text], and the English [OperationError.message] is derived from it. Use the
 * [Companion] factories for the keyed (translatable) messages; reach for [LocalizableText.Literal]
 * only for propagated or runtime-computed text.
 */
sealed interface ValidationError : OperationError, LocalizableError {

	/** English rendering of [text]; the fallback for non-localizing consumers (CLI, server, logs). */
	override val message: String get() = text.english()

	/**
	 * The document is not a PDF, or is one that cannot be read, because it is damaged or needs a
	 * password. The document is at fault, never OmniSign or the server, which answers with a 400.
	 */
	data class InvalidDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ValidationError

	/**
	 * The document would take up more memory than one document may, for what it unpacks to or for the
	 * number of its objects, so it was not validated.
	 */
	data class OversizedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ValidationError

	/**
	 * The validation policy could not be loaded or is invalid.
	 */
	data class InvalidPolicy(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ValidationError

	/**
	 * An error occurred during the validation process.
	 */
	data class ValidationFailed(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ValidationError

	/**
	 * Checking the document takes more computing time than one document may, so it was stopped. The document is at
	 * fault: it holds far more certificates, revocation data, signatures or references than an honest one does.
	 */
	data class DocumentTooCostly(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ValidationError

	companion object {

		/** Checking the document takes more computing time than one document may. */
		fun documentTooCostly(details: String? = null, cause: Throwable? = null): DocumentTooCostly =
			DocumentTooCostly(LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY), details, cause)

		/** Local (DSS-backed) document validation failed for an unclassified reason. */
		fun validationFailed(details: String? = null, cause: Throwable? = null): ValidationFailed =
			ValidationFailed(LocalizableText.of(MessageKey.VALIDATION_VALIDATION_FAILED), details, cause)

		/** Remote (server-delegated) document validation failed. */
		fun remoteValidationFailed(details: String? = null, cause: Throwable? = null): ValidationFailed =
			ValidationFailed(LocalizableText.of(MessageKey.VALIDATION_REMOTE_VALIDATION_FAILED), details, cause)

		/**
		 * The validation policy set on the server cannot be used (web target), which names neither its file nor
		 * what is wrong with it.
		 */
		fun remotePolicyInvalid(details: String? = null, cause: Throwable? = null): InvalidPolicy =
			InvalidPolicy(LocalizableText.of(MessageKey.SERVER_INVALID_POLICY), details, cause)

		/** The document is not a PDF, is damaged, or needs a password to open, for the reason in [details]. */
		fun invalidDocument(details: String? = null, cause: Throwable? = null): InvalidDocument =
			InvalidDocument(LocalizableText.of(MessageKey.VALIDATION_INVALID_DOCUMENT), details, cause)

		/** The document would take up more memory than one document may. */
		fun unpacksTooLarge(): OversizedDocument =
			OversizedDocument(LocalizableText.of(MessageKey.DOCUMENT_UNPACKS_TOO_LARGE))

		/** The custom validation policy (`CUSTOM_FILE`) is selected, but no policy file is set. */
		fun policyFileNotSet(): InvalidPolicy =
			InvalidPolicy(LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_NOT_SET))

		/** The validation policy file at [path] does not exist, is a folder or a special file, or cannot be read. */
		fun policyFileUnreadable(path: String): InvalidPolicy =
			InvalidPolicy(LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, path))

		/** The file at [path] could not be loaded as a validation policy, for the reason in [details]. */
		fun policyFileInvalid(path: String, details: String? = null, cause: Throwable? = null): InvalidPolicy =
			InvalidPolicy(LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_INVALID, path), details, cause)
	}
}

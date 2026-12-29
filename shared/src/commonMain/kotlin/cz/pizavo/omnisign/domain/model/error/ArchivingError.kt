package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * Archiving/LTA-specific errors.
 *
 * The case (subtype) is the stable category used for handling — the server maps each to an
 * HTTP status, and the UI distinguishes [RevocationInfoError] for its revocation-warning
 * flow. The specific user-facing message is carried as localizable [LocalizableError.text],
 * and the English [OperationError.message] is derived from it. Use the [Companion] factories
 * for the keyed (translatable) messages.
 */
sealed interface ArchivingError : OperationError, LocalizableError {

	/** English rendering of [text]; the fallback for non-localizing consumers (CLI, server, logs). */
	override val message: String get() = text.english()

	/**
	 * Failed to add revocation information.
	 */
	data class RevocationInfoError(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * Failed to extend the signature to the requested format — the catch-all archiving failure.
	 */
	data class ExtensionFailed(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The extension was refused because the level asked for would add nothing to the document.
	 */
	data class TargetLevelNotHigher(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The extension to B-T was refused because its timestamp would leave a signature that holds long-term
	 * validation data without all of the data it then needs, and so below B-LT. An extension to B-LT or
	 * B-LTA adds that data.
	 */
	data class LongTermDataLost(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The extension was refused because no signature of the document verifies, so that it would preserve nothing.
	 */
	data class SignaturesBroken(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The timestamp server could not be reached or returned an error during extension.
	 *
	 * @property kind How the request failed, or `null` when the caller did not classify it. A batch
	 *   reads [TimestampFailureKind.isServerWide] to decide whether calling the same server for the
	 *   next document is worth anything; the distinction between the two server-wide kinds is what
	 *   tells an operator whether the server was down or is pointed at the wrong URL.
	 */
	data class TimestampFailed(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
		val kind: TimestampFailureKind? = null,
	) : ArchivingError

	/**
	 * A document's renewal status could not be determined because a renewal-relevant timestamp's
	 * signing (TSA) certificate — and therefore its expiry — could not be resolved.
	 *
	 * A conformant PAdES LT/LTA archive embeds the validation material needed to resolve every
	 * timestamp's signing certificate, so an unresolvable certificate signals a non-conformant or
	 * lower-level document rather than a safe one. The check reports it as an error instead of
	 * silently treating the document as not needing renewal.
	 */
	data class RenewalStatusUndeterminable(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The input PDF is encrypted or password-protected, so the in-place modification an extension
	 * requires is not possible, and one that needs a password to open cannot be inspected for the
	 * timestamp dialog either. Supplying the document's password is out of scope for unattended
	 * renewal and archiving.
	 */
	data class EncryptedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The input is not a PDF: it carries no `%PDF-` header, so it is rejected before DSS is invoked
	 * (`DocumentInputErrorDetector.looksLikePdf`), or it carries one and is too damaged to open
	 * (`DocumentInputErrorDetector.isDamaged`), or it opens but would not any more, or would lose a part, once an
	 * extension adds to it ([breaksWhenChanged]), or it has something else before that header, to which DSS adds
	 * nothing ([bytesBeforePdf]). A document that opens and is unextendable for another reason surfaces as the
	 * generic [ExtensionFailed] instead.
	 */
	data class MalformedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * The document would take up more memory than one document may, for what it unpacks to or for the
	 * number of its objects, so it was neither extended nor inspected.
	 */
	data class OversizedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	/**
	 * Checking or extending the document takes more computing time than one document may, so it was stopped. The
	 * document is at fault: it holds far more certificates, revocation data, signatures or references than an
	 * honest one does.
	 */
	data class DocumentTooCostly(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : ArchivingError

	companion object {

		/** Checking or extending the document takes more computing time than one document may. */
		fun documentTooCostly(details: String? = null, cause: Throwable? = null): DocumentTooCostly =
			DocumentTooCostly(LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY), details, cause)

		/** Extension to B-B was asked for, the level every signature has at least. */
		fun targetLevelNotHigher(): TargetLevelNotHigher =
			TargetLevelNotHigher(LocalizableText.of(MessageKey.ARCHIVING_TARGET_LEVEL_NOT_HIGHER))

		/** Every signature of the document is above the extension's target level already. */
		fun signaturesAboveTarget(cause: Throwable? = null): TargetLevelNotHigher =
			TargetLevelNotHigher(LocalizableText.of(MessageKey.ARCHIVING_SIGNATURES_ABOVE_TARGET), cause = cause)

		/** The timestamp of an extension to B-T takes long-term validation data away from a signature that had some. */
		fun longTermDataLost(cause: Throwable? = null): LongTermDataLost =
			LongTermDataLost(LocalizableText.of(MessageKey.ARCHIVING_LONG_TERM_DATA_LOST), cause = cause)

		/** No signature of the document verifies; [details] name them. */
		fun signaturesBroken(details: String? = null, cause: Throwable? = null): SignaturesBroken =
			SignaturesBroken(LocalizableText.of(MessageKey.ARCHIVING_SIGNATURES_BROKEN), details, cause)

		/** Extension to [targetLevel] needs a timestamp server, but none is configured. */
		fun timestampServerRequired(targetLevel: String): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_TSA_REQUIRED, targetLevel))

		/** The input PDF is encrypted or password-protected. */
		fun pdfEncrypted(details: String? = null, cause: Throwable? = null): EncryptedDocument =
			EncryptedDocument(LocalizableText.of(MessageKey.ARCHIVING_PDF_ENCRYPTED), details, cause)

		/** The document would take up more memory than one document may. */
		fun unpacksTooLarge(): OversizedDocument =
			OversizedDocument(LocalizableText.of(MessageKey.DOCUMENT_UNPACKS_TOO_LARGE))

		/** The input is not a valid PDF or could not be parsed. */
		fun malformedPdf(details: String? = null, cause: Throwable? = null): MalformedDocument =
			MalformedDocument(LocalizableText.of(MessageKey.ARCHIVING_MALFORMED_PDF), details, cause)

		/** The input is a damaged PDF that opens, but would not any more, or would lose a part, once it is extended. */
		fun breaksWhenChanged(): MalformedDocument =
			MalformedDocument(LocalizableText.of(MessageKey.DOCUMENT_BREAKS_WHEN_CHANGED))

		/** The input is a PDF with something else before it in the file, so nothing can be added to it. */
		fun bytesBeforePdf(): MalformedDocument =
			MalformedDocument(LocalizableText.of(MessageKey.DOCUMENT_HAS_BYTES_BEFORE_PDF))

		/** Revocation information for the signature could not be obtained. */
		fun revocationInfoFailed(details: String? = null, cause: Throwable? = null): RevocationInfoError =
			RevocationInfoError(LocalizableText.of(MessageKey.ARCHIVING_REVOCATION_INFO_FAILED), details, cause)

		/**
		 * The document would still lack revocation data for the signatures of [signers], or for their timestamps, that
		 * may be had later, and a renewal does not extend it then (`ArchivingParameters.renewalReason`).
		 */
		fun revocationDataAwaited(signers: String): RevocationInfoError =
			RevocationInfoError(LocalizableText.of(MessageKey.ARCHIVING_REVOCATION_DATA_AWAITED, signers))

		/**
		 * No revocation data is looked for that the signatures of [signers] need, as their certificates or those of
		 * their timestamps lead to nothing that is trusted, and a renewal does not extend the document then.
		 */
		fun chainUntrusted(signers: String): RevocationInfoError =
			RevocationInfoError(LocalizableText.of(MessageKey.ARCHIVING_CHAIN_UNTRUSTED, signers))

		/**
		 * The certificate of the timestamp server, issued to [server], is not trusted or could not be checked for
		 * revocation, so a renewal that needs its timestamp to hold does not ask it for one.
		 */
		fun timestampServerDoubted(server: String): RevocationInfoError =
			RevocationInfoError(LocalizableText.of(MessageKey.ARCHIVING_TIMESTAMP_SERVER_DOUBTED, server))

		/**
		 * The timestamp server at [url] answered with a timestamp that does not verify. It proves nothing, so the
		 * document is not extended with it.
		 */
		fun timestampNotVerified(url: String): TimestampFailed =
			TimestampFailed(
				LocalizableText.of(MessageKey.TIMESTAMP_NOT_VERIFIED, url),
				kind = TimestampFailureKind.MALFORMED_RESPONSE,
			)

		/**
		 * The document was extended, but not to the level asked for or to an unknown one, as [text] says, and
		 * the caller does not take it for that reason. [details] holds the other warnings of the extension.
		 */
		fun levelNotReached(text: LocalizableText, details: String? = null): ExtensionFailed =
			ExtensionFailed(text, details)

		/** A document extension failed for an unclassified reason. */
		fun extensionFailed(details: String? = null, cause: Throwable? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_EXTENSION_FAILED), details, cause)

		/**
		 * The archival timestamp exceeded the `/Contents` space reserved for it, so the extension
		 * was aborted and the input is unchanged.
		 */
		fun timestampTooLarge(details: String? = null, cause: Throwable? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_TIMESTAMP_TOO_LARGE), details, cause)

		/** The referenced file does not exist. */
		fun fileNotFound(path: String): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_FILE_NOT_FOUND, path))

		/** Renewal status could not be determined (unresolvable timestamp signing certificate). */
		fun renewalStatusUndeterminable(details: String? = null): RenewalStatusUndeterminable =
			RenewalStatusUndeterminable(LocalizableText.of(MessageKey.ARCHIVING_RENEWAL_STATUS_UNDETERMINABLE), details)

		/** The archival-renewal check failed for an unclassified reason. */
		fun renewalCheckFailed(details: String? = null, cause: Throwable? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_RENEWAL_CHECK_FAILED), details, cause)

		/** The document's timestamp state could not be inspected. */
		fun timestampInspectFailed(details: String? = null, cause: Throwable? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_TIMESTAMP_INSPECT_FAILED), details, cause)

		/** A server-delegated document extension failed (web target). */
		fun remoteExtensionFailed(details: String? = null, cause: Throwable? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_REMOTE_EXTENSION_FAILED), details, cause)

		/**
		 * The server could not obtain a timestamp for a server-delegated extension (web target), which
		 * names neither the timestamp server nor why it failed.
		 */
		fun remoteTimestampFailed(details: String? = null, cause: Throwable? = null): TimestampFailed =
			TimestampFailed(LocalizableText.of(MessageKey.SERVER_TIMESTAMP_FAILED), details, cause)

		/** Archival-renewal checks are unavailable on the web target (no filesystem access). */
		fun webRenewalUnsupported(details: String? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_WEB_RENEWAL_UNSUPPORTED), details)

		/** A server-delegated document inspection failed (web target). */
		fun remoteInspectFailed(details: String? = null, cause: Throwable? = null): ExtensionFailed =
			ExtensionFailed(LocalizableText.of(MessageKey.ARCHIVING_REMOTE_INSPECT_FAILED), details, cause)
	}
}

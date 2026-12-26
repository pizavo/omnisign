package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * Signing-specific errors.
 *
 * The case (subtype) is the stable category used for handling — the server maps each to an
 * HTTP status in `StatusPages.kt`. The specific user-facing message is carried as localizable
 * [LocalizableError.text], and the English [OperationError.message] is derived from it. Use the
 * [Companion] factories for the keyed (translatable) messages; reach for [LocalizableText.Literal]
 * only for propagated or runtime-computed text.
 */
sealed interface SigningError : OperationError, LocalizableError {

	/** English rendering of [text]; the fallback for non-localizing consumers (CLI, server, logs). */
	override val message: String get() = text.english()

	/**
	 * The token/certificate could not be accessed.
	 */
	data class TokenAccessError(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * Invalid signing parameters provided.
	 */
	data class InvalidParameters(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The signing operation failed.
	 */
	data class SigningFailed(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The timestamp server could not be reached or returned an error.
	 */
	data class TimestampError(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The selected hash algorithm has passed its ETSI TS 119 312 expiration date and the
	 * configured constraint level is [cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.FAIL].
	 * Signing is blocked to prevent creation of immediately-invalid signatures.
	 */
	data class ExpiredAlgorithm(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * Signing at B-LT or higher was refused because the document gets no timestamp any more: the certificate of a
	 * signature it already holds expired before any timestamp covered that signature.
	 */
	data class EarlierCertificateExpired(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The signing key is of a type and size whose expiration date has passed, and the configured level
	 * refuses such a key.
	 */
	data class ExpiredKey(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The signing certificate has expired, and the configuration does not let an expired one sign.
	 */
	data class ExpiredCertificate(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The signing certificate is not valid yet, by the clock of the computer that signs. No setting lets it sign.
	 */
	data class CertificateNotYetValid(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The revocation data obtained for the signing certificate, or for a certificate above it in its
	 * chain, shows it revoked or suspended, so the document is not signed: the signature would not
	 * validate.
	 */
	data class CertificateRevoked(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The input is not a PDF: it carries no `%PDF-` header, so it is rejected before DSS is invoked
	 * (`DocumentInputErrorDetector.looksLikePdf`), or it carries one and is too damaged to open
	 * (`DocumentInputErrorDetector.isDamaged`), or it opens but would not any more, or would lose a part, once a
	 * signature is added to it ([breaksWhenChanged]), or it has something else before that header, to which DSS adds
	 * nothing ([bytesBeforePdf]). A document that opens and is unsignable for another reason surfaces as the generic
	 * [SigningFailed] instead.
	 */
	data class MalformedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The document would take up more memory than one document may, for what it unpacks to or for the
	 * number of its objects, so it was not signed.
	 */
	data class OversizedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The input PDF is encrypted or password-protected, so it cannot be signed without supplying its
	 * password — which is out of scope for the signing flow.
	 */
	data class EncryptedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * The input PDF forbids further signatures: it was certified with no changes allowed, or an
	 * earlier signature locked it. Unlike an [EncryptedDocument], no password lifts this.
	 */
	data class LockedDocument(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	/**
	 * Checking what the document to sign already holds takes more computing time than one document may, so it was
	 * stopped. The document is at fault: it holds far more certificates, revocation data, signatures or references
	 * than an honest one does.
	 */
	data class DocumentTooCostly(
		override val text: LocalizableText,
		override val details: String? = null,
		override val cause: Throwable? = null,
	) : SigningError

	companion object {

		/** Checking what the document to sign already holds takes more computing time than one document may. */
		fun documentTooCostly(details: String? = null, cause: Throwable? = null): DocumentTooCostly =
			DocumentTooCostly(LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY), details, cause)

		/** Token discovery failed unexpectedly. */
		fun discoverTokensFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_DISCOVER_TOKENS_FAILED), details, cause)

		/** The PIN prompt for the token named [tokenName] was cancelled, or could not be shown, as on a server. */
		fun pinEntryCancelled(tokenName: String, details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_PIN_ENTRY_CANCELLED, tokenName), details, cause)

		/** The DSS signing token could not be created from the selected certificate. */
		fun createSigningTokenFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_CREATE_TOKEN_FAILED), details, cause)

		/** The keystore file at [path] does not exist. */
		fun fileNotFound(path: String): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_FILE_NOT_FOUND, path))

		/** Certificates could not be loaded from the token named [tokenName]. */
		fun loadCertificatesFromTokenFailed(
			tokenName: String,
			details: String? = null,
			cause: Throwable? = null,
		): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED, tokenName), details, cause)

		/** Listing the available certificates across discovered tokens failed unexpectedly. */
		fun listCertificatesFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_LIST_CERTS_FAILED), details, cause)

		/** The token identified by [tokenId] is not among the discovered tokens. */
		fun tokenNotFound(tokenId: String): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_TOKEN_NOT_FOUND, tokenId))

		/** The token named [tokenName] does not answer, or another operation still uses it. */
		fun tokenNotAnswering(tokenName: String): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_TOKEN_NOT_ANSWERING, tokenName))

		/** The PKCS#11 library of the token named [tokenName] lies under a path that Java cannot hand to Windows. */
		fun libraryNotLoadable(tokenName: String): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_LIBRARY_NOT_LOADABLE, tokenName))

		/** The certificate store of the operating system named [storeName] does not answer. */
		fun storeNotAnswering(storeName: String): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_STORE_NOT_ANSWERING, storeName))

		/** Unlocking a previously locked token failed unexpectedly. */
		fun unlockTokenFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_UNLOCK_TOKEN_FAILED), details, cause)

		/** The user cancelled the password prompt for a PKCS#12 file. */
		fun passwordEntryCancelled(): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_PASSWORD_ENTRY_CANCELLED))

		/** Certificates could not be loaded from a PKCS#12 file. */
		fun loadCertificatesFromFileFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_LOAD_CERTS_FROM_FILE_FAILED), details, cause)

		/** No certificate was available to sign with (no alias was requested). */
		fun noCertificateFound(): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_NO_CERT_FOUND))

		/** No certificate matching the requested [alias] was found. */
		fun noCertificateFoundForAlias(alias: String): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_NO_CERT_FOUND_FOR_ALIAS, alias))

		/**
		 * The requested [alias] names more than one certificate of its token, which is refused rather than
		 * guessed at. [certificates] lists them, each by the alias of its own and its issuer.
		 */
		fun aliasNotUnique(alias: String, certificates: String): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SIGNING_ALIAS_NOT_UNIQUE, alias, certificates))

		/**
		 * The PKCS#12 file holds more than one key, and no alias names the one to sign with, which is refused
		 * rather than guessed at.
		 */
		fun keystoreCertificateRequired(): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SIGNING_KEYSTORE_CERT_REQUIRED))

		/** Remote (server-delegated) signing failed. */
		fun remoteSigningFailed(details: String? = null, cause: Throwable? = null): SigningFailed =
			SigningFailed(LocalizableText.of(MessageKey.SIGNING_REMOTE_SIGNING_FAILED), details, cause)

		/**
		 * The server could not obtain a timestamp for a server-delegated signature (web target), which
		 * names neither the timestamp server nor why it failed.
		 */
		fun remoteTimestampFailed(details: String? = null, cause: Throwable? = null): TimestampError =
			TimestampError(LocalizableText.of(MessageKey.SERVER_TIMESTAMP_FAILED), details, cause)

		/**
		 * The server refused a server-delegated signature because its hash algorithm has expired (web
		 * target), which names neither the algorithm nor the date it expired on.
		 */
		fun remoteAlgorithmExpired(details: String? = null, cause: Throwable? = null): ExpiredAlgorithm =
			ExpiredAlgorithm(LocalizableText.of(MessageKey.SERVER_ALGORITHM_EXPIRED), details, cause)

		/**
		 * The server refused a server-delegated signature because the key of the signing certificate is of a
		 * type and size that have expired (web target), which names neither them nor the date.
		 */
		fun remoteKeyExpired(details: String? = null, cause: Throwable? = null): ExpiredKey =
			ExpiredKey(LocalizableText.of(MessageKey.SERVER_KEY_EXPIRED), details, cause)

		/**
		 * The server refused a server-delegated signature because the signing certificate has expired (web
		 * target), which names neither the certificate nor the date.
		 */
		fun remoteCertificateExpired(details: String? = null, cause: Throwable? = null): ExpiredCertificate =
			ExpiredCertificate(LocalizableText.of(MessageKey.SERVER_CERTIFICATE_EXPIRED), details, cause)

		/**
		 * The server refused a server-delegated signature because the signing certificate is not valid yet (web
		 * target), which names neither the certificate nor the date.
		 */
		fun remoteCertificateNotYetValid(details: String? = null, cause: Throwable? = null): CertificateNotYetValid =
			CertificateNotYetValid(LocalizableText.of(MessageKey.SERVER_CERTIFICATE_NOT_YET_VALID), details, cause)

		/**
		 * The server refused to sign at B-LT or higher because of the expired certificate of an earlier signature
		 * (web target), which names neither the signer nor the date.
		 */
		fun remoteEarlierCertificateExpired(
			details: String? = null,
			cause: Throwable? = null,
		): EarlierCertificateExpired = EarlierCertificateExpired(
			LocalizableText.of(MessageKey.SERVER_EARLIER_CERTIFICATE_EXPIRED), details, cause,
		)

		/**
		 * The server refused a server-delegated signature because the signing certificate, or a certificate
		 * above it in its chain, is revoked or suspended (web target), which does not name the certificate.
		 */
		fun remoteCertificateRevoked(details: String? = null, cause: Throwable? = null): CertificateRevoked =
			CertificateRevoked(LocalizableText.of(MessageKey.SERVER_CERTIFICATE_REVOKED), details, cause)

		/**
		 * The server could not access its signing certificates or their keys (web target), which does not
		 * say why.
		 */
		fun remoteTokenAccessFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SERVER_TOKEN_ACCESS_FAILED), details, cause)

		/**
		 * The server cannot sign with the chosen certificate and the algorithms that apply, as when the hash
		 * algorithm does not suit the key (web target), which names none of them.
		 */
		fun remoteParametersInvalid(details: String? = null, cause: Throwable? = null): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SERVER_INVALID_PARAMETERS), details, cause)

		/** The signing operation failed for an unclassified reason. */
		fun signingFailed(details: String? = null, cause: Throwable? = null): SigningFailed =
			SigningFailed(LocalizableText.of(MessageKey.SIGNING_SIGNING_FAILED), details, cause)

		/** The document would take up more memory than one document may. */
		fun unpacksTooLarge(): OversizedDocument =
			OversizedDocument(LocalizableText.of(MessageKey.DOCUMENT_UNPACKS_TOO_LARGE))

		/** The input is not a valid PDF or could not be parsed. */
		fun malformedDocument(details: String? = null, cause: Throwable? = null): MalformedDocument =
			MalformedDocument(LocalizableText.of(MessageKey.SIGNING_MALFORMED_PDF), details, cause)

		/** The input is a damaged PDF that opens, but would not any more, or would lose a part, once it is signed. */
		fun breaksWhenChanged(): MalformedDocument =
			MalformedDocument(LocalizableText.of(MessageKey.DOCUMENT_BREAKS_WHEN_CHANGED))

		/** The input is a PDF with something else before it in the file, so nothing can be added to it. */
		fun bytesBeforePdf(): MalformedDocument =
			MalformedDocument(LocalizableText.of(MessageKey.DOCUMENT_HAS_BYTES_BEFORE_PDF))

		/**
		 * The finished CMS signature exceeded the `/Contents` space reserved for it before the
		 * document was digested, so the save was aborted and the input is unchanged.
		 */
		fun signatureTooLarge(details: String? = null, cause: Throwable? = null): SigningFailed =
			SigningFailed(LocalizableText.of(MessageKey.SIGNING_SIGNATURE_TOO_LARGE), details, cause)

		/**
		 * The signature level [level] carries a timestamp, but no timestamp server is configured. The
		 * message names no way to configure one, since each frontend has its own.
		 */
		fun timestampServerRequired(level: String): TimestampError =
			TimestampError(LocalizableText.of(MessageKey.SIGNING_TSA_REQUIRED, level))

		/** The signature level [level] carries a timestamp, but the signature was asked for without one. */
		fun levelNeedsTimestamp(level: String): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SIGNING_LEVEL_NEEDS_TIMESTAMP, level))

		/**
		 * The signature was made, but below the level asked for or at an unknown one, as [text] says, and
		 * the caller does not take it for that reason. [details] holds the other warnings of the signing.
		 */
		fun levelNotReached(text: LocalizableText, details: String? = null): SigningFailed =
			SigningFailed(text, details)

		/**
		 * The hash algorithm [algorithm] expired on [expirationDate] per ETSI TS 119 312, and the
		 * configured level refuses it, with [details] saying what to do instead.
		 */
		fun expiredAlgorithm(algorithm: String, expirationDate: String, details: String? = null): ExpiredAlgorithm =
			ExpiredAlgorithm(
				LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, algorithm, expirationDate),
				details,
			)

		/**
		 * The certificate of the signature that [signer] made in the document expired on [expirationDate], before any
		 * timestamp covered the signature, so the document cannot be signed at B-LT or higher.
		 */
		fun earlierCertificateExpired(signer: String, expirationDate: String): EarlierCertificateExpired =
			EarlierCertificateExpired(
				LocalizableText.of(MessageKey.SIGNING_EARLIER_CERTIFICATE_EXPIRED, signer, expirationDate),
			)

		/**
		 * A signing key of the type [keyType] and [keySize] bits expired on [expirationDate], and the
		 * configured level refuses it, with [details] saying what to do instead.
		 */
		fun expiredKey(keyType: String, keySize: Int, expirationDate: String, details: String? = null): ExpiredKey =
			ExpiredKey(
				LocalizableText.of(MessageKey.SIGNING_KEY_EXPIRED, keyType, keySize.toString(), expirationDate),
				details,
			)

		/**
		 * The certificate issued to [certificate], a common name, expired on [expirationDate]. The message names
		 * no way to sign with it all the same, since each frontend has its own.
		 */
		fun certificateExpired(certificate: String, expirationDate: String): ExpiredCertificate =
			ExpiredCertificate(
				LocalizableText.of(MessageKey.SIGNING_CERTIFICATE_EXPIRED, certificate, expirationDate),
			)

		/** The certificate issued to [certificate], a common name, is valid from [startDate] on only. */
		fun certificateNotYetValid(certificate: String, startDate: String): CertificateNotYetValid =
			CertificateNotYetValid(
				LocalizableText.of(MessageKey.SIGNING_CERTIFICATE_NOT_YET_VALID, certificate, startDate),
			)

		/** The input PDF is encrypted or password-protected. */
		fun pdfEncrypted(details: String? = null, cause: Throwable? = null): EncryptedDocument =
			EncryptedDocument(LocalizableText.of(MessageKey.SIGNING_PDF_ENCRYPTED), details, cause)

		/** The input PDF's certification or an earlier signature forbids further signatures. */
		fun pdfLocked(details: String? = null, cause: Throwable? = null): LockedDocument =
			LockedDocument(LocalizableText.of(MessageKey.SIGNING_PDF_LOCKED), details, cause)

		/** Listing certificates from the server failed. */
		fun listCertificatesFromServerFailed(details: String? = null, cause: Throwable? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_LIST_CERTS_FROM_SERVER_FAILED), details, cause)

		/** Token unlock is not available on the web target. */
		fun tokenUnlockNotSupportedOnWeb(details: String? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_UNLOCK_NOT_SUPPORTED_WEB), details)

		/** Loading a PKCS#12 file is not available on the web target. */
		fun loadFileNotSupportedOnWeb(details: String? = null): TokenAccessError =
			TokenAccessError(LocalizableText.of(MessageKey.SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB), details)

		/** The chosen hash [hash] is incompatible with the chosen encryption [encryption]. */
		fun hashEncryptionIncompatible(hash: String, encryption: String, compatibleHashes: String): InvalidParameters =
			InvalidParameters(
				LocalizableText.of(MessageKey.SIGNING_HASH_ENCRYPTION_INCOMPATIBLE, hash, encryption, compatibleHashes)
			)

		/** The chosen hash [hash] is not supported by the Windows Certificate Store. */
		fun hashNotSupportedByWindowsStore(hash: String, details: String? = null): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SIGNING_HASH_NOT_SUPPORTED_WINDOWS, hash), details)

		/**
		 * The chosen encryption [encryption] is not one the selected key can sign with, as its
		 * algorithm is [keyAlgorithm].
		 */
		fun encryptionDoesNotFitKey(encryption: String, keyAlgorithm: String): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SIGNING_ENCRYPTION_KEY_MISMATCH, encryption, keyAlgorithm))

		/**
		 * The chosen encryption [encryption] cannot sign with a key on a PKCS#11 token or in the
		 * Windows Certificate Store.
		 */
		fun encryptionNotSupportedByToken(encryption: String, details: String? = null): InvalidParameters =
			InvalidParameters(LocalizableText.of(MessageKey.SIGNING_ENCRYPTION_NOT_SUPPORTED_BY_TOKEN, encryption), details)

		/**
		 * The certificate issued to [certificate], a common name, is revoked or suspended: the
		 * signing certificate, or a certificate above it in its chain.
		 */
		fun certificateRevoked(certificate: String, details: String? = null): CertificateRevoked =
			CertificateRevoked(LocalizableText.of(MessageKey.SIGNING_CERTIFICATE_REVOKED, certificate), details)
	}
}

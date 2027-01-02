package cz.pizavo.omnisign.domain.model.text

import kotlinx.serialization.Serializable

/**
 * Stable, locale-independent identifier for a user-facing message.
 *
 * Each frontend resolves a key to its own locale: composeApp (desktop and web) via Compose
 * Resources, while the CLI, the server, and logs fall back to the bundled English templates
 * in [EnglishMessages]. The enum serializes by name, so a server can hand a key (plus its
 * arguments) to the web client and let the client translate. A key the client was built without
 * reaches it as the English the server rendered it in (see [LocalizableTextSerializer]).
 */
@Serializable
enum class MessageKey {
	/** Extension target level is not higher than the document's current level. */
	ARCHIVING_TARGET_LEVEL_NOT_HIGHER,

	/** Every signature of the document is above the extension's target level already. */
	ARCHIVING_SIGNATURES_ABOVE_TARGET,

	/** The timestamp of an extension to B-T would take a signature's long-term validation data away. */
	ARCHIVING_LONG_TERM_DATA_LOST,

	/** No signature of the document verifies, so an extension would preserve nothing. */
	ARCHIVING_SIGNATURES_BROKEN,

	/** Extension to the requested level needs a timestamp server, but none is configured (arg: target level). */
	ARCHIVING_TSA_REQUIRED,

	/** The input PDF is encrypted or password-protected, so in-place extension is impossible. */
	ARCHIVING_PDF_ENCRYPTED,

	/** The input is not a valid PDF or could not be parsed. */
	ARCHIVING_MALFORMED_PDF,

	/** Revocation information for the signature could not be obtained. */
	ARCHIVING_REVOCATION_INFO_FAILED,

	/** A renewal would lack revocation data that may be had later, so it asked for no timestamp (arg: signers). */
	ARCHIVING_REVOCATION_DATA_AWAITED,

	/** A renewal found signatures that lead to nothing trusted, so it asked for no timestamp (arg: signers). */
	ARCHIVING_CHAIN_UNTRUSTED,

	/** A renewal could not check the certificate of the timestamp server, so it did not ask it (arg: its name). */
	ARCHIVING_TIMESTAMP_SERVER_DOUBTED,

	/** A document extension failed for an unclassified reason. */
	ARCHIVING_EXTENSION_FAILED,

	/** The archival timestamp did not fit the space reserved for it in the document. */
	ARCHIVING_TIMESTAMP_TOO_LARGE,

	/** The referenced file does not exist (arg: file path). */
	ARCHIVING_FILE_NOT_FOUND,

	/** Renewal status could not be determined because a timestamp's signing certificate is unresolvable. */
	ARCHIVING_RENEWAL_STATUS_UNDETERMINABLE,

	/** The archival-renewal check failed for an unclassified reason. */
	ARCHIVING_RENEWAL_CHECK_FAILED,

	/** The document's timestamp state could not be inspected. */
	ARCHIVING_TIMESTAMP_INSPECT_FAILED,

	/** A server-delegated document extension failed (web target). */
	ARCHIVING_REMOTE_EXTENSION_FAILED,

	/** Archival-renewal checks are unavailable on the web target (no filesystem access). */
	ARCHIVING_WEB_RENEWAL_UNSUPPORTED,

	/** A server-delegated document inspection failed (web target). */
	ARCHIVING_REMOTE_INSPECT_FAILED,

	/** Token discovery failed unexpectedly. */
	SIGNING_DISCOVER_TOKENS_FAILED,

	/** The user cancelled the PIN prompt for a token (arg: token name). */
	SIGNING_PIN_ENTRY_CANCELLED,

	/** The DSS signing token could not be created from the selected certificate. */
	SIGNING_CREATE_TOKEN_FAILED,

	/** The keystore file does not exist (arg: file path). */
	SIGNING_FILE_NOT_FOUND,

	/** Certificates could not be loaded from a token (arg: token name). */
	SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED,

	/** Listing the available certificates across discovered tokens failed unexpectedly. */
	SIGNING_LIST_CERTS_FAILED,

	/** The named token is not among the discovered tokens (arg: token id). */
	SIGNING_TOKEN_NOT_FOUND,

	/** A token does not answer, or another operation still uses it (arg: token name). */
	SIGNING_TOKEN_NOT_ANSWERING,

	/** The path of a token's PKCS#11 library keeps it from being loaded (arg: token name). */
	SIGNING_LIBRARY_NOT_LOADABLE,

	/** A certificate store of the operating system does not answer (arg: store name). */
	SIGNING_STORE_NOT_ANSWERING,

	/** Unlocking a previously locked token failed unexpectedly. */
	SIGNING_UNLOCK_TOKEN_FAILED,

	/** The user cancelled the password prompt for a PKCS#12 file. */
	SIGNING_PASSWORD_ENTRY_CANCELLED,

	/** Asks for the PIN of a token (arg: token name). */
	SIGNING_PIN_PROMPT,

	/** The title of the dialog that asks for a token's PIN. */
	SIGNING_PIN_PROMPT_TITLE,

	/** Asks for the password of a PKCS#12 file whose certificates are to be listed (arg: file name). */
	SIGNING_PKCS12_PASSWORD_PROMPT,

	/** The title of the dialog that asks for a PKCS#12 file's password to list its certificates. */
	SIGNING_PKCS12_PASSWORD_PROMPT_TITLE,

	/** Asks for the password of the PKCS#12 keystore to sign with (arg: file name). */
	SIGNING_KEYSTORE_PASSWORD_PROMPT,

	/** The title of the dialog that asks for the password of the keystore to sign with. */
	SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE,

	/** Certificates could not be loaded from a PKCS#12 file. */
	SIGNING_LOAD_CERTS_FROM_FILE_FAILED,

	/** No certificate was available to sign with (no alias requested). */
	SIGNING_NO_CERT_FOUND,

	/** No certificate matching the requested alias was found (arg: alias). */
	SIGNING_NO_CERT_FOUND_FOR_ALIAS,

	/** The requested alias names more than one certificate (args: alias, the certificates' own aliases and issuers). */
	SIGNING_ALIAS_NOT_UNIQUE,

	/** A PKCS#12 file holds more than one key, and no alias names the one to sign with. */
	SIGNING_KEYSTORE_CERT_REQUIRED,

	/** Remote (server-delegated) signing failed. */
	SIGNING_REMOTE_SIGNING_FAILED,

	/** Web target: the server rejected the operation because the resolved profile configuration is not valid for it. */
	SERVER_INVALID_CONFIGURATION,

	/** Web target: the server does not permit timestamping. */
	SERVER_TIMESTAMP_NOT_ALLOWED,

	/** Web target: the server does not permit the selected signing certificate. */
	SERVER_CERTIFICATE_NOT_ALLOWED,

	/** Web target: the document is larger than the server accepts, which the app could not learn. */
	SERVER_FILE_TOO_LARGE,

	/** Web target: the document is larger than the server accepts (arg: that limit, as `byteSizeText` writes it). */
	SERVER_FILE_TOO_LARGE_AT_MOST,

	/** Web target: the server does not permit the operation, though it did when the app loaded. */
	SERVER_OPERATION_DISABLED,

	/** Web target: the server refused the request because too many came from the same network address. */
	SERVER_RATE_LIMIT_EXCEEDED,

	/** Web target: the server already has as many documents as it takes from one user or network address at a time. */
	SERVER_TOO_MANY_DOCUMENTS,

	/** Web target: the server already has as many documents as it takes from everyone together at a time. */
	SERVER_BUSY,

	/** Web target: the server gave up an upload that stopped or was too slow. */
	SERVER_UPLOAD_TOO_SLOW,

	/** Web target: the server could not obtain a timestamp for the signature or the extension. */
	SERVER_TIMESTAMP_FAILED,

	/** Web target: the server refused to sign with a hash algorithm that has expired. */
	SERVER_ALGORITHM_EXPIRED,

	/** Web target: the server refused to sign with a certificate whose key is of an expired type and size. */
	SERVER_KEY_EXPIRED,

	/** Web target: the server refused to sign with a certificate that has expired. */
	SERVER_CERTIFICATE_EXPIRED,

	/** Web target: the server refused to sign with a certificate that is not valid yet. */
	SERVER_CERTIFICATE_NOT_YET_VALID,

	/**
	 * Web target: the server refused to sign at B-LT or higher, as the certificate of an earlier signature expired
	 * before any timestamp covered it.
	 */
	SERVER_EARLIER_CERTIFICATE_EXPIRED,

	/** Web target: the server refused to sign, as a certificate in the signing chain is revoked or suspended. */
	SERVER_CERTIFICATE_REVOKED,

	/** Web target: the server could not access its signing certificates or their keys. */
	SERVER_TOKEN_ACCESS_FAILED,

	/** Web target: the server cannot sign with the chosen certificate and the algorithms that apply. */
	SERVER_INVALID_PARAMETERS,

	/** Web target: the validation policy set on the server cannot be used. */
	SERVER_INVALID_POLICY,

	/** Web target: the server could not read its trusted certificates. */
	SERVER_TRUST_STORE_FAILED,

	/** The signing operation failed for an unclassified reason. */
	SIGNING_SIGNING_FAILED,

	/** Listing certificates from the server failed. */
	SIGNING_LIST_CERTS_FROM_SERVER_FAILED,

	/** Token unlock is not available on the web target. */
	SIGNING_UNLOCK_NOT_SUPPORTED_WEB,

	/** Loading a PKCS#12 file is not available on the web target. */
	SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB,

	/** Hash and encryption algorithms are incompatible (args: hash, encryption, compatible hashes). */
	SIGNING_HASH_ENCRYPTION_INCOMPATIBLE,

	/** The chosen hash algorithm is not supported by the Windows Certificate Store (arg: hash). */
	SIGNING_HASH_NOT_SUPPORTED_WINDOWS,

	/** The chosen encryption algorithm does not fit the selected key (args: encryption, key algorithm). */
	SIGNING_ENCRYPTION_KEY_MISMATCH,

	/**
	 * The chosen encryption algorithm cannot sign with a key on a PKCS#11 token or in the Windows
	 * Certificate Store (arg: encryption).
	 */
	SIGNING_ENCRYPTION_NOT_SUPPORTED_BY_TOKEN,

	/**
	 * The signing certificate, or a certificate above it in its chain, is revoked or suspended
	 * (arg: the revoked certificate's common name).
	 */
	SIGNING_CERTIFICATE_REVOKED,

	/** The signing certificate has expired (args: its common name, when it expired). */
	SIGNING_CERTIFICATE_EXPIRED,

	/** The signing certificate is not valid yet (args: its common name, from when on it is valid). */
	SIGNING_CERTIFICATE_NOT_YET_VALID,

	/** The input PDF is encrypted or password-protected, so it cannot be signed without its password. */
	SIGNING_PDF_ENCRYPTED,

	/** The input PDF's certification or an earlier signature forbids further signatures. */
	SIGNING_PDF_LOCKED,

	/** The input is not a valid PDF or could not be parsed for signing. */
	SIGNING_MALFORMED_PDF,

	/** The finished signature did not fit the space reserved for it in the document. */
	SIGNING_SIGNATURE_TOO_LARGE,

	/** The signature level carries a timestamp, but no timestamp server is configured (arg: level). */
	SIGNING_TSA_REQUIRED,

	/** The signature level carries a timestamp, but the signature was asked for without one (arg: level). */
	SIGNING_LEVEL_NEEDS_TIMESTAMP,

	/**
	 * The ETSI TS 119 312 expiration date of the signature's hash algorithm has passed (args: hash
	 * algorithm, expiration date).
	 */
	SIGNING_ALGORITHM_EXPIRED,

	/**
	 * The ETSI TS 119 312 expiration date of the signing key's type and size has passed (args: type of the
	 * key, its size in bits, expiration date).
	 */
	SIGNING_KEY_EXPIRED,

	/**
	 * The validation policy does not list the algorithm the signing key signs with, so validators do not
	 * accept its signature (arg: the algorithm).
	 */
	SIGNING_KEY_TYPE_NOT_LISTED,

	/**
	 * The certificate of a signature the document already holds expired before any timestamp covered it, so the
	 * document gets no timestamp any more, which signing at B-LT or higher would add (args: name of the signer, end
	 * of the certificate's validity).
	 */
	SIGNING_EARLIER_CERTIFICATE_EXPIRED,

	/**
	 * The ETSI TS 119 312 expiration date of the timestamp server's hash algorithm has passed (args:
	 * hash algorithm, expiration date).
	 */
	TIMESTAMP_ALGORITHM_EXPIRED,

	/** The timestamp server could not be reached (arg: its URL). */
	TIMESTAMP_SERVER_UNREACHABLE,

	/** The proxy the timestamp request goes through could not be reached (arg: the timestamp server's URL). */
	TIMESTAMP_PROXY_UNREACHABLE,

	/** The proxy did not pass the timestamp request on (arg: the timestamp server's URL). */
	TIMESTAMP_PROXY_REFUSED,

	/** The timestamp server has no time for the request at the moment (arg: its URL). */
	TIMESTAMP_SERVER_BUSY,

	/**
	 * The timestamp server has no time for the request at the moment (args: its URL, the time after which it
	 * wants to be asked again).
	 */
	TIMESTAMP_SERVER_BUSY_UNTIL,

	/** The timestamp server answered with something other than an RFC 3161 timestamp token (arg: its URL). */
	TIMESTAMP_MALFORMED_RESPONSE,

	/** The timestamp server produced no timestamp token and named no failure (arg: its URL). */
	TIMESTAMP_NO_TOKEN,

	/** The timestamp server answered with a timestamp that does not verify (arg: its URL). */
	TIMESTAMP_NOT_VERIFIED,

	/** The timestamp server refused the request (args: its URL, the RFC 3161 failures it named). */
	TIMESTAMP_REJECTED,

	/**
	 * The timestamp server refused the request for its hash algorithm, which is not SHA-256 (args: its
	 * URL, the RFC 3161 failures it named, the hash algorithm).
	 */
	TIMESTAMP_HASH_REJECTED,

	/**
	 * The timestamp server refused the request for its hash algorithm, SHA-256 (args: its URL, the RFC
	 * 3161 failures it named).
	 */
	TIMESTAMP_SHA256_REJECTED,

	/** Checking the document takes more computing time than one document may. */
	DOCUMENT_TOO_COSTLY,

	/** Local (DSS-backed) document validation failed for an unclassified reason. */
	VALIDATION_VALIDATION_FAILED,

	/** Remote (server-delegated) document validation failed. */
	VALIDATION_REMOTE_VALIDATION_FAILED,

	/** The document to validate is not a PDF, is damaged, or needs a password to open. */
	VALIDATION_INVALID_DOCUMENT,

	/** The document would take up more memory than one document may, unpacked or as objects. */
	DOCUMENT_UNPACKS_TOO_LARGE,

	/** The PDF opens, but would not any more, or would lose a part, once a signature or a timestamp is added to it. */
	DOCUMENT_BREAKS_WHEN_CHANGED,

	/** Something else comes before the PDF in the file, so no signature or timestamp can be added to it. */
	DOCUMENT_HAS_BYTES_BEFORE_PDF,

	/** The custom validation policy is selected, but no policy file is set. */
	VALIDATION_POLICY_FILE_NOT_SET,

	/** The validation policy file does not exist, is not a regular file, or cannot be read (arg: file path). */
	VALIDATION_POLICY_FILE_UNREADABLE,

	/** The file could not be loaded as a validation policy (arg: file path). */
	VALIDATION_POLICY_FILE_INVALID,

	/** The supplied bytes could not be parsed as an X.509 certificate. */
	TRUSTSTORE_PARSE_FAILED,

	/** Writing the certificate into the trust store failed. */
	TRUSTSTORE_STORE_FAILED,

	/** A trust store operation failed for an unclassified reason. */
	TRUSTSTORE_OPERATION_FAILED,

	/** No stored certificate exists to reference from the global scope (arg: fingerprint). */
	TRUSTSTORE_NO_STORED_CERT_GLOBAL,

	/** No stored certificate exists to reference from a profile scope (args: fingerprint, profile name). */
	TRUSTSTORE_NO_STORED_CERT_PROFILE,

	/** No trusted certificate is present in the global scope (arg: fingerprint). */
	TRUSTSTORE_NOT_FOUND_GLOBAL,

	/** No trusted certificate is present in a profile scope (args: fingerprint, profile name). */
	TRUSTSTORE_NOT_FOUND_PROFILE,

	/** The trust store's index cannot be read, so the store is left as it is (arg: index file path). */
	TRUSTSTORE_INDEX_UNREADABLE,

	/**
	 * The stored copies of certificates in the trust store cannot be read, so the operation that needs them
	 * stops (arg: their subjects, separated by semicolons).
	 */
	TRUSTSTORE_CERTIFICATES_UNREADABLE,

	/** The unusable stored copy of a certificate that is added again could not be replaced (arg: file path). */
	TRUSTSTORE_COPY_NOT_REPLACED,

	/** Another process is changing the trust store, so a change to it was not made. */
	TRUSTSTORE_BUSY,

	/** Loading the on-disk configuration failed for an unclassified reason. */
	CONFIG_LOAD_FAILED,

	/** Saving the on-disk configuration failed for an unclassified reason. */
	CONFIG_SAVE_FAILED,

	/** The on-disk configuration file exists but cannot be read or decoded, so it was left as it is (arg: file path). */
	CONFIG_UNREADABLE,

	/** There is no on-disk configuration file, and it cannot be created (arg: file path). */
	CONFIG_NOT_CREATED,

	/**
	 * The on-disk configuration file exists but cannot be read, so a save that would replace it was
	 * refused (arg: file path).
	 */
	CONFIG_UNREADABLE_NOT_OVERWRITTEN,

	/** Another process is changing the configuration, so a change to it was not made. */
	CONFIG_BUSY,

	/** The on-disk configuration file is read-only, so a save that would replace it was refused (arg: file path). */
	CONFIG_READ_ONLY,

	/** Serializing the configuration to a text format failed (arg: format name). */
	CONFIG_SERIALIZE_FAILED,

	/** Deserializing the configuration from a text format failed (arg: format name). */
	CONFIG_DESERIALIZE_FAILED,

	/** A document read as the global settings holds a full configuration. */
	CONFIG_DOCUMENT_APP_NOT_GLOBAL,

	/** A document read as a profile holds a full configuration. */
	CONFIG_DOCUMENT_APP_NOT_PROFILE,

	/** A document read as a full configuration holds only the global settings. */
	CONFIG_DOCUMENT_GLOBAL_NOT_APP,

	/** A document read as a profile holds only the global settings. */
	CONFIG_DOCUMENT_GLOBAL_NOT_PROFILE,

	/** A document read as a full configuration holds a single profile. */
	CONFIG_DOCUMENT_PROFILE_NOT_APP,

	/** A document read as the global settings holds a single profile. */
	CONFIG_DOCUMENT_PROFILE_NOT_GLOBAL,

	/** A document read as a configuration holds no OmniSign configuration. */
	CONFIG_DOCUMENT_NOT_CONFIGURATION,

	/** Loading the configuration from the server over the API failed. */
	CONFIG_LOAD_FROM_SERVER_FAILED,

	/** Saving the configuration is not available on the web target. */
	CONFIG_SAVE_NOT_SUPPORTED_WEB,

	/** The server's signing configuration is fixed at startup and cannot be mutated at runtime. */
	CONFIG_SERVER_READ_ONLY,

	/** The system credential store did not keep a password the configuration would refer to. */
	CONFIG_PASSWORD_STORE_FAILED,

	/** A password would be stored for a username or an address that holds a NUL character, so it was not. */
	CONFIG_PASSWORD_NAME_INVALID,

	/** The trust store lacks the bytes for a certificate the archive references (arg: fingerprint). */
	CONFIG_MISSING_CERTIFICATE_BYTES,

	/** The archive references a certificate whose DER entry is absent (arg: fingerprint). */
	CONFIG_MISSING_DER_ENTRY,

	/** The configuration archive does not contain a `config.*` entry. */
	CONFIG_ARCHIVE_MISSING_CONFIG_ENTRY,

	/** The configuration archive's config entry has an unrecognized format (arg: entry name). */
	CONFIG_ARCHIVE_UNRECOGNIZED_FORMAT,

	/** The configuration archive's trust manifest could not be parsed. */
	CONFIG_ARCHIVE_CORRUPT_MANIFEST,

	/** The configuration archive holds no trust manifest. */
	CONFIG_ARCHIVE_MISSING_MANIFEST,

	/** A newer OmniSign made the configuration archive, its trust manifest of a newer format (arg: format version). */
	CONFIG_ARCHIVE_NEWER_VERSION,

	/** The configuration archive could not be read. */
	CONFIG_ARCHIVE_UNREADABLE,

	/** The default hash algorithm cannot be disabled while it is the default (arg: algorithm). */
	CONFIG_CANNOT_DISABLE_DEFAULT_HASH,

	/** The default encryption algorithm cannot be disabled while it is the default (arg: algorithm). */
	CONFIG_CANNOT_DISABLE_DEFAULT_ENCRYPTION,

	/** A profile disables its own hash algorithm override (args: profile name, algorithm). */
	CONFIG_PROFILE_DISABLES_OWN_HASH,

	/** A profile disables its own encryption algorithm override (args: profile name, algorithm). */
	CONFIG_PROFILE_DISABLES_OWN_ENCRYPTION,

	/** The hash algorithm the timestamp server is set to cannot be disabled (arg: algorithm). */
	CONFIG_CANNOT_DISABLE_TIMESTAMP_HASH,

	/** A profile disables the hash algorithm its timestamp server is set to (args: profile name, algorithm). */
	CONFIG_PROFILE_DISABLES_OWN_TIMESTAMP_HASH,

	/** A date of the global algorithm constraints is not in the form YYYY-MM-DD (args: field, text). */
	CONFIG_ALGORITHM_DATE_INVALID,

	/** A date of a profile's algorithm constraints is not in the form YYYY-MM-DD (args: profile name, field, text). */
	CONFIG_PROFILE_ALGORITHM_DATE_INVALID,

	/** A trusted certificate the imported global settings carry inline cannot be read. */
	CONFIG_TRUSTED_CERTIFICATE_UNREADABLE,

	/** A trusted certificate an imported profile carries inline cannot be read (arg: profile name). */
	CONFIG_PROFILE_TRUSTED_CERTIFICATE_UNREADABLE,

	/** The hash algorithm to sign with is disabled in the configuration (arg: algorithm). */
	CONFIG_HASH_DISABLED,

	/** The encryption algorithm to sign with is disabled in the configuration (arg: algorithm). */
	CONFIG_ENCRYPTION_DISABLED,

	/** The hash algorithm of the timestamp server is disabled in the configuration (arg: algorithm). */
	CONFIG_TIMESTAMP_HASH_DISABLED,

	/**
	 * One configuration layer selects a hash algorithm that one or more layers disable (args: algorithm, the
	 * selecting layer, the disabling layers, both as `ConfigLayer.phrase` writes them).
	 */
	CONFIG_HASH_SELECTED_BUT_DISABLED,

	/**
	 * One configuration layer selects an encryption algorithm that one or more layers disable (args: algorithm,
	 * the selecting layer, the disabling layers, both as `ConfigLayer.phrase` writes them).
	 */
	CONFIG_ENCRYPTION_SELECTED_BUT_DISABLED,

	/** No profile with the requested name exists (arg: profile name). */
	CONFIG_PROFILE_NOT_FOUND,

	/** A profile with the name a new profile was given exists already (arg: profile name). */
	CONFIG_PROFILE_EXISTS,

	/** A new profile was given the name that stands for no profile, `none` in any case (arg: profile name). */
	CONFIG_PROFILE_NAME_RESERVED,

	/** No profile with the requested name was found for a trusted-list operation (arg: profile name). */
	CONFIG_NO_PROFILE_NAMED,

	/** No trusted list with the requested name exists in the global scope (arg: name). */
	CONFIG_TRUSTED_LIST_NOT_FOUND,

	/** No trusted list with the requested name exists in a profile (args: name, profile name). */
	CONFIG_TRUSTED_LIST_NOT_FOUND_IN_PROFILE,

	/** No TSP with the requested name exists in a draft (args: TSP name, draft name). */
	CONFIG_TSP_NOT_FOUND,

	/** No service with the requested name exists under a TSP (args: service name, TSP name). */
	CONFIG_SERVICE_NOT_FOUND,

	/** No TL builder draft with the requested name exists (arg: name). */
	CONFIG_DRAFT_NOT_FOUND,

	/** A draft could not be compiled into a trusted list (args: list name, what stopped it). */
	CONFIG_TRUSTED_LIST_COMPILE_FAILED,

	/** A compiled trusted list could not be written (args: list name, file path, what stopped it). */
	CONFIG_TRUSTED_LIST_WRITE_FAILED,

	/** No renewal job with the requested name exists (arg: name). */
	CONFIG_RENEWAL_JOB_NOT_FOUND,

	/** A renewal job was given a blank name (no args). */
	CONFIG_RENEWAL_JOB_NAME_BLANK,

	/** A renewal job was given a renewal buffer under one day (args: name, days). */
	CONFIG_RENEWAL_JOB_BUFFER_DAYS_INVALID,

	/** A renewal job was given a negative number of backups to keep (args: name, count). */
	CONFIG_RENEWAL_JOB_BACKUPS_INVALID,

	/** No PKCS#11 library with the requested name is registered (arg: name). */
	CONFIG_PKCS11_LIBRARY_NOT_FOUND,

	/** No configuration serializer is registered for the requested format (arg: format). */
	CONFIG_NO_SERIALIZER_FOR_FORMAT,

	/** Chain role: the end-entity signing certificate. */
	CERT_ROLE_SIGNING_CERTIFICATE,

	/** Chain role: the end-entity timestamp certificate. */
	CERT_ROLE_TIMESTAMP_CERTIFICATE,

	/** Chain role: a self-signed root certificate authority. */
	CERT_ROLE_ROOT_CA,

	/** Chain role: a non-self-signed (issued) certificate authority. */
	CERT_ROLE_CERTIFICATE_AUTHORITY,

	/** Chain role: an intermediate certificate authority between the leaf and the root. */
	CERT_ROLE_INTERMEDIATE_CA,

	/** Trust origin: the app-managed global trust store. */
	TRUST_SOURCE_GLOBAL_STORE,

	/** Trust origin: a named profile's trust store (arg: profile name). */
	TRUST_SOURCE_PROFILE,

	/** Trust origin: a trusted list other than the EU LOTL, with no specific name. */
	TRUST_SOURCE_TRUSTED_LIST,

	/** Revocation row label: the status the responder asserted. */
	REVOCATION_LABEL_STATUS,

	/** Revocation row label: the revocation mechanism (OCSP/CRL). */
	REVOCATION_LABEL_METHOD,

	/** Revocation row label: where the token came from. */
	REVOCATION_LABEL_SOURCE,

	/** Revocation row label: the responder / distribution-point address. */
	REVOCATION_LABEL_RESPONDER,

	/** Revocation row label: OCSP response production time. */
	REVOCATION_LABEL_RESPONSE_PRODUCED,

	/** Revocation row label: OCSP status validity start. */
	REVOCATION_LABEL_STATUS_AS_OF,

	/** Revocation row label: OCSP status validity end. */
	REVOCATION_LABEL_FRESH_UNTIL,

	/** Revocation row label: CRL issuance time. */
	REVOCATION_LABEL_CRL_ISSUED,

	/** Revocation row label: next scheduled CRL time. */
	REVOCATION_LABEL_NEXT_CRL_BY,

	/** Revocation row label: generic production time. */
	REVOCATION_LABEL_PRODUCED_AT,

	/** Revocation row label: generic validity-window start. */
	REVOCATION_LABEL_THIS_UPDATE,

	/** Revocation row label: generic validity-window end. */
	REVOCATION_LABEL_NEXT_UPDATE,

	/** Revocation row label: date the certificate was revoked. */
	REVOCATION_LABEL_REVOKED_ON,

	/** Revocation row label: revocation reason code. */
	REVOCATION_LABEL_REASON,

	/** Revocation row label: whether the validation accepted the check as evidence. */
	REVOCATION_LABEL_ACCEPTED,

	/** Revocation acceptance value: the validation did not accept the check. */
	REVOCATION_NOT_ACCEPTED,

	/** Revocation source: embedded in the document and sealed by a document timestamp. */
	REVOCATION_SOURCE_EMBEDDED_SEALED,

	/** Revocation source: embedded in the document, not timestamp-protected. */
	REVOCATION_SOURCE_EMBEDDED,

	/** Revocation source: retrieved online during validation. */
	REVOCATION_SOURCE_ONLINE,

	/** Revocation status value: GOOD (not revoked). */
	REVOCATION_STATUS_GOOD,

	/** Revocation status value: REVOKED. */
	REVOCATION_STATUS_REVOKED,

	/** Revocation status value: UNKNOWN. */
	REVOCATION_STATUS_UNKNOWN,

	/** Revocation conclusion: the certificate was revoked as of a time (arg: time). */
	REVOCATION_CONCLUSION_REVOKED,

	/**
	 * Revocation conclusion: the certificate was not revoked as of a time but was revoked later
	 * (args: time, revocation date).
	 */
	REVOCATION_CONCLUSION_REVOKED_LATER,

	/** Revocation conclusion: the certificate was not revoked as of a time (arg: time). */
	REVOCATION_CONCLUSION_NOT_REVOKED,

	/** Revocation conclusion: undetermined status as of a time (arg: time). */
	REVOCATION_CONCLUSION_UNDETERMINED,

	/** Revocation conclusion: the certificate was revoked, and the time of the signature is unknown. */
	REVOCATION_CONCLUSION_REVOKED_TIME_UNKNOWN,

	/** Revocation conclusion: undetermined status, because the time of the signature is unknown. */
	REVOCATION_CONCLUSION_UNDETERMINED_TIME_UNKNOWN,

	/** Trust tier label: qualified certificate on a QSCD. */
	TRUST_TIER_QUALIFIED,

	/** Trust tier label: qualified certificate without confirmed QSCD. */
	TRUST_TIER_RECOGNIZED,

	/** Trust tier label: not qualified, or qualification undetermined. */
	TRUST_TIER_NOT_QUALIFIED,

	/** Qualification info: the private key resides in a QSCD at the best-signature time. */
	SIGNATURE_QSCD_RESIDENCE,

	/** Sanitized warning: CRL/OCSP revocation data could not be retrieved (arg: affected-count phrase). */
	WARNING_REVOCATION_NOT_FOUND,

	/**
	 * Revocation data was left out because the document needs more of it than one operation fetches, which is a
	 * fact about the document rather than about certain certificates.
	 */
	WARNING_REVOCATION_DOWNLOADS_LIMITED,

	/**
	 * Sanitized warning: revocation data was retrieved but rejected because it was issued after the
	 * certificate expired, so its issuer no longer vouches for that period (arg: affected-count phrase).
	 */
	WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY,

	/**
	 * Sanitized warning: a certificate names no CRL distribution point or OCSP address, so the
	 * timestamps and revocation data signed under it are disregarded while long-term validation data
	 * is gathered (arg: affected-count phrase).
	 */
	WARNING_REVOCATION_ACCESS_POINT_MISSING,

	/** Sanitized warning: revocation checks skipped for an untrusted chain (arg: affected-count phrase). */
	WARNING_REVOCATION_UNTRUSTED_CHAIN,

	/**
	 * Sanitized warning: the certificate of the issuer of a certificate was not found, so its chain is
	 * incomplete (arg: the name of the certificate's holder).
	 */
	WARNING_ISSUER_NOT_FOUND,

	/** Sanitized warning: a certificate's revocation status could not be confirmed (arg: affected-count phrase). */
	WARNING_REVOCATION_STATUS_UNKNOWN,

	/** Sanitized warning: revocation data required for proof-of-existence is missing (arg: affected-count phrase). */
	WARNING_REVOCATION_POE_MISSING,

	/**
	 * Sanitized warning: embedded revocation data predates the timestamp's proof-of-existence, and the
	 * issuer guarantees newer data by a time (args: affected-count phrase, due time).
	 */
	WARNING_REVOCATION_POE_STALE_BY_TIME,

	/** Sanitized warning: embedded revocation data predates the timestamp's proof-of-existence (arg: affected-count phrase). */
	WARNING_REVOCATION_POE_STALE_GENERIC,

	/**
	 * Sanitized warning: signing-chain revocation data predates the signature, and the issuer guarantees
	 * newer data by a time (args: affected-count phrase, due time).
	 */
	WARNING_FRESH_REVOCATION_MISSING_BY_TIME,

	/** Sanitized warning: signing-chain revocation data predates the signature (arg: affected-count phrase). */
	WARNING_FRESH_REVOCATION_MISSING_GENERIC,

	/**
	 * Sanitized warning: revocation data shows a certificate in a signature's chain revoked or suspended
	 * before the signature's proof-of-existence, or of unknown status (arg: affected-count phrase).
	 */
	WARNING_CERTIFICATE_REVOKED,

	/** A signature the document already holds does not verify (arg: name of the signer). */
	WARNING_SIGNATURE_BROKEN,

	/** A signature the document already holds cannot be verified by anyone, as its signing certificate is missing. */
	WARNING_SIGNATURE_UNVERIFIABLE,

	/** Sanitized warning: a timestamp in the document fails verification (arg: affected-count phrase). */
	WARNING_TIMESTAMP_BROKEN,

	/** Sanitized warning: a timestamp's proof-of-existence could not be established, the TSA being untrusted (arg: affected-count phrase). */
	WARNING_TIMESTAMP_UNTRUSTED,

	/** An extension passed over a timestamp the document holds, as nobody trusts its server (arg: its name). */
	WARNING_TIMESTAMP_PASSED_OVER,

	/** An extension added a timestamp by the configured server, which nobody trusts (arg: its name). */
	WARNING_TIMESTAMP_SERVER_UNTRUSTED,

	/** Sanitized warning: one or more certificates carry malformed extensions that could not be parsed. */
	WARNING_CERTIFICATE_PARSE_ERROR,

	/** Sanitized warning: the timestamp server reported a failure (PKIFailureInfo). */
	WARNING_TSP_FAILURE,

	/**
	 * Signing: the signature is below the level asked for, because revocation data is missing from the
	 * document (args: level reached, level asked for).
	 */
	WARNING_LEVEL_REVOCATION_DATA_MISSING,

	/**
	 * Signing: the signature is below the level asked for, because no revocation data was embedded for
	 * certificates whose chain ends at no trusted one (args: affected-count phrase, level reached, level
	 * asked for).
	 */
	WARNING_LEVEL_CHAIN_UNTRUSTED,

	/**
	 * Signing: the signature is below the level asked for, because the certificate of the issuer of a signer
	 * or of a timestamp server was not found (args: the names of the holders of the certificates without an
	 * issuer, level reached, level asked for).
	 */
	WARNING_LEVEL_ISSUER_MISSING,

	/**
	 * Signing: the signature is below the level asked for, because the document lacks a timestamp (args:
	 * level reached, level asked for).
	 */
	WARNING_LEVEL_TIMESTAMP_MISSING,

	/** Signing: the level the signature reached could not be read back from the document (arg: level asked for). */
	WARNING_LEVEL_UNCONFIRMED,

	/**
	 * Extending: a signature locks the fields that the document does not have yet, so a program may take the
	 * field of the timestamp for a change that the signature forbids.
	 */
	WARNING_TIMESTAMP_FIELD_LOCKED,

	/** Trusted-list loading: one or more trusted lists could not be refreshed (arg: count phrase; arg: failed hosts). */
	WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE,

	/** Trusted-list loading: a custom trusted list was not loaded because its signing certificate cannot be read (arg: list name; arg: certificate path). */
	WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE,

	/** Trusted-list loading: one or more trusted lists were not used because their signature could not be verified (arg: count phrase; arg: their hosts). */
	WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,

	/**
	 * Trusted-list loading: one or more trusted lists were not used because their content could not be read as
	 * a trusted list (arg: count phrase; arg: their hosts).
	 */
	WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,

	/** Validation: a signature's trust anchor is trusted for timestamping only, not for signing. */
	VALIDATION_SIGNATURE_POLICY_UNTRUSTED,

	/** Validation: a timestamp's trust anchor is trusted as a CA only, not for timestamping. */
	VALIDATION_TIMESTAMP_POLICY_UNTRUSTED,

	/** Validation: a signature's verdict was reached without a timestamp the trust policy rejects. No arguments. */
	VALIDATION_REJECTED_TIMESTAMP_NO_PROOF,

	/**
	 * Validation: a signature or timestamp rests on a trusted certificate that is no certificate authority and
	 * did not sign it itself. No arguments.
	 */
	VALIDATION_ISSUED_BY_NON_AUTHORITY,

	/** Validation: an OCSP response was left out, as its signer may not answer for the certificate. No arguments. */
	VALIDATION_OCSP_RESPONSE_DISREGARDED,

	/** Validation: the signature's hash algorithm is disabled in the active configuration (arg: algorithm). */
	VALIDATION_HASH_DISABLED,

	/** Validation: the signature's encryption algorithm is disabled in the active configuration (arg: algorithm). */
	VALIDATION_ENCRYPTION_DISABLED,

	/** Validation: the EU LOTL could not be downloaded, leaving a signature or timestamp unverifiable against EU trust. */
	VALIDATION_EU_LOTL_UNAVAILABLE,

	/** Report notice that the trust store could not be read, so its certificates were not used. No arguments. */
	VALIDATION_TRUST_STORE_UNREADABLE,

	/** Report notice that a certificate of the trust store could not be read, so it was not used (arg: its subject). */
	VALIDATION_TRUSTED_CERTIFICATE_UNREADABLE,

	/**
	 * The document could not be compared with what a signature or a document timestamp covers, so nobody knows whether
	 * it was changed afterwards. No arguments.
	 */
	VALIDATION_STATE_NOT_COMPARED,

	/** Validation: files were attached, exchanged or removed after a signature or a timestamp was made. No arguments. */
	VALIDATION_ATTACHMENTS_CHANGED,

	/** Validation: the scripts of the document were changed after a signature or a timestamp was made. No arguments. */
	VALIDATION_SCRIPTS_CHANGED,

	/** Text report: its title. */
	REPORT_TITLE,

	/** Text report label: the name of the validated document. */
	REPORT_LABEL_DOCUMENT,

	/** Text report label: when the document was validated. */
	REPORT_LABEL_VALIDATION_TIME,

	/** Text report label: the result of the document as a whole. */
	REPORT_LABEL_OVERALL_RESULT,

	/** Text report label: the trust tier of a signature or of the document. */
	REPORT_LABEL_TRUST_TIER,

	/** Text report value: the document is valid. */
	REPORT_RESULT_VALID,

	/** Text report value: the document is invalid. */
	REPORT_RESULT_INVALID,

	/** Text report value: the validity of the document could not be determined. */
	REPORT_RESULT_INDETERMINATE,

	/** Text report value: the document has no signatures. */
	REPORT_RESULT_NO_SIGNATURES,

	/** Text report: stands in place of the signatures of a document that has none. */
	REPORT_NO_SIGNATURES_FOUND,

	/** Text report heading: a signature (args: its number, how many there are). */
	REPORT_SECTION_SIGNATURE,

	/** Text report label: the indication of a signature or timestamp. */
	REPORT_LABEL_INDICATION,

	/** Text report value: a signature or timestamp passed. */
	REPORT_INDICATION_TOTAL_PASSED,

	/** Text report value: a signature or timestamp failed. */
	REPORT_INDICATION_TOTAL_FAILED,

	/** Text report value: whether a signature or timestamp is valid could not be determined. */
	REPORT_INDICATION_INDETERMINATE,

	/** Text report label: why an indication is not a pass, as a code of ETSI EN 319 102-1. */
	REPORT_LABEL_SUB_INDICATION,

	/** Text report label: the signer's name. */
	REPORT_LABEL_SIGNED_BY,

	/** Text report label: the PAdES level of a signature. */
	REPORT_LABEL_LEVEL,

	/** Text report label: the time of a signature. */
	REPORT_LABEL_TIME,

	/** Text report label: the eIDAS qualification of a signature or timestamp. */
	REPORT_LABEL_QUALIFICATION,

	/** Text report label: the hash algorithm of a signature. */
	REPORT_LABEL_HASH_ALGORITHM,

	/** Text report label: the encryption algorithm of a signature. */
	REPORT_LABEL_ENCRYPTION,

	/** Text report label: when a timestamp was made. */
	REPORT_LABEL_PRODUCTION_TIME,

	/** Text report value: a signature or timestamp has what the label names, membership of the EU LOTL. */
	REPORT_YES,

	/** Text report value: stands in place of a date the validation could not find. */
	REPORT_DATE_UNKNOWN,

	/** Text report heading: the errors of a signature or timestamp. */
	REPORT_SECTION_ERRORS,

	/** Text report heading: the warnings of a signature or timestamp. */
	REPORT_SECTION_WARNINGS,

	/** Text report heading: the informational messages of a signature or timestamp. */
	REPORT_SECTION_INFORMATION,

	/** Text report heading: the errors of a signature's qualification. */
	REPORT_SECTION_QUALIFICATION_ERRORS,

	/** Text report heading: the warnings of a signature's qualification. */
	REPORT_SECTION_QUALIFICATION_WARNINGS,

	/** Text report heading: the informational messages of a signature's qualification. */
	REPORT_SECTION_QUALIFICATION_INFORMATION,

	/** Text report heading: the signing certificate. */
	REPORT_SECTION_CERTIFICATE,

	/** Text report label: the subject of the signing certificate. */
	REPORT_LABEL_SUBJECT,

	/** Text report label: the issuer of the signing certificate. */
	REPORT_LABEL_ISSUER,

	/** Text report label: the serial number of the signing certificate. */
	REPORT_LABEL_SERIAL,

	/** Text report label: the first day the signing certificate is valid. */
	REPORT_LABEL_VALID_FROM,

	/** Text report label: the last day the signing certificate is valid. */
	REPORT_LABEL_VALID_TO,

	/** Text report label: the key usages of the signing certificate. */
	REPORT_LABEL_KEY_USAGES,

	/** Text report label: the algorithm of the signing certificate's public key. */
	REPORT_LABEL_PUBLIC_KEY,

	/** Text report heading: the certificate chain of a signature or timestamp. */
	REPORT_SECTION_CERTIFICATE_CHAIN,

	/** Text report: what makes a certificate of a chain trusted (arg: the lists and stores that hold it). */
	REPORT_TRUSTED_VIA,

	/** Text report heading: the revocation evidence of the signing certificate. */
	REPORT_SECTION_REVOCATION,

	/** Text report heading: the signature timestamps of a signature (arg: how many there are). */
	REPORT_SECTION_TIMESTAMPS,

	/** Text report heading: the document and archive timestamps. */
	REPORT_SECTION_DOCUMENT_TIMESTAMPS,

	/** Text report heading: the warnings about loading the trusted lists. */
	REPORT_SECTION_TRUSTED_LIST_WARNINGS,

	/** Text report: the type of a timestamp of the signature value. */
	REPORT_TIMESTAMP_SIGNATURE,

	/** Text report: the type of an archive timestamp. */
	REPORT_TIMESTAMP_ARCHIVE,

	/** Text report: the type of a document timestamp. */
	REPORT_TIMESTAMP_DOCUMENT,

	/** Text report: the type of a timestamp of the content, made before signing. */
	REPORT_TIMESTAMP_CONTENT,

	/** Text report value: the X.509 key usage `digitalSignature`. */
	REPORT_KEY_USAGE_DIGITAL_SIGNATURE,

	/** Text report value: the X.509 key usage `nonRepudiation`. */
	REPORT_KEY_USAGE_NON_REPUDIATION,

	/** Text report value: the X.509 key usage `keyEncipherment`. */
	REPORT_KEY_USAGE_KEY_ENCIPHERMENT,

	/** Text report value: the X.509 key usage `dataEncipherment`. */
	REPORT_KEY_USAGE_DATA_ENCIPHERMENT,

	/** Text report value: the X.509 key usage `keyAgreement`. */
	REPORT_KEY_USAGE_KEY_AGREEMENT,

	/** Text report value: the X.509 key usage `keyCertSign`. */
	REPORT_KEY_USAGE_KEY_CERT_SIGN,

	/** Text report value: the X.509 key usage `cRLSign`. */
	REPORT_KEY_USAGE_CRL_SIGN,

	/** Text report value: the X.509 key usage `encipherOnly`. */
	REPORT_KEY_USAGE_ENCIPHER_ONLY,

	/** Text report value: the X.509 key usage `decipherOnly`. */
	REPORT_KEY_USAGE_DECIPHER_ONLY,
}

package cz.pizavo.omnisign.domain.model.text

/**
 * The bundled English templates for every [MessageKey] — the default/source locale.
 *
 * This is the single source of English used by the CLI, the server, logs, and as the
 * fallback any frontend applies when it has no translation for a key. Templates use
 * positional `%1$s`, `%2$s` placeholders (matching the Compose Resources convention), so
 * every locale — including this one — is free to arrange them in whatever order reads
 * naturally.
 */
internal object EnglishMessages {

	/** A `%n$s` placeholder of a template, its number in the first group. */
	private val PLACEHOLDER = Regex("%(\\d+)\\\$s")

	/**
	 * Render [key]'s English template, substituting [args] into its `%n$s` placeholders.
	 *
	 * Every placeholder is replaced in one pass over the template, as Compose Resources does on the
	 * desktop and the web, so a placeholder that an argument itself contains, such as a profile named
	 * `a%2$s`, is shown as written rather than replaced by a later argument. A placeholder without an
	 * argument stays as it is.
	 *
	 * An argument may be a name from a certificate or a token, so each is written with [shownInReport]: a
	 * line break in it does not start a line of its own, and a terminal acts on no escape sequence in it.
	 */
	fun render(key: MessageKey, args: List<String>): String =
		PLACEHOLDER.replace(template(key)) { match ->
			args.getOrNull(match.groupValues[1].toInt() - 1)?.let(::shownInReport) ?: match.value
		}

	/**
	 * The raw English template for [key], before argument substitution.
	 */
	private fun template(key: MessageKey): String = when (key) {
		MessageKey.ARCHIVING_TARGET_LEVEL_NOT_HIGHER ->
			"Cannot extend to B-B: target level must be higher than the current level"
		MessageKey.ARCHIVING_SIGNATURES_ABOVE_TARGET ->
			"Every signature in the document is already above the level asked for, so there is nothing to extend"
		MessageKey.ARCHIVING_LONG_TERM_DATA_LOST ->
			"The document was not extended to B-T, because a signature in it that has long-term validation data " +
				"would lose it: the new timestamp calls for revocation data that an extension to B-T does not add. " +
				"Extend the document to B-LT or B-LTA instead"
		MessageKey.ARCHIVING_SIGNATURES_BROKEN ->
			"The document was not extended, because none of its signatures verifies: the document or the signatures " +
				"were changed after they were made, or their signing certificates are missing. A timestamp would " +
				"prove nothing for them. Have an unchanged copy of the document signed again"
		MessageKey.ARCHIVING_TSA_REQUIRED ->
			"A timestamp server must be configured for extension to %1\$s"
		MessageKey.ARCHIVING_PDF_ENCRYPTED ->
			"The PDF is encrypted or password-protected and cannot be extended"
		MessageKey.ARCHIVING_MALFORMED_PDF ->
			"The file is not a valid PDF or could not be parsed"
		MessageKey.ARCHIVING_REVOCATION_INFO_FAILED ->
			"Failed to obtain revocation information"
		MessageKey.ARCHIVING_REVOCATION_DATA_AWAITED ->
			"The revocation data that the signature of %1\$s needs, for its certificate or for that of a timestamp " +
				"on it, cannot be obtained at the moment, so no timestamp was requested and the document was left " +
				"as it was. Check that revocation checking is switched on, that this computer can reach the " +
				"addresses of the revocation lists and the OCSP responders named in the certificates, and that the " +
				"certificate authorities still answer there"
		MessageKey.ARCHIVING_CHAIN_UNTRUSTED ->
			"The signature of %1\$s cannot be archived, because its certificate, or that of a timestamp on it, " +
				"leads to no trusted certificate, so no timestamp was requested and the document was left as it " +
				"was. If you trust the certificate authority that issued it, add its certificate to the trusted " +
				"ones. If a trusted list names it, check that the list could be loaded"
		MessageKey.ARCHIVING_TIMESTAMP_SERVER_DOUBTED ->
			"The certificate of the timestamp server, issued to %1\$s, leads to no trusted certificate, or its " +
				"revocation data cannot be obtained at the moment. A document with a signature that has no timestamp " +
				"yet cannot be archived then, so no timestamp was requested and the document was left as it was. If " +
				"you trust the certificate authority behind the server, add its certificate to the trusted ones, or " +
				"use another timestamp server"
		MessageKey.ARCHIVING_EXTENSION_FAILED ->
			"Document extension failed"
		MessageKey.ARCHIVING_TIMESTAMP_TOO_LARGE ->
			"The archival timestamp did not fit the space reserved for it in the document, so " +
				"nothing was written and the original file is unchanged. The timestamp authority " +
				"returned a token larger than that reservation, which is fixed before the timestamp " +
				"is requested and cannot grow afterwards. Report this document so the reserved size " +
				"can be raised"
		MessageKey.ARCHIVING_FILE_NOT_FOUND ->
			"File not found: %1\$s"
		MessageKey.ARCHIVING_RENEWAL_STATUS_UNDETERMINABLE ->
			"Cannot determine whether the document needs renewal: a timestamp's signing certificate could not be resolved"
		MessageKey.ARCHIVING_RENEWAL_CHECK_FAILED ->
			"Failed to check archival renewal status"
		MessageKey.ARCHIVING_TIMESTAMP_INSPECT_FAILED ->
			"Failed to inspect document timestamp state"
		MessageKey.ARCHIVING_REMOTE_EXTENSION_FAILED ->
			"Remote extension failed"
		MessageKey.ARCHIVING_WEB_RENEWAL_UNSUPPORTED ->
			"Archival renewal checks are not supported on the web target"
		MessageKey.ARCHIVING_REMOTE_INSPECT_FAILED ->
			"Remote document inspection failed"
		MessageKey.SIGNING_DISCOVER_TOKENS_FAILED ->
			"Failed to discover tokens"
		MessageKey.SIGNING_PIN_ENTRY_CANCELLED ->
			"PIN entry cancelled for '%1\$s'"
		MessageKey.SIGNING_CREATE_TOKEN_FAILED ->
			"Failed to create signing token"
		MessageKey.SIGNING_FILE_NOT_FOUND ->
			"File not found: %1\$s"
		MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED ->
			"Failed to load certificates from token '%1\$s'"
		MessageKey.SIGNING_LIST_CERTS_FAILED ->
			"Failed to list certificates"
		MessageKey.SIGNING_TOKEN_NOT_FOUND ->
			"Token '%1\$s' not found among discovered tokens"
		MessageKey.SIGNING_TOKEN_NOT_ANSWERING ->
			"Token '%1\$s' does not answer, or another operation still uses it. Try again in a moment. If that " +
				"does not help, unplug the token and plug it back in, or restart OmniSign"
		MessageKey.SIGNING_LIBRARY_NOT_LOADABLE ->
			"Token '%1\$s' cannot be used, because the path of its PKCS#11 library has characters outside ASCII, " +
				"such as 'á', and Windows has no short name for it. Move the library and the files it needs to a " +
				"folder whose path has only the letters A to Z, digits and spaces, and register it from there"
		MessageKey.SIGNING_STORE_NOT_ANSWERING ->
			"'%1\$s' does not answer. If a system window asks for a card, a PIN, a password or your consent, " +
				"answer it and try again. If there is none, unplug the card or token and plug it back in, or " +
				"restart OmniSign"
		MessageKey.SIGNING_UNLOCK_TOKEN_FAILED ->
			"Failed to unlock token"
		MessageKey.SIGNING_PASSWORD_ENTRY_CANCELLED ->
			"Password entry cancelled"
		MessageKey.SIGNING_PIN_PROMPT ->
			"Enter PIN for %1\$s"
		MessageKey.SIGNING_PIN_PROMPT_TITLE ->
			"PKCS#11 PIN Required"
		MessageKey.SIGNING_PKCS12_PASSWORD_PROMPT ->
			"Enter password for %1\$s"
		MessageKey.SIGNING_PKCS12_PASSWORD_PROMPT_TITLE ->
			"PKCS#12 Password Required"
		MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT ->
			"Enter password for keystore %1\$s"
		MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE ->
			"Keystore Password"
		MessageKey.SIGNING_LOAD_CERTS_FROM_FILE_FAILED ->
			"Failed to load certificates from file"
		MessageKey.SIGNING_NO_CERT_FOUND ->
			"No suitable certificate found"
		MessageKey.SIGNING_NO_CERT_FOUND_FOR_ALIAS ->
			"No suitable certificate found for alias '%1\$s'"
		MessageKey.SIGNING_ALIAS_NOT_UNIQUE ->
			"Alias '%1\$s' names more than one certificate: %2\$s. Choose one of them by its own alias, shown here " +
				"with the certificate's issuer in brackets"
		MessageKey.SIGNING_KEYSTORE_CERT_REQUIRED ->
			"The PKCS#12 file holds more than one key, so the alias of the certificate to sign with is required"
		MessageKey.SIGNING_REMOTE_SIGNING_FAILED ->
			"Remote signing failed"
		MessageKey.SERVER_INVALID_CONFIGURATION ->
			"The server can't perform this operation with the selected profile's configuration"
		MessageKey.SERVER_TIMESTAMP_NOT_ALLOWED ->
			"This server does not permit timestamping"
		MessageKey.SERVER_CERTIFICATE_NOT_ALLOWED ->
			"The selected signing certificate is not permitted by the server"
		MessageKey.SERVER_FILE_TOO_LARGE ->
			"The document is larger than the server accepts"
		MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST ->
			"The document is larger than the server accepts: at most %1\$s"
		MessageKey.SERVER_OPERATION_DISABLED ->
			"The server does not permit this operation. Reload the page to see which operations it permits"
		MessageKey.SERVER_RATE_LIMIT_EXCEEDED ->
			"The server has received too many requests from your network address. Wait a minute and try again"
		MessageKey.SERVER_TOO_MANY_DOCUMENTS ->
			"The server is still working on as many documents as it takes from one user or network address at a " +
				"time. Wait until some of them are done and try again"
		MessageKey.SERVER_BUSY ->
			"The server has as many documents as it takes at a time. Wait a moment and try again"
		MessageKey.SERVER_UPLOAD_TOO_SLOW ->
			"The upload of the document stopped or was too slow. Check your connection and try again"
		MessageKey.SERVER_TIMESTAMP_FAILED ->
			"The server could not obtain a timestamp. Try again later, or ask the server's administrator to " +
				"check the timestamp server it uses"
		MessageKey.SERVER_ALGORITHM_EXPIRED ->
			"The server refuses to sign with this hash algorithm, as it has expired per ETSI TS 119 312. " +
				"Choose another hash algorithm"
		MessageKey.SERVER_KEY_EXPIRED ->
			"The server refuses to sign with this certificate, as the type and size of its key have expired per " +
				"ETSI TS 119 312. Choose another certificate"
		MessageKey.SERVER_CERTIFICATE_EXPIRED ->
			"The server did not sign the document, as the signing certificate has expired. Choose another " +
				"certificate, or ask the server's administrator to renew it or to allow expired certificates"
		MessageKey.SERVER_CERTIFICATE_NOT_YET_VALID ->
			"The server did not sign the document, as the signing certificate is not valid yet. Choose another " +
				"certificate, or ask the server's administrator to check the server's clock"
		MessageKey.SERVER_EARLIER_CERTIFICATE_EXPIRED ->
			"The server did not sign the document: it already holds a signature whose certificate expired before " +
				"any timestamp covered it, and signing at B-LT or B-LTA would have to timestamp that signature " +
				"too. Sign at B-B or B-T instead, or ask the server's administrator to allow expired certificates"
		MessageKey.SERVER_CERTIFICATE_REVOKED ->
			"The server did not sign the document: the signing certificate, or a certificate above it in its chain, " +
				"has been revoked or suspended. Choose another certificate, or ask the server's administrator to " +
				"replace it"
		MessageKey.SERVER_TOKEN_ACCESS_FAILED ->
			"The server cannot access its signing certificates or their keys. Try again later, or ask the server's " +
				"administrator to check them"
		MessageKey.SERVER_INVALID_PARAMETERS ->
			"The server cannot sign with this combination of certificate and algorithms. Choose another certificate " +
				"or hash algorithm, or ask the server's administrator to check its signing settings"
		MessageKey.SERVER_INVALID_POLICY ->
			"The server's validation policy cannot be used. Ask the server's administrator to check it"
		MessageKey.SERVER_TRUST_STORE_FAILED ->
			"The server cannot read its trusted certificates. Ask the server's administrator to check them"
		MessageKey.SIGNING_SIGNING_FAILED ->
			"Signing failed"
		MessageKey.SIGNING_LIST_CERTS_FROM_SERVER_FAILED ->
			"Failed to list certificates from server"
		MessageKey.SIGNING_UNLOCK_NOT_SUPPORTED_WEB ->
			"Token unlock is not supported on the web target"
		MessageKey.SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB ->
			"Loading PKCS#12 files is not supported on the web target"
		MessageKey.SIGNING_HASH_ENCRYPTION_INCOMPATIBLE ->
			"Hash algorithm %1\$s is not compatible with encryption algorithm %2\$s. Compatible hash algorithms: %3\$s"
		MessageKey.SIGNING_HASH_NOT_SUPPORTED_WINDOWS ->
			"Hash algorithm %1\$s is not supported by the Windows Certificate Store"
		MessageKey.SIGNING_ENCRYPTION_KEY_MISMATCH ->
			"Encryption algorithm %1\$s cannot sign with the selected key, whose algorithm is %2\$s. " +
					"Choose an encryption algorithm that suits the key, or leave it unset"
		MessageKey.SIGNING_ENCRYPTION_NOT_SUPPORTED_BY_TOKEN ->
			"A key on a PKCS#11 token or in the Windows Certificate Store cannot sign with %1\$s. " +
					"Choose another encryption algorithm, or sign with a key from a PKCS#12 file"
		MessageKey.SIGNING_CERTIFICATE_REVOKED ->
			"The certificate issued to %1\$s has been revoked or suspended, so the document was not signed: " +
					"the signature would not validate. Sign with another certificate"
		MessageKey.SIGNING_CERTIFICATE_EXPIRED ->
			"The certificate issued to %1\$s expired on %2\$s, so the document was not signed: " +
					"the signature would not validate. Sign with another certificate"
		MessageKey.SIGNING_CERTIFICATE_NOT_YET_VALID ->
			"The certificate issued to %1\$s is not valid until %2\$s, so the document was not signed. " +
					"Check the clock of the computer that signs, or sign with another certificate"
		MessageKey.SIGNING_PDF_ENCRYPTED ->
			"The PDF is encrypted or password-protected and cannot be signed"
		MessageKey.SIGNING_PDF_LOCKED ->
			"The PDF does not accept further signatures: it was certified with no changes allowed, " +
					"or an earlier signature locked it. Ask its author for a copy without this restriction"
		MessageKey.SIGNING_MALFORMED_PDF ->
			"The file is not a valid PDF or could not be parsed"
		MessageKey.SIGNING_SIGNATURE_TOO_LARGE ->
			"The signature did not fit the space reserved for it in the document, so nothing was " +
				"written and the original file is unchanged. The signing certificate chain, together " +
				"with the timestamp token at levels above B-B, exceeds that reservation, which is " +
				"fixed before signing starts and cannot grow afterwards. Report this document so the " +
				"reserved size can be raised"
		MessageKey.SIGNING_TSA_REQUIRED ->
			"A timestamp server (TSA) must be configured to sign at level %1\$s."
		MessageKey.SIGNING_LEVEL_NEEDS_TIMESTAMP ->
			"A signature at level %1\$s carries an RFC 3161 timestamp, so it cannot be made without one. " +
				"Sign at level PADES_BASELINE_B to leave the timestamp out."
		MessageKey.SIGNING_ALGORITHM_EXPIRED ->
			"Algorithm %1\$s expired on %2\$s per ETSI TS 119 312. " +
				"Signatures created with this algorithm may fail validation."
		MessageKey.SIGNING_KEY_EXPIRED ->
			"The signing key, %1\$s with %2\$s bits, expired on %3\$s per ETSI TS 119 312. " +
				"Signatures created with a key of this type and size may fail validation."
		MessageKey.SIGNING_KEY_TYPE_NOT_LISTED ->
			"The signing key signs with %1\$s, which the validation policy does not list. Validators that go by the " +
				"ETSI rules, as OmniSign's own does by default, do not accept a signature made with such a key."
		MessageKey.SIGNING_EARLIER_CERTIFICATE_EXPIRED ->
			"The document already holds a signature by %1\$s, whose certificate expired on %2\$s before any " +
				"timestamp covered it. Signing at B-LT or B-LTA would have to timestamp that signature too, which " +
				"proves nothing any more. Sign at B-B or B-T instead, or allow signing with an expired certificate"
		MessageKey.TIMESTAMP_ALGORITHM_EXPIRED ->
			"Timestamp hash algorithm %1\$s expired on %2\$s per ETSI TS 119 312. " +
				"Timestamps made with it may fail validation."
		MessageKey.TIMESTAMP_SERVER_UNREACHABLE ->
			"Timestamp server (%1\$s) could not be reached. " +
				"Check the network connection and that the server is accepting requests."
		MessageKey.TIMESTAMP_PROXY_UNREACHABLE ->
			"The proxy could not be reached, so the timestamp server (%1\$s) was not asked. " +
				"Check the network connection and the proxy settings."
		MessageKey.TIMESTAMP_PROXY_REFUSED ->
			"The proxy did not pass the request on to the timestamp server (%1\$s). " +
				"Check the proxy settings, and that the proxy allows and can reach this server."
		MessageKey.TIMESTAMP_SERVER_BUSY ->
			"Timestamp server (%1\$s) is too busy to make a timestamp now. Try again later."
		MessageKey.TIMESTAMP_SERVER_BUSY_UNTIL ->
			"Timestamp server (%1\$s) is too busy to make a timestamp now. " +
				"It asks for no further request before %2\$s."
		MessageKey.TIMESTAMP_MALFORMED_RESPONSE ->
			"Timestamp server (%1\$s) returned a malformed response. " +
				"The server may be temporarily unavailable, returning an error page, " +
				"or the URL may not be a valid RFC 3161 endpoint. " +
				"Please verify the timestamp server URL and try again."
		MessageKey.TIMESTAMP_NO_TOKEN ->
			"Timestamp server (%1\$s) failed to produce a timestamp token"
		MessageKey.TIMESTAMP_NOT_VERIFIED ->
			"Timestamp server (%1\$s) returned a timestamp that does not verify, so the document was left as it " +
				"was. The server is probably set up wrongly. Tell its operator, or use another timestamp server."
		MessageKey.TIMESTAMP_REJECTED ->
			"Timestamp server (%1\$s) rejected the request: %2\$s"
		MessageKey.TIMESTAMP_HASH_REJECTED ->
			"Timestamp server (%1\$s) rejected the request: %2\$s. The server does not accept %3\$s, the hash " +
				"algorithm set for the timestamp server; set one it supports, such as SHA256."
		MessageKey.TIMESTAMP_SHA256_REJECTED ->
			"Timestamp server (%1\$s) rejected the request: %2\$s. The server does not accept SHA256, the hash " +
				"algorithm set for the timestamp server; set another one it supports."
		MessageKey.DOCUMENT_TOO_COSTLY ->
			"The document takes too much computing time to check"
		MessageKey.VALIDATION_VALIDATION_FAILED ->
			"Validation failed"
		MessageKey.VALIDATION_REMOTE_VALIDATION_FAILED ->
			"Remote validation failed"
		MessageKey.VALIDATION_INVALID_DOCUMENT ->
			"The file could not be read: it is not a valid PDF, it is damaged, or it needs a password to open"
		MessageKey.DOCUMENT_UNPACKS_TOO_LARGE ->
			"The document would take up too much memory, so it was not processed"
		MessageKey.DOCUMENT_BREAKS_WHEN_CHANGED ->
			"The PDF is damaged, usually because its end is cut off. It opens, but it would not open any more, or " +
				"would lose pages, attachments or earlier signatures, once a signature or a timestamp is added to it. " +
				"Use an undamaged copy of the document"
		MessageKey.DOCUMENT_HAS_BYTES_BEFORE_PDF ->
			"The file does not begin with the PDF: something else comes before it, such as text that a mail or a " +
				"web server added. The document opens, but no signature or timestamp can be added to it. Use a copy " +
				"without it"
		MessageKey.VALIDATION_POLICY_FILE_NOT_SET ->
			"A custom validation policy is selected, but no policy file is set"
		MessageKey.VALIDATION_POLICY_FILE_UNREADABLE ->
			"The policy file '%1\$s' does not exist or cannot be read"
		MessageKey.VALIDATION_POLICY_FILE_INVALID ->
			"The policy file '%1\$s' could not be loaded as a validation policy"
		MessageKey.TRUSTSTORE_PARSE_FAILED ->
			"Could not parse the certificate"
		MessageKey.TRUSTSTORE_STORE_FAILED ->
			"Could not store the trusted certificate"
		MessageKey.TRUSTSTORE_OPERATION_FAILED ->
			"Trust store operation failed"
		MessageKey.TRUSTSTORE_NO_STORED_CERT_GLOBAL ->
			"No stored certificate %1\$s to reference from the global scope"
		MessageKey.TRUSTSTORE_NO_STORED_CERT_PROFILE ->
			"No stored certificate %1\$s to reference from profile '%2\$s'"
		MessageKey.TRUSTSTORE_NOT_FOUND_GLOBAL ->
			"No trusted certificate %1\$s in the global scope"
		MessageKey.TRUSTSTORE_NOT_FOUND_PROFILE ->
			"No trusted certificate %1\$s in profile '%2\$s'"
		MessageKey.TRUSTSTORE_INDEX_UNREADABLE ->
			"The trust store index %1\$s cannot be read, so the trusted certificates are left as they are " +
				"and none of them is used. If a newer version of OmniSign wrote it, update to that version; " +
				"otherwise restore the file from a backup, or move the directory that holds it elsewhere to start " +
				"over with no trusted certificates."
		MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE ->
			"Trusted certificates that cannot be read: %1\$s. Without them, a revoked certificate could go " +
				"unnoticed. Remove each of them from the trusted certificates and add it again."
		MessageKey.TRUSTSTORE_COPY_NOT_REPLACED ->
			"The stored copy of the trusted certificate, %1\$s, cannot be used and could not be replaced. Make " +
				"sure you may write to that file and its directory, or delete the file, and add the certificate again."
		MessageKey.TRUSTSTORE_BUSY ->
			"Another OmniSign process is changing the trusted certificates, so this change was not made. Try " +
				"again in a moment."
		MessageKey.CONFIG_LOAD_FAILED ->
			"Failed to load configuration"
		MessageKey.CONFIG_SAVE_FAILED ->
			"Failed to save configuration"
		MessageKey.CONFIG_UNREADABLE ->
			"The configuration file %1\$s cannot be read. " +
				"Fix the file, or move it elsewhere to start over from the defaults."
		MessageKey.CONFIG_NOT_CREATED ->
			"There is no configuration file %1\$s, and it could not be created. " +
				"Check that its folder can be reached and written to."
		MessageKey.CONFIG_UNREADABLE_NOT_OVERWRITTEN ->
			"The configuration file %1\$s cannot be read, so the change was not saved. " +
				"Fix the file, or move it elsewhere to start over from the defaults."
		MessageKey.CONFIG_BUSY ->
			"Another OmniSign process is changing the settings, so this change was not made. Try again in a moment."
		MessageKey.CONFIG_READ_ONLY ->
			"The configuration file %1\$s is read-only, so the change was not saved."
		MessageKey.CONFIG_SERIALIZE_FAILED ->
			"Failed to serialize configuration to %1\$s"
		MessageKey.CONFIG_DESERIALIZE_FAILED ->
			"Failed to deserialize configuration from %1\$s"
		MessageKey.CONFIG_DOCUMENT_APP_NOT_GLOBAL ->
			"The file holds a full configuration, not only the global settings"
		MessageKey.CONFIG_DOCUMENT_APP_NOT_PROFILE ->
			"The file holds a full configuration, not a single profile"
		MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_APP ->
			"The file holds only the global settings, not a full configuration"
		MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_PROFILE ->
			"The file holds only the global settings, not a profile"
		MessageKey.CONFIG_DOCUMENT_PROFILE_NOT_APP ->
			"The file holds a single profile, not a full configuration"
		MessageKey.CONFIG_DOCUMENT_PROFILE_NOT_GLOBAL ->
			"The file holds a single profile, not the global settings"
		MessageKey.CONFIG_DOCUMENT_NOT_CONFIGURATION ->
			"The file holds no OmniSign configuration"
		MessageKey.CONFIG_LOAD_FROM_SERVER_FAILED ->
			"Failed to load configuration from server"
		MessageKey.CONFIG_SAVE_NOT_SUPPORTED_WEB ->
			"Saving configuration is not supported on the web target"
		MessageKey.CONFIG_SERVER_READ_ONLY ->
			"Server signing configuration is read-only"
		MessageKey.CONFIG_PASSWORD_STORE_FAILED ->
			"Failed to store the password in the system credential store"
		MessageKey.CONFIG_PASSWORD_NAME_INVALID ->
			"The password cannot be stored while the username or the address it is for holds a hidden character (NUL)"
		MessageKey.CONFIG_MISSING_CERTIFICATE_BYTES ->
			"Trust store is missing the bytes for referenced certificate %1\$s"
		MessageKey.CONFIG_MISSING_DER_ENTRY ->
			"Archive references certificate %1\$s but its DER entry is missing"
		MessageKey.CONFIG_ARCHIVE_MISSING_CONFIG_ENTRY ->
			"Configuration archive is missing a config.* entry"
		MessageKey.CONFIG_ARCHIVE_UNRECOGNIZED_FORMAT ->
			"Configuration archive has an unrecognized config format: %1\$s"
		MessageKey.CONFIG_ARCHIVE_CORRUPT_MANIFEST ->
			"Configuration archive has a corrupt trust manifest"
		MessageKey.CONFIG_ARCHIVE_MISSING_MANIFEST ->
			"Configuration archive is missing its trust manifest (trust-manifest.json); " +
				"it is damaged or was not written by OmniSign"
		MessageKey.CONFIG_ARCHIVE_NEWER_VERSION ->
			"Configuration archive was made by a newer version of OmniSign (trust manifest format %1\$s); " +
				"update OmniSign to import it"
		MessageKey.CONFIG_ARCHIVE_UNREADABLE ->
			"Could not read the configuration archive"
		MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_HASH ->
			"Cannot disable the default hash algorithm %1\$s; change the default first"
		MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_ENCRYPTION ->
			"Cannot disable the default encryption algorithm %1\$s; change the default first"
		MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH ->
			"Profile '%1\$s' disables its own hash algorithm override %2\$s; " +
				"remove the override or remove it from the disabled set"
		MessageKey.CONFIG_PROFILE_DISABLES_OWN_ENCRYPTION ->
			"Profile '%1\$s' disables its own encryption algorithm override %2\$s; " +
				"remove the override or remove it from the disabled set"
		MessageKey.CONFIG_CANNOT_DISABLE_TIMESTAMP_HASH ->
			"Cannot disable the hash algorithm %1\$s while the timestamp server is set to it; " +
				"choose another timestamp hash algorithm first"
		MessageKey.CONFIG_PROFILE_DISABLES_OWN_TIMESTAMP_HASH ->
			"Profile '%1\$s' disables %2\$s, the hash algorithm its timestamp server is set to; " +
				"choose another timestamp hash algorithm or remove it from the disabled set"
		MessageKey.CONFIG_ALGORITHM_DATE_INVALID ->
			"The algorithm constraint %1\$s holds '%2\$s', which is not a date in the form " +
				"YYYY-MM-DD, such as 2027-12-31"
		MessageKey.CONFIG_PROFILE_ALGORITHM_DATE_INVALID ->
			"The algorithm constraint %2\$s of profile '%1\$s' holds '%3\$s', which is not a date " +
				"in the form YYYY-MM-DD, such as 2027-12-31"
		MessageKey.CONFIG_TRUSTED_CERTIFICATE_UNREADABLE ->
			"A trusted certificate in the global settings cannot be read"
		MessageKey.CONFIG_PROFILE_TRUSTED_CERTIFICATE_UNREADABLE ->
			"A trusted certificate in profile '%1\$s' cannot be read"
		MessageKey.CONFIG_HASH_DISABLED ->
			"Hash algorithm %1\$s is disabled in the configuration"
		MessageKey.CONFIG_ENCRYPTION_DISABLED ->
			"Encryption algorithm %1\$s is disabled in the configuration"
		MessageKey.CONFIG_TIMESTAMP_HASH_DISABLED ->
			"Timestamp hash algorithm %1\$s is disabled in the configuration"
		MessageKey.CONFIG_HASH_SELECTED_BUT_DISABLED ->
			"Hash algorithm %1\$s is selected in %2\$s but disabled in %3\$s"
		MessageKey.CONFIG_ENCRYPTION_SELECTED_BUT_DISABLED ->
			"Encryption algorithm %1\$s is selected in %2\$s but disabled in %3\$s"
		MessageKey.CONFIG_PROFILE_NOT_FOUND ->
			"Profile '%1\$s' does not exist"
		MessageKey.CONFIG_PROFILE_EXISTS ->
			"Profile '%1\$s' already exists; choose another name or edit that profile"
		MessageKey.CONFIG_PROFILE_NAME_RESERVED ->
			"A profile cannot be named '%1\$s', which stands for no profile; choose another name"
		MessageKey.CONFIG_NO_PROFILE_NAMED ->
			"No profile named '%1\$s' found"
		MessageKey.CONFIG_TRUSTED_LIST_NOT_FOUND ->
			"No trusted list named '%1\$s' found"
		MessageKey.CONFIG_TRUSTED_LIST_NOT_FOUND_IN_PROFILE ->
			"No trusted list named '%1\$s' found in profile '%2\$s'"
		MessageKey.CONFIG_TSP_NOT_FOUND ->
			"No TSP named '%1\$s' in draft '%2\$s'"
		MessageKey.CONFIG_SERVICE_NOT_FOUND ->
			"No service named '%1\$s' in TSP '%2\$s'"
		MessageKey.CONFIG_DRAFT_NOT_FOUND ->
			"No TL draft named '%1\$s' found"
		MessageKey.CONFIG_TRUSTED_LIST_COMPILE_FAILED ->
			"Failed to compile trusted list '%1\$s': %2\$s"
		MessageKey.CONFIG_TRUSTED_LIST_WRITE_FAILED ->
			"Failed to write trusted list '%1\$s' to %2\$s: %3\$s"
		MessageKey.CONFIG_RENEWAL_JOB_NOT_FOUND ->
			"Renewal job '%1\$s' does not exist"
		MessageKey.CONFIG_RENEWAL_JOB_NAME_BLANK ->
			"A renewal job needs a name"
		MessageKey.CONFIG_RENEWAL_JOB_BUFFER_DAYS_INVALID ->
			"Renewal job '%1\$s' needs at least 1 buffer day, not %2\$s"
		MessageKey.CONFIG_RENEWAL_JOB_BACKUPS_INVALID ->
			"Renewal job '%1\$s' needs 0 or more backups, not %2\$s"
		MessageKey.CONFIG_PKCS11_LIBRARY_NOT_FOUND ->
			"No PKCS#11 library named '%1\$s' is registered"
		MessageKey.CONFIG_NO_SERIALIZER_FOR_FORMAT ->
			"No serializer registered for format %1\$s"
		MessageKey.CERT_ROLE_SIGNING_CERTIFICATE ->
			"Signing certificate"
		MessageKey.CERT_ROLE_TIMESTAMP_CERTIFICATE ->
			"Timestamp certificate"
		MessageKey.CERT_ROLE_ROOT_CA ->
			"Root CA"
		MessageKey.CERT_ROLE_CERTIFICATE_AUTHORITY ->
			"Certificate Authority"
		MessageKey.CERT_ROLE_INTERMEDIATE_CA ->
			"Intermediate CA"
		MessageKey.TRUST_SOURCE_GLOBAL_STORE ->
			"Global trust store"
		MessageKey.TRUST_SOURCE_PROFILE ->
			"Profile: %1\$s"
		MessageKey.TRUST_SOURCE_TRUSTED_LIST ->
			"Trusted list"
		MessageKey.REVOCATION_LABEL_STATUS ->
			"Status"
		MessageKey.REVOCATION_LABEL_METHOD ->
			"Method"
		MessageKey.REVOCATION_LABEL_SOURCE ->
			"Source"
		MessageKey.REVOCATION_LABEL_RESPONDER ->
			"Responder"
		MessageKey.REVOCATION_LABEL_RESPONSE_PRODUCED ->
			"Response produced"
		MessageKey.REVOCATION_LABEL_STATUS_AS_OF ->
			"Status as of"
		MessageKey.REVOCATION_LABEL_FRESH_UNTIL ->
			"Fresh until"
		MessageKey.REVOCATION_LABEL_CRL_ISSUED ->
			"CRL issued"
		MessageKey.REVOCATION_LABEL_NEXT_CRL_BY ->
			"Next CRL by"
		MessageKey.REVOCATION_LABEL_PRODUCED_AT ->
			"Produced at"
		MessageKey.REVOCATION_LABEL_THIS_UPDATE ->
			"This update"
		MessageKey.REVOCATION_LABEL_NEXT_UPDATE ->
			"Next update"
		MessageKey.REVOCATION_LABEL_REVOKED_ON ->
			"Revoked on"
		MessageKey.REVOCATION_LABEL_REASON ->
			"Reason"
		MessageKey.REVOCATION_LABEL_ACCEPTED ->
			"Accepted by validation"
		MessageKey.REVOCATION_NOT_ACCEPTED ->
			"No"
		MessageKey.REVOCATION_SOURCE_EMBEDDED_SEALED ->
			"Embedded in document, sealed by document timestamp"
		MessageKey.REVOCATION_SOURCE_EMBEDDED ->
			"Embedded in document (not timestamp-protected)"
		MessageKey.REVOCATION_SOURCE_ONLINE ->
			"Retrieved online during validation"
		MessageKey.REVOCATION_STATUS_GOOD ->
			"GOOD"
		MessageKey.REVOCATION_STATUS_REVOKED ->
			"REVOKED"
		MessageKey.REVOCATION_STATUS_UNKNOWN ->
			"UNKNOWN"
		MessageKey.REVOCATION_CONCLUSION_REVOKED ->
			"The signing certificate was revoked as of %1\$s."
		MessageKey.REVOCATION_CONCLUSION_REVOKED_LATER ->
			"The signing certificate was not revoked as of %1\$s; it was revoked later, on %2\$s."
		MessageKey.REVOCATION_CONCLUSION_NOT_REVOKED ->
			"The signing certificate was not revoked as of %1\$s."
		MessageKey.REVOCATION_CONCLUSION_UNDETERMINED ->
			"The signing certificate had an undetermined revocation status as of %1\$s."
		MessageKey.REVOCATION_CONCLUSION_REVOKED_TIME_UNKNOWN ->
			"The signing certificate was revoked, and the time of the signature is unknown."
		MessageKey.REVOCATION_CONCLUSION_UNDETERMINED_TIME_UNKNOWN ->
			"The signing certificate had an undetermined revocation status, " +
				"because the time of the signature is unknown."
		MessageKey.TRUST_TIER_QUALIFIED ->
			"Qualified"
		MessageKey.TRUST_TIER_RECOGNIZED ->
			"Recognized"
		MessageKey.TRUST_TIER_NOT_QUALIFIED ->
			"Not qualified"
		MessageKey.SIGNATURE_QSCD_RESIDENCE ->
			"The private key resides in a QSCD at (best) signing time."
		MessageKey.WARNING_REVOCATION_NOT_FOUND ->
			"Revocation data (CRL/OCSP) could not be retrieved for %1\$s. " +
				"Long-term signature validity may be affected."
		MessageKey.WARNING_REVOCATION_DOWNLOADS_LIMITED ->
			"This document needs more revocation data (CRL/OCSP) than is fetched for one document, so some " +
				"of it was left out. Certificates without it could not be checked for revocation."
		MessageKey.WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY ->
			"Revocation data for %1\$s was issued after the certificate expired and cannot be used: " +
				"the issuer no longer vouches for that period. Long-term validation material has to " +
				"be added while the certificate is still valid."
		MessageKey.WARNING_REVOCATION_ACCESS_POINT_MISSING ->
			"Revocation status cannot be checked for %1\$s: no CRL distribution point or OCSP address " +
				"is given, so timestamps and revocation data signed with such a certificate are disregarded " +
				"while long-term validation data is gathered. Retrying will not change that; a timestamp " +
				"server whose certificate names an address avoids it."
		MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN ->
			"Revocation checks were skipped for %1\$s whose chain ends at no trusted certificate. Trust the " +
				"certificate authority, directly or through a trusted list, to have them made."
		MessageKey.WARNING_ISSUER_NOT_FOUND ->
			"The certificate chain of \"%1\$s\" is incomplete: the certificate of its issuer was not found."
		MessageKey.WARNING_REVOCATION_STATUS_UNKNOWN ->
			"Revocation status could not be confirmed for %1\$s. " +
				"The certificate chain may not be fully trusted by all validators."
		MessageKey.WARNING_REVOCATION_POE_MISSING ->
			"Revocation data required for proof-of-existence is missing for %1\$s."
		MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME ->
			"Revocation data for %1\$s predates the signature timestamp, so it does not " +
				"cover the timestamp's proof-of-existence. The issuer guarantees newer " +
				"revocation data by %2\$s; augmenting the signature after that time closes the gap."
		MessageKey.WARNING_REVOCATION_POE_STALE_GENERIC ->
			"Revocation data for %1\$s predates the signature timestamp, so it does not " +
				"cover the timestamp's proof-of-existence. Augmenting the signature once newer " +
				"revocation data is published closes the gap."
		MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME ->
			"Revocation data for %1\$s in the signing chain predates the signature timestamp, " +
				"so it does not cover the moment of signing. The issuer guarantees newer " +
				"revocation data by %2\$s; augmenting the signature after that time closes the gap."
		MessageKey.WARNING_FRESH_REVOCATION_MISSING_GENERIC ->
			"Revocation data for %1\$s in the signing chain predates the signature timestamp, " +
				"so it does not cover the moment of signing. Augmenting the signature once newer " +
				"revocation data is published closes the gap."
		MessageKey.WARNING_CERTIFICATE_REVOKED ->
			"Revocation data for %1\$s in the chain of a signature in this document reports a revocation " +
				"or suspension that predates the signature's proof-of-existence, or an unknown status, so " +
				"that signature cannot be trusted."
		MessageKey.WARNING_SIGNATURE_BROKEN ->
			"The document already holds a signature that does not verify, by %1\$s: the document or the signature " +
				"was changed after it was made. Validation calls the document invalid because of it, and nothing " +
				"added to the document changes that."
		MessageKey.WARNING_SIGNATURE_UNVERIFIABLE ->
			"The document already holds a signature that nobody can verify, because its signing certificate is " +
				"missing. Validation does not accept such a signature."
		MessageKey.WARNING_TIMESTAMP_BROKEN ->
			"Verification failed for %1\$s in this document: a timestamp signature does not verify, the " +
				"certificate of the server that made it is missing, or the data a timestamp covers was changed " +
				"or is missing. Such a timestamp proves nothing."
		MessageKey.WARNING_TIMESTAMP_UNTRUSTED ->
			"Proof-of-existence could not be established for %1\$s because the issuing TSA " +
				"is not in the trusted list."
		MessageKey.WARNING_TIMESTAMP_PASSED_OVER ->
			"The document holds a timestamp by %1\$s, whose certificate leads to no trusted certificate. Such a " +
				"timestamp proves nothing, so it was passed over, and nothing was added for it. Validation, here " +
				"and in other programs, still counts it, and may therefore name a lower level for the signatures " +
				"it covers. If you trust the certificate authority behind that server, add its certificate to the " +
				"trusted ones."
		MessageKey.WARNING_TIMESTAMP_SERVER_UNTRUSTED ->
			"The timestamp added to the document is by %1\$s, whose certificate leads to no trusted certificate. " +
				"It protects the signatures only once the certificate authority behind that server is trusted, " +
				"which may be at any later time. If you trust that authority, add its certificate to the trusted " +
				"ones, or use another timestamp server."
		MessageKey.WARNING_CERTIFICATE_PARSE_ERROR ->
			"Some certificates in the chain contain malformed extensions that could not be " +
				"fully parsed. This is typically caused by non-standard third-party certificates " +
				"(e.g. TSA) and does not affect the signature itself."
		MessageKey.WARNING_TSP_FAILURE ->
			"The timestamp server reported a problem (PKIFailureInfo). If the operation " +
				"succeeded, the timestamp may have been obtained on a retry."
		MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING ->
			"The signature reached level %1\$s, not the %2\$s asked for, because the revocation data (CRL/OCSP) " +
				"that level needs is missing from the document. Check that revocation checking is on and that the " +
				"addresses the certificates name for that data can be reached, or settle for %1\$s."
		MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED ->
			"The signature reached level %2\$s, not the %3\$s asked for, because no revocation data was embedded " +
				"for %1\$s whose chain ends at no trusted certificate. Trust the certificate authority that issued " +
				"the certificate of the signer or of the timestamp server, or settle for %2\$s."
		MessageKey.WARNING_LEVEL_ISSUER_MISSING ->
			"The signature reached level %2\$s, not the %3\$s asked for, because a certificate chain is incomplete: " +
				"the certificate of the issuer was not found for %1\$s. Trust the certificate of that issuer, or " +
				"sign with a PKCS#12 file or a token that holds the whole chain, or settle for %2\$s."
		MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING ->
			"The signature reached level %1\$s, not the %2\$s asked for, because the document lacks a timestamp " +
				"that level needs. Try again, or settle for %1\$s."
		MessageKey.WARNING_LEVEL_UNCONFIRMED ->
			"The level the signature reached could not be read back from the document, so it may be below the " +
				"%1\$s asked for."
		MessageKey.WARNING_TIMESTAMP_FIELD_LOCKED ->
			"A signature in this document locks its form fields, and the timestamp comes with a field of its own. " +
				"The PDF standard does not count that as a change, but a program that checks the document, OmniSign " +
				"included, may report a change that the signature does not allow."
		MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE ->
			"Could not refresh %1\$s (%2\$s). Qualification assessment for certificates from these " +
				"sources may be incomplete."
		MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE ->
			"Could not load trusted list %1\$s: its signing certificate %2\$s cannot be read. Trust " +
				"and qualification assessment for certificates from this list may be incomplete."
		MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED ->
			"Could not use %1\$s (%2\$s): the signature could not be verified, so none of the " +
				"certificates listed there is trusted."
		MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE ->
			"Could not use %1\$s (%2\$s): the content could not be read as a trusted list, so none of the " +
				"certificates listed there is trusted."
		MessageKey.VALIDATION_SIGNATURE_POLICY_UNTRUSTED ->
			"Signature distrusted by policy: its trust anchor is trusted for timestamping only, " +
				"not for signing"
		MessageKey.VALIDATION_TIMESTAMP_POLICY_UNTRUSTED ->
			"Timestamp distrusted by policy: its trust anchor is trusted as a certificate authority " +
				"only, not for timestamping"
		MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF ->
			"A timestamp distrusted by policy is no proof of when this signature was made, so the " +
				"signature was judged without it"
		MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY ->
			"Distrusted by policy: this rests on a trusted certificate that is not a certificate authority " +
				"and so vouches only for what is signed with it, not for the certificates it issued"
		MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED ->
			"An OCSP response was disregarded, because its signer is not known to be authorised to answer " +
				"for the certificate it reports on"
		MessageKey.VALIDATION_HASH_DISABLED ->
			"Hash algorithm %1\$s is disabled in your configuration"
		MessageKey.VALIDATION_ENCRYPTION_DISABLED ->
			"Encryption algorithm %1\$s is disabled in your configuration"
		MessageKey.VALIDATION_EU_LOTL_UNAVAILABLE ->
			"The EU list of trusted lists (LOTL) could not be downloaded, so a signature or timestamp " +
				"could not be checked against EU trust. Reconnect and refresh the trusted lists, then re-validate."
		MessageKey.VALIDATION_TRUST_STORE_UNREADABLE ->
			"The trust store could not be read, so this report was made without the trusted certificates it " +
				"holds. A signature or timestamp that relies on one of them counts as not trusted here."
		MessageKey.VALIDATION_TRUSTED_CERTIFICATE_UNREADABLE ->
			"The trusted certificate %1\$s could not be read, so this report was made without it. A signature " +
				"or timestamp that relies on it counts as not trusted here."
		MessageKey.VALIDATION_STATE_NOT_COMPARED ->
			"OmniSign could not compare the document with what was signed or timestamped, so it cannot tell " +
				"whether the document was changed afterwards."
		MessageKey.VALIDATION_ATTACHMENTS_CHANGED ->
			"The attachments of the document are not the same as when this signature or timestamp was made. " +
				"They may have been added, exchanged or removed."
		MessageKey.VALIDATION_SCRIPTS_CHANGED ->
			"The scripts or other actions in the document are not the same as when this signature or timestamp was " +
				"made. They can change what a program shows."
		MessageKey.REPORT_TITLE ->
			"OmniSign — Validation Report"
		MessageKey.REPORT_LABEL_DOCUMENT ->
			"Document"
		MessageKey.REPORT_LABEL_VALIDATION_TIME ->
			"Validation time"
		MessageKey.REPORT_LABEL_OVERALL_RESULT ->
			"Overall result"
		MessageKey.REPORT_LABEL_TRUST_TIER ->
			"Trust tier"
		MessageKey.REPORT_RESULT_VALID ->
			"VALID"
		MessageKey.REPORT_RESULT_INVALID ->
			"INVALID"
		MessageKey.REPORT_RESULT_INDETERMINATE ->
			"INDETERMINATE"
		MessageKey.REPORT_RESULT_NO_SIGNATURES ->
			"NO_SIGNATURES"
		MessageKey.REPORT_NO_SIGNATURES_FOUND ->
			"No signatures found in the document."
		MessageKey.REPORT_SECTION_SIGNATURE ->
			"Signature %1\$s of %2\$s"
		MessageKey.REPORT_LABEL_INDICATION ->
			"Indication"
		MessageKey.REPORT_INDICATION_TOTAL_PASSED ->
			"TOTAL_PASSED"
		MessageKey.REPORT_INDICATION_TOTAL_FAILED ->
			"TOTAL_FAILED"
		MessageKey.REPORT_INDICATION_INDETERMINATE ->
			"INDETERMINATE"
		MessageKey.REPORT_LABEL_SUB_INDICATION ->
			"Sub-indication"
		MessageKey.REPORT_LABEL_SIGNED_BY ->
			"Signed by"
		MessageKey.REPORT_LABEL_LEVEL ->
			"Level"
		MessageKey.REPORT_LABEL_TIME ->
			"Time"
		MessageKey.REPORT_LABEL_QUALIFICATION ->
			"Qualification"
		MessageKey.REPORT_LABEL_HASH_ALGORITHM ->
			"Hash algorithm"
		MessageKey.REPORT_LABEL_ENCRYPTION ->
			"Encryption"
		MessageKey.REPORT_LABEL_PRODUCTION_TIME ->
			"Production time"
		MessageKey.REPORT_YES ->
			"Yes"
		MessageKey.REPORT_DATE_UNKNOWN ->
			"Unknown"
		MessageKey.REPORT_SECTION_ERRORS ->
			"Errors"
		MessageKey.REPORT_SECTION_WARNINGS ->
			"Warnings"
		MessageKey.REPORT_SECTION_INFORMATION ->
			"Information"
		MessageKey.REPORT_SECTION_QUALIFICATION_ERRORS ->
			"Qualification Errors"
		MessageKey.REPORT_SECTION_QUALIFICATION_WARNINGS ->
			"Qualification Warnings"
		MessageKey.REPORT_SECTION_QUALIFICATION_INFORMATION ->
			"Qualification Information"
		MessageKey.REPORT_SECTION_CERTIFICATE ->
			"Certificate"
		MessageKey.REPORT_LABEL_SUBJECT ->
			"Subject"
		MessageKey.REPORT_LABEL_ISSUER ->
			"Issuer"
		MessageKey.REPORT_LABEL_SERIAL ->
			"Serial"
		MessageKey.REPORT_LABEL_VALID_FROM ->
			"Valid from"
		MessageKey.REPORT_LABEL_VALID_TO ->
			"Valid to"
		MessageKey.REPORT_LABEL_KEY_USAGES ->
			"Key usages"
		MessageKey.REPORT_LABEL_PUBLIC_KEY ->
			"Public key"
		MessageKey.REPORT_SECTION_CERTIFICATE_CHAIN ->
			"Certificate chain"
		MessageKey.REPORT_TRUSTED_VIA ->
			"trusted via %1\$s"
		MessageKey.REPORT_SECTION_REVOCATION ->
			"Revocation"
		MessageKey.REPORT_SECTION_TIMESTAMPS ->
			"Timestamps (%1\$s)"
		MessageKey.REPORT_SECTION_DOCUMENT_TIMESTAMPS ->
			"Document Timestamps"
		MessageKey.REPORT_SECTION_TRUSTED_LIST_WARNINGS ->
			"Trusted List Warnings"
		MessageKey.REPORT_TIMESTAMP_SIGNATURE ->
			"Signature timestamp"
		MessageKey.REPORT_TIMESTAMP_ARCHIVE ->
			"Archive timestamp"
		MessageKey.REPORT_TIMESTAMP_DOCUMENT ->
			"Document timestamp"
		MessageKey.REPORT_TIMESTAMP_CONTENT ->
			"Content timestamp"
		MessageKey.REPORT_KEY_USAGE_DIGITAL_SIGNATURE ->
			"DIGITAL_SIGNATURE"
		MessageKey.REPORT_KEY_USAGE_NON_REPUDIATION ->
			"NON_REPUDIATION"
		MessageKey.REPORT_KEY_USAGE_KEY_ENCIPHERMENT ->
			"KEY_ENCIPHERMENT"
		MessageKey.REPORT_KEY_USAGE_DATA_ENCIPHERMENT ->
			"DATA_ENCIPHERMENT"
		MessageKey.REPORT_KEY_USAGE_KEY_AGREEMENT ->
			"KEY_AGREEMENT"
		MessageKey.REPORT_KEY_USAGE_KEY_CERT_SIGN ->
			"KEY_CERT_SIGN"
		MessageKey.REPORT_KEY_USAGE_CRL_SIGN ->
			"CRL_SIGN"
		MessageKey.REPORT_KEY_USAGE_ENCIPHER_ONLY ->
			"ENCIPHER_ONLY"
		MessageKey.REPORT_KEY_USAGE_DECIPHER_ONLY ->
			"DECIPHER_ONLY"
	}
}

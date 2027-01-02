package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.Composable
import cz.pizavo.omnisign.domain.model.config.ConfigLayer
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Compose Resource for each translated [MessageKey]; absent keys fall back to bundled English. */
internal val MESSAGE_RES: Map<MessageKey, StringResource> = mapOf(
	MessageKey.ARCHIVING_TARGET_LEVEL_NOT_HIGHER to Res.string.err_archiving_target_level_not_higher,
	MessageKey.ARCHIVING_SIGNATURES_ABOVE_TARGET to Res.string.err_archiving_signatures_above_target,
	MessageKey.ARCHIVING_LONG_TERM_DATA_LOST to Res.string.err_archiving_long_term_data_lost,
	MessageKey.ARCHIVING_SIGNATURES_BROKEN to Res.string.err_archiving_signatures_broken,
	MessageKey.ARCHIVING_TSA_REQUIRED to Res.string.err_archiving_tsa_required,
	MessageKey.ARCHIVING_PDF_ENCRYPTED to Res.string.err_archiving_pdf_encrypted,
	MessageKey.ARCHIVING_MALFORMED_PDF to Res.string.err_archiving_malformed_pdf,
	MessageKey.ARCHIVING_REVOCATION_INFO_FAILED to Res.string.err_archiving_revocation_info_failed,
	MessageKey.ARCHIVING_REVOCATION_DATA_AWAITED to Res.string.err_archiving_revocation_data_awaited,
	MessageKey.ARCHIVING_CHAIN_UNTRUSTED to Res.string.err_archiving_chain_untrusted,
	MessageKey.ARCHIVING_TIMESTAMP_SERVER_DOUBTED to Res.string.err_archiving_timestamp_server_doubted,
	MessageKey.ARCHIVING_EXTENSION_FAILED to Res.string.err_archiving_extension_failed,
	MessageKey.ARCHIVING_TIMESTAMP_TOO_LARGE to Res.string.err_archiving_timestamp_too_large,
	MessageKey.ARCHIVING_FILE_NOT_FOUND to Res.string.err_archiving_file_not_found,
	MessageKey.ARCHIVING_RENEWAL_STATUS_UNDETERMINABLE to Res.string.err_archiving_renewal_status_undeterminable,
	MessageKey.ARCHIVING_RENEWAL_CHECK_FAILED to Res.string.err_archiving_renewal_check_failed,
	MessageKey.ARCHIVING_TIMESTAMP_INSPECT_FAILED to Res.string.err_archiving_timestamp_inspect_failed,
	MessageKey.ARCHIVING_REMOTE_EXTENSION_FAILED to Res.string.err_archiving_remote_extension_failed,
	MessageKey.ARCHIVING_WEB_RENEWAL_UNSUPPORTED to Res.string.err_archiving_web_renewal_unsupported,
	MessageKey.ARCHIVING_REMOTE_INSPECT_FAILED to Res.string.err_archiving_remote_inspect_failed,
	MessageKey.SIGNING_DISCOVER_TOKENS_FAILED to Res.string.err_signing_discover_tokens_failed,
	MessageKey.SIGNING_PIN_ENTRY_CANCELLED to Res.string.err_signing_pin_entry_cancelled,
	MessageKey.SIGNING_CREATE_TOKEN_FAILED to Res.string.err_signing_create_token_failed,
	MessageKey.SIGNING_FILE_NOT_FOUND to Res.string.err_signing_file_not_found,
	MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED to Res.string.err_signing_load_certs_from_token_failed,
	MessageKey.SIGNING_LIST_CERTS_FAILED to Res.string.err_signing_list_certs_failed,
	MessageKey.SIGNING_TOKEN_NOT_FOUND to Res.string.err_signing_token_not_found,
	MessageKey.SIGNING_TOKEN_NOT_ANSWERING to Res.string.err_signing_token_not_answering,
	MessageKey.SIGNING_LIBRARY_NOT_LOADABLE to Res.string.err_signing_library_not_loadable,
	MessageKey.SIGNING_STORE_NOT_ANSWERING to Res.string.err_signing_store_not_answering,
	MessageKey.SIGNING_UNLOCK_TOKEN_FAILED to Res.string.err_signing_unlock_token_failed,
	MessageKey.SIGNING_PASSWORD_ENTRY_CANCELLED to Res.string.err_signing_password_entry_cancelled,
	MessageKey.SIGNING_PIN_PROMPT to Res.string.signing_pin_prompt,
	MessageKey.SIGNING_PIN_PROMPT_TITLE to Res.string.signing_pin_prompt_title,
	MessageKey.SIGNING_PKCS12_PASSWORD_PROMPT to Res.string.signing_pkcs12_password_prompt,
	MessageKey.SIGNING_PKCS12_PASSWORD_PROMPT_TITLE to Res.string.signing_pkcs12_password_prompt_title,
	MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT to Res.string.signing_keystore_password_prompt,
	MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE to Res.string.signing_keystore_password_prompt_title,
	MessageKey.SIGNING_LOAD_CERTS_FROM_FILE_FAILED to Res.string.err_signing_load_certs_from_file_failed,
	MessageKey.SIGNING_NO_CERT_FOUND to Res.string.err_signing_no_cert_found,
	MessageKey.SIGNING_NO_CERT_FOUND_FOR_ALIAS to Res.string.err_signing_no_cert_found_for_alias,
	MessageKey.SIGNING_ALIAS_NOT_UNIQUE to Res.string.err_signing_alias_not_unique,
	MessageKey.SIGNING_KEYSTORE_CERT_REQUIRED to Res.string.err_signing_keystore_cert_required,
	MessageKey.SIGNING_REMOTE_SIGNING_FAILED to Res.string.err_signing_remote_signing_failed,
	MessageKey.SERVER_INVALID_CONFIGURATION to Res.string.err_server_invalid_configuration,
	MessageKey.SERVER_TIMESTAMP_NOT_ALLOWED to Res.string.err_server_timestamp_not_allowed,
	MessageKey.SERVER_CERTIFICATE_NOT_ALLOWED to Res.string.err_server_certificate_not_allowed,
	MessageKey.SERVER_FILE_TOO_LARGE to Res.string.err_server_file_too_large,
	MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST to Res.string.err_server_file_too_large_at_most,
	MessageKey.SERVER_OPERATION_DISABLED to Res.string.err_server_operation_disabled,
	MessageKey.SERVER_RATE_LIMIT_EXCEEDED to Res.string.err_server_rate_limit_exceeded,
	MessageKey.SERVER_TOO_MANY_DOCUMENTS to Res.string.err_server_too_many_documents,
	MessageKey.SERVER_BUSY to Res.string.err_server_busy,
	MessageKey.SERVER_UPLOAD_TOO_SLOW to Res.string.err_server_upload_too_slow,
	MessageKey.SERVER_TIMESTAMP_FAILED to Res.string.err_server_timestamp_failed,
	MessageKey.SERVER_ALGORITHM_EXPIRED to Res.string.err_server_algorithm_expired,
	MessageKey.SERVER_KEY_EXPIRED to Res.string.err_server_key_expired,
	MessageKey.SERVER_CERTIFICATE_EXPIRED to Res.string.err_server_certificate_expired,
	MessageKey.SERVER_CERTIFICATE_NOT_YET_VALID to Res.string.err_server_certificate_not_yet_valid,
	MessageKey.SERVER_EARLIER_CERTIFICATE_EXPIRED to Res.string.err_server_earlier_certificate_expired,
	MessageKey.SERVER_CERTIFICATE_REVOKED to Res.string.err_server_certificate_revoked,
	MessageKey.SERVER_TOKEN_ACCESS_FAILED to Res.string.err_server_token_access_failed,
	MessageKey.SERVER_INVALID_PARAMETERS to Res.string.err_server_invalid_parameters,
	MessageKey.SERVER_INVALID_POLICY to Res.string.err_server_invalid_policy,
	MessageKey.SERVER_TRUST_STORE_FAILED to Res.string.err_server_trust_store_failed,
	MessageKey.SIGNING_SIGNING_FAILED to Res.string.err_signing_signing_failed,
	MessageKey.SIGNING_LIST_CERTS_FROM_SERVER_FAILED to Res.string.err_signing_list_certs_from_server_failed,
	MessageKey.SIGNING_UNLOCK_NOT_SUPPORTED_WEB to Res.string.err_signing_unlock_not_supported_web,
	MessageKey.SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB to Res.string.err_signing_load_file_not_supported_web,
	MessageKey.SIGNING_HASH_ENCRYPTION_INCOMPATIBLE to Res.string.err_signing_hash_encryption_incompatible,
	MessageKey.SIGNING_HASH_NOT_SUPPORTED_WINDOWS to Res.string.err_signing_hash_not_supported_windows,
	MessageKey.SIGNING_ENCRYPTION_KEY_MISMATCH to Res.string.err_signing_encryption_key_mismatch,
	MessageKey.SIGNING_ENCRYPTION_NOT_SUPPORTED_BY_TOKEN to Res.string.err_signing_encryption_not_supported_by_token,
	MessageKey.SIGNING_CERTIFICATE_REVOKED to Res.string.err_signing_certificate_revoked,
	MessageKey.SIGNING_CERTIFICATE_EXPIRED to Res.string.err_signing_certificate_expired,
	MessageKey.SIGNING_CERTIFICATE_NOT_YET_VALID to Res.string.err_signing_certificate_not_yet_valid,
	MessageKey.SIGNING_PDF_ENCRYPTED to Res.string.err_signing_pdf_encrypted,
	MessageKey.SIGNING_PDF_LOCKED to Res.string.err_signing_pdf_locked,
	MessageKey.SIGNING_MALFORMED_PDF to Res.string.err_signing_malformed_pdf,
	MessageKey.SIGNING_SIGNATURE_TOO_LARGE to Res.string.err_signing_signature_too_large,
	MessageKey.SIGNING_TSA_REQUIRED to Res.string.err_signing_tsa_required,
	MessageKey.SIGNING_LEVEL_NEEDS_TIMESTAMP to Res.string.err_signing_level_needs_timestamp,
	MessageKey.SIGNING_ALGORITHM_EXPIRED to Res.string.err_signing_algorithm_expired,
	MessageKey.SIGNING_KEY_EXPIRED to Res.string.err_signing_key_expired,
	MessageKey.SIGNING_KEY_TYPE_NOT_LISTED to Res.string.err_signing_key_type_not_listed,
	MessageKey.SIGNING_EARLIER_CERTIFICATE_EXPIRED to Res.string.err_signing_earlier_certificate_expired,
	MessageKey.TIMESTAMP_ALGORITHM_EXPIRED to Res.string.err_timestamp_algorithm_expired,
	MessageKey.TIMESTAMP_SERVER_UNREACHABLE to Res.string.err_timestamp_server_unreachable,
	MessageKey.TIMESTAMP_PROXY_UNREACHABLE to Res.string.err_timestamp_proxy_unreachable,
	MessageKey.TIMESTAMP_PROXY_REFUSED to Res.string.err_timestamp_proxy_refused,
	MessageKey.TIMESTAMP_SERVER_BUSY to Res.string.err_timestamp_server_busy,
	MessageKey.TIMESTAMP_SERVER_BUSY_UNTIL to Res.string.err_timestamp_server_busy_until,
	MessageKey.TIMESTAMP_MALFORMED_RESPONSE to Res.string.err_timestamp_malformed_response,
	MessageKey.TIMESTAMP_NO_TOKEN to Res.string.err_timestamp_no_token,
	MessageKey.TIMESTAMP_NOT_VERIFIED to Res.string.err_timestamp_not_verified,
	MessageKey.TIMESTAMP_REJECTED to Res.string.err_timestamp_rejected,
	MessageKey.TIMESTAMP_HASH_REJECTED to Res.string.err_timestamp_hash_rejected,
	MessageKey.TIMESTAMP_SHA256_REJECTED to Res.string.err_timestamp_sha256_rejected,
	MessageKey.DOCUMENT_TOO_COSTLY to Res.string.err_document_too_costly,
	MessageKey.VALIDATION_VALIDATION_FAILED to Res.string.err_validation_validation_failed,
	MessageKey.VALIDATION_REMOTE_VALIDATION_FAILED to Res.string.err_validation_remote_validation_failed,
	MessageKey.VALIDATION_INVALID_DOCUMENT to Res.string.err_validation_invalid_document,
	MessageKey.DOCUMENT_UNPACKS_TOO_LARGE to Res.string.err_document_unpacks_too_large,
	MessageKey.DOCUMENT_BREAKS_WHEN_CHANGED to Res.string.err_document_breaks_when_changed,
	MessageKey.DOCUMENT_HAS_BYTES_BEFORE_PDF to Res.string.err_document_has_bytes_before_pdf,
	MessageKey.VALIDATION_POLICY_FILE_NOT_SET to Res.string.err_validation_policy_file_not_set,
	MessageKey.VALIDATION_POLICY_FILE_UNREADABLE to Res.string.err_validation_policy_file_unreadable,
	MessageKey.VALIDATION_POLICY_FILE_INVALID to Res.string.err_validation_policy_file_invalid,
	MessageKey.TRUSTSTORE_PARSE_FAILED to Res.string.err_truststore_parse_failed,
	MessageKey.TRUSTSTORE_STORE_FAILED to Res.string.err_truststore_store_failed,
	MessageKey.TRUSTSTORE_OPERATION_FAILED to Res.string.err_truststore_operation_failed,
	MessageKey.TRUSTSTORE_NO_STORED_CERT_GLOBAL to Res.string.err_truststore_no_stored_cert_global,
	MessageKey.TRUSTSTORE_NO_STORED_CERT_PROFILE to Res.string.err_truststore_no_stored_cert_profile,
	MessageKey.TRUSTSTORE_NOT_FOUND_GLOBAL to Res.string.err_truststore_not_found_global,
	MessageKey.TRUSTSTORE_NOT_FOUND_PROFILE to Res.string.err_truststore_not_found_profile,
	MessageKey.TRUSTSTORE_INDEX_UNREADABLE to Res.string.err_truststore_index_unreadable,
	MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE to Res.string.err_truststore_certificates_unreadable,
	MessageKey.TRUSTSTORE_COPY_NOT_REPLACED to Res.string.err_truststore_copy_not_replaced,
	MessageKey.TRUSTSTORE_BUSY to Res.string.err_truststore_busy,
	MessageKey.CONFIG_LOAD_FAILED to Res.string.err_config_load_failed,
	MessageKey.CONFIG_SAVE_FAILED to Res.string.err_config_save_failed,
	MessageKey.CONFIG_UNREADABLE to Res.string.err_config_unreadable,
	MessageKey.CONFIG_NOT_CREATED to Res.string.err_config_not_created,
	MessageKey.CONFIG_UNREADABLE_NOT_OVERWRITTEN to Res.string.err_config_unreadable_not_overwritten,
	MessageKey.CONFIG_BUSY to Res.string.err_config_busy,
	MessageKey.CONFIG_READ_ONLY to Res.string.err_config_read_only,
	MessageKey.CONFIG_SERIALIZE_FAILED to Res.string.err_config_serialize_failed,
	MessageKey.CONFIG_DESERIALIZE_FAILED to Res.string.err_config_deserialize_failed,
	MessageKey.CONFIG_DOCUMENT_APP_NOT_GLOBAL to Res.string.err_config_document_app_not_global,
	MessageKey.CONFIG_DOCUMENT_APP_NOT_PROFILE to Res.string.err_config_document_app_not_profile,
	MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_APP to Res.string.err_config_document_global_not_app,
	MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_PROFILE to Res.string.err_config_document_global_not_profile,
	MessageKey.CONFIG_DOCUMENT_PROFILE_NOT_APP to Res.string.err_config_document_profile_not_app,
	MessageKey.CONFIG_DOCUMENT_PROFILE_NOT_GLOBAL to Res.string.err_config_document_profile_not_global,
	MessageKey.CONFIG_DOCUMENT_NOT_CONFIGURATION to Res.string.err_config_document_not_configuration,
	MessageKey.CONFIG_LOAD_FROM_SERVER_FAILED to Res.string.err_config_load_from_server_failed,
	MessageKey.CONFIG_SAVE_NOT_SUPPORTED_WEB to Res.string.err_config_save_not_supported_web,
	MessageKey.CONFIG_SERVER_READ_ONLY to Res.string.err_config_server_read_only,
	MessageKey.CONFIG_PASSWORD_STORE_FAILED to Res.string.err_config_password_store_failed,
	MessageKey.CONFIG_PASSWORD_NAME_INVALID to Res.string.err_config_password_name_invalid,
	MessageKey.CONFIG_MISSING_CERTIFICATE_BYTES to Res.string.err_config_missing_certificate_bytes,
	MessageKey.CONFIG_MISSING_DER_ENTRY to Res.string.err_config_missing_der_entry,
	MessageKey.CONFIG_ARCHIVE_MISSING_CONFIG_ENTRY to Res.string.err_config_archive_missing_config_entry,
	MessageKey.CONFIG_ARCHIVE_UNRECOGNIZED_FORMAT to Res.string.err_config_archive_unrecognized_format,
	MessageKey.CONFIG_ARCHIVE_CORRUPT_MANIFEST to Res.string.err_config_archive_corrupt_manifest,
	MessageKey.CONFIG_ARCHIVE_MISSING_MANIFEST to Res.string.err_config_archive_missing_manifest,
	MessageKey.CONFIG_ARCHIVE_NEWER_VERSION to Res.string.err_config_archive_newer_version,
	MessageKey.CONFIG_ARCHIVE_UNREADABLE to Res.string.err_config_archive_unreadable,
	MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_HASH to Res.string.err_config_cannot_disable_default_hash,
	MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_ENCRYPTION to Res.string.err_config_cannot_disable_default_encryption,
	MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH to Res.string.err_config_profile_disables_own_hash,
	MessageKey.CONFIG_PROFILE_DISABLES_OWN_ENCRYPTION to Res.string.err_config_profile_disables_own_encryption,
	MessageKey.CONFIG_CANNOT_DISABLE_TIMESTAMP_HASH to Res.string.err_config_cannot_disable_timestamp_hash,
	MessageKey.CONFIG_PROFILE_DISABLES_OWN_TIMESTAMP_HASH to Res.string.err_config_profile_disables_own_timestamp_hash,
	MessageKey.CONFIG_ALGORITHM_DATE_INVALID to Res.string.err_config_algorithm_date_invalid,
	MessageKey.CONFIG_PROFILE_ALGORITHM_DATE_INVALID to Res.string.err_config_profile_algorithm_date_invalid,
	MessageKey.CONFIG_TRUSTED_CERTIFICATE_UNREADABLE to Res.string.err_config_trusted_certificate_unreadable,
	MessageKey.CONFIG_PROFILE_TRUSTED_CERTIFICATE_UNREADABLE to
		Res.string.err_config_profile_trusted_certificate_unreadable,
	MessageKey.CONFIG_HASH_DISABLED to Res.string.err_config_hash_disabled,
	MessageKey.CONFIG_ENCRYPTION_DISABLED to Res.string.err_config_encryption_disabled,
	MessageKey.CONFIG_TIMESTAMP_HASH_DISABLED to Res.string.err_config_timestamp_hash_disabled,
	MessageKey.CONFIG_HASH_SELECTED_BUT_DISABLED to Res.string.err_config_hash_selected_but_disabled,
	MessageKey.CONFIG_ENCRYPTION_SELECTED_BUT_DISABLED to Res.string.err_config_encryption_selected_but_disabled,
	MessageKey.CONFIG_PROFILE_NOT_FOUND to Res.string.err_config_profile_not_found,
	MessageKey.CONFIG_PROFILE_EXISTS to Res.string.err_config_profile_exists,
	MessageKey.CONFIG_PROFILE_NAME_RESERVED to Res.string.err_config_profile_name_reserved,
	MessageKey.CONFIG_NO_PROFILE_NAMED to Res.string.err_config_no_profile_named,
	MessageKey.CONFIG_TRUSTED_LIST_NOT_FOUND to Res.string.err_config_trusted_list_not_found,
	MessageKey.CONFIG_TRUSTED_LIST_NOT_FOUND_IN_PROFILE to Res.string.err_config_trusted_list_not_found_in_profile,
	MessageKey.CONFIG_TSP_NOT_FOUND to Res.string.err_config_tsp_not_found,
	MessageKey.CONFIG_SERVICE_NOT_FOUND to Res.string.err_config_service_not_found,
	MessageKey.CONFIG_DRAFT_NOT_FOUND to Res.string.err_config_draft_not_found,
	MessageKey.CONFIG_TRUSTED_LIST_COMPILE_FAILED to Res.string.err_config_trusted_list_compile_failed,
	MessageKey.CONFIG_TRUSTED_LIST_WRITE_FAILED to Res.string.err_config_trusted_list_write_failed,
	MessageKey.CONFIG_RENEWAL_JOB_NOT_FOUND to Res.string.err_config_renewal_job_not_found,
	MessageKey.CONFIG_RENEWAL_JOB_NAME_BLANK to Res.string.err_config_renewal_job_name_blank,
	MessageKey.CONFIG_RENEWAL_JOB_BUFFER_DAYS_INVALID to Res.string.err_config_renewal_job_buffer_days_invalid,
	MessageKey.CONFIG_RENEWAL_JOB_BACKUPS_INVALID to Res.string.err_config_renewal_job_backups_invalid,
	MessageKey.CONFIG_PKCS11_LIBRARY_NOT_FOUND to Res.string.err_config_pkcs11_library_not_found,
	MessageKey.CONFIG_NO_SERIALIZER_FOR_FORMAT to Res.string.err_config_no_serializer_for_format,
	MessageKey.CERT_ROLE_SIGNING_CERTIFICATE to Res.string.cert_role_signing_certificate,
	MessageKey.CERT_ROLE_TIMESTAMP_CERTIFICATE to Res.string.cert_role_timestamp_certificate,
	MessageKey.CERT_ROLE_ROOT_CA to Res.string.cert_role_root_ca,
	MessageKey.CERT_ROLE_CERTIFICATE_AUTHORITY to Res.string.cert_role_certificate_authority,
	MessageKey.CERT_ROLE_INTERMEDIATE_CA to Res.string.cert_role_intermediate_ca,
	MessageKey.TRUST_SOURCE_GLOBAL_STORE to Res.string.trust_source_global_store,
	MessageKey.TRUST_SOURCE_PROFILE to Res.string.trust_source_profile,
	MessageKey.TRUST_SOURCE_TRUSTED_LIST to Res.string.trust_source_trusted_list,
	MessageKey.REVOCATION_LABEL_STATUS to Res.string.revocation_label_status,
	MessageKey.REVOCATION_LABEL_METHOD to Res.string.revocation_label_method,
	MessageKey.REVOCATION_LABEL_SOURCE to Res.string.revocation_label_source,
	MessageKey.REVOCATION_LABEL_RESPONDER to Res.string.revocation_label_responder,
	MessageKey.REVOCATION_LABEL_RESPONSE_PRODUCED to Res.string.revocation_label_response_produced,
	MessageKey.REVOCATION_LABEL_STATUS_AS_OF to Res.string.revocation_label_status_as_of,
	MessageKey.REVOCATION_LABEL_FRESH_UNTIL to Res.string.revocation_label_fresh_until,
	MessageKey.REVOCATION_LABEL_CRL_ISSUED to Res.string.revocation_label_crl_issued,
	MessageKey.REVOCATION_LABEL_NEXT_CRL_BY to Res.string.revocation_label_next_crl_by,
	MessageKey.REVOCATION_LABEL_PRODUCED_AT to Res.string.revocation_label_produced_at,
	MessageKey.REVOCATION_LABEL_THIS_UPDATE to Res.string.revocation_label_this_update,
	MessageKey.REVOCATION_LABEL_NEXT_UPDATE to Res.string.revocation_label_next_update,
	MessageKey.REVOCATION_LABEL_REVOKED_ON to Res.string.revocation_label_revoked_on,
	MessageKey.REVOCATION_LABEL_REASON to Res.string.revocation_label_reason,
	MessageKey.REVOCATION_LABEL_ACCEPTED to Res.string.revocation_label_accepted,
	MessageKey.REVOCATION_NOT_ACCEPTED to Res.string.revocation_not_accepted,
	MessageKey.REVOCATION_SOURCE_EMBEDDED_SEALED to Res.string.revocation_source_embedded_sealed,
	MessageKey.REVOCATION_SOURCE_EMBEDDED to Res.string.revocation_source_embedded,
	MessageKey.REVOCATION_SOURCE_ONLINE to Res.string.revocation_source_online,
	MessageKey.REVOCATION_STATUS_GOOD to Res.string.revocation_status_good,
	MessageKey.REVOCATION_STATUS_REVOKED to Res.string.revocation_status_revoked,
	MessageKey.REVOCATION_STATUS_UNKNOWN to Res.string.revocation_status_unknown,
	MessageKey.REVOCATION_CONCLUSION_REVOKED to Res.string.revocation_conclusion_revoked,
	MessageKey.REVOCATION_CONCLUSION_REVOKED_LATER to Res.string.revocation_conclusion_revoked_later,
	MessageKey.REVOCATION_CONCLUSION_NOT_REVOKED to Res.string.revocation_conclusion_not_revoked,
	MessageKey.REVOCATION_CONCLUSION_UNDETERMINED to Res.string.revocation_conclusion_undetermined,
	MessageKey.REVOCATION_CONCLUSION_REVOKED_TIME_UNKNOWN to Res.string.revocation_conclusion_revoked_time_unknown,
	MessageKey.REVOCATION_CONCLUSION_UNDETERMINED_TIME_UNKNOWN to
		Res.string.revocation_conclusion_undetermined_time_unknown,
	MessageKey.TRUST_TIER_QUALIFIED to Res.string.trust_tier_qualified,
	MessageKey.TRUST_TIER_RECOGNIZED to Res.string.trust_tier_recognized,
	MessageKey.TRUST_TIER_NOT_QUALIFIED to Res.string.trust_tier_not_qualified,
	MessageKey.SIGNATURE_QSCD_RESIDENCE to Res.string.signature_qscd_residence,
	MessageKey.WARNING_REVOCATION_NOT_FOUND to Res.string.warning_revocation_not_found,
	MessageKey.WARNING_REVOCATION_DOWNLOADS_LIMITED to Res.string.warning_revocation_downloads_limited,
	MessageKey.WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY to Res.string.warning_revocation_after_certificate_expiry,
	MessageKey.WARNING_REVOCATION_ACCESS_POINT_MISSING to Res.string.warning_revocation_access_point_missing,
	MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to Res.string.warning_revocation_untrusted_chain,
	MessageKey.WARNING_ISSUER_NOT_FOUND to Res.string.warning_issuer_not_found,
	MessageKey.WARNING_REVOCATION_STATUS_UNKNOWN to Res.string.warning_revocation_status_unknown,
	MessageKey.WARNING_REVOCATION_POE_MISSING to Res.string.warning_revocation_poe_missing,
	MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME to Res.string.warning_revocation_poe_stale_by_time,
	MessageKey.WARNING_REVOCATION_POE_STALE_GENERIC to Res.string.warning_revocation_poe_stale_generic,
	MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME to Res.string.warning_fresh_revocation_missing_by_time,
	MessageKey.WARNING_FRESH_REVOCATION_MISSING_GENERIC to Res.string.warning_fresh_revocation_missing_generic,
	MessageKey.WARNING_CERTIFICATE_REVOKED to Res.string.warning_certificate_revoked,
	MessageKey.WARNING_SIGNATURE_BROKEN to Res.string.warning_signature_broken,
	MessageKey.WARNING_SIGNATURE_UNVERIFIABLE to Res.string.warning_signature_unverifiable,
	MessageKey.WARNING_TIMESTAMP_BROKEN to Res.string.warning_timestamp_broken,
	MessageKey.WARNING_TIMESTAMP_UNTRUSTED to Res.string.warning_timestamp_untrusted,
	MessageKey.WARNING_TIMESTAMP_PASSED_OVER to Res.string.warning_timestamp_passed_over,
	MessageKey.WARNING_TIMESTAMP_SERVER_UNTRUSTED to Res.string.warning_timestamp_server_untrusted,
	MessageKey.WARNING_CERTIFICATE_PARSE_ERROR to Res.string.warning_certificate_parse_error,
	MessageKey.WARNING_TSP_FAILURE to Res.string.warning_tsp_failure,
	MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING to Res.string.warning_level_revocation_data_missing,
	MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED to Res.string.warning_level_chain_untrusted,
	MessageKey.WARNING_LEVEL_ISSUER_MISSING to Res.string.warning_level_issuer_missing,
	MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING to Res.string.warning_level_timestamp_missing,
	MessageKey.WARNING_LEVEL_UNCONFIRMED to Res.string.warning_level_unconfirmed,
	MessageKey.WARNING_TIMESTAMP_FIELD_LOCKED to Res.string.warning_timestamp_field_locked,
	MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE to Res.string.warning_tl_refresh_incomplete,
	MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE to Res.string.warning_tl_signing_certificate_unreadable,
	MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED to Res.string.warning_tl_signature_unverified,
	MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE to Res.string.warning_tl_content_unreadable,
	MessageKey.VALIDATION_SIGNATURE_POLICY_UNTRUSTED to Res.string.validation_signature_policy_untrusted,
	MessageKey.VALIDATION_TIMESTAMP_POLICY_UNTRUSTED to Res.string.validation_timestamp_policy_untrusted,
	MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF to Res.string.validation_rejected_timestamp_no_proof,
	MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY to Res.string.validation_issued_by_non_authority,
	MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED to Res.string.validation_ocsp_response_disregarded,
	MessageKey.VALIDATION_HASH_DISABLED to Res.string.validation_hash_disabled,
	MessageKey.VALIDATION_ENCRYPTION_DISABLED to Res.string.validation_encryption_disabled,
	MessageKey.VALIDATION_EU_LOTL_UNAVAILABLE to Res.string.validation_eu_lotl_unavailable,
	MessageKey.VALIDATION_TRUST_STORE_UNREADABLE to Res.string.validation_trust_store_unreadable,
	MessageKey.VALIDATION_TRUSTED_CERTIFICATE_UNREADABLE to Res.string.validation_trusted_certificate_unreadable,
	MessageKey.VALIDATION_STATE_NOT_COMPARED to Res.string.validation_state_not_compared,
	MessageKey.VALIDATION_ATTACHMENTS_CHANGED to Res.string.validation_attachments_changed,
	MessageKey.VALIDATION_SCRIPTS_CHANGED to Res.string.validation_scripts_changed,
	MessageKey.REPORT_TITLE to Res.string.report_title,
	MessageKey.REPORT_LABEL_DOCUMENT to Res.string.signature_label_document,
	MessageKey.REPORT_LABEL_VALIDATION_TIME to Res.string.signature_label_validation_time,
	MessageKey.REPORT_LABEL_OVERALL_RESULT to Res.string.report_label_overall_result,
	MessageKey.REPORT_LABEL_TRUST_TIER to Res.string.report_label_trust_tier,
	MessageKey.REPORT_RESULT_VALID to Res.string.signature_result_valid,
	MessageKey.REPORT_RESULT_INVALID to Res.string.signature_result_invalid,
	MessageKey.REPORT_RESULT_INDETERMINATE to Res.string.signature_result_indeterminate,
	MessageKey.REPORT_RESULT_NO_SIGNATURES to Res.string.report_result_no_signatures,
	MessageKey.REPORT_NO_SIGNATURES_FOUND to Res.string.signature_no_signatures,
	MessageKey.REPORT_SECTION_SIGNATURE to Res.string.report_section_signature,
	MessageKey.REPORT_LABEL_INDICATION to Res.string.signature_label_indication,
	MessageKey.REPORT_INDICATION_TOTAL_PASSED to Res.string.report_indication_total_passed,
	MessageKey.REPORT_INDICATION_TOTAL_FAILED to Res.string.report_indication_total_failed,
	MessageKey.REPORT_INDICATION_INDETERMINATE to Res.string.validation_indication_indeterminate,
	MessageKey.REPORT_LABEL_SUB_INDICATION to Res.string.signature_label_sub_indication,
	MessageKey.REPORT_LABEL_SIGNED_BY to Res.string.signature_label_signed_by,
	MessageKey.REPORT_LABEL_LEVEL to Res.string.signature_label_level,
	MessageKey.REPORT_LABEL_TIME to Res.string.signature_label_time,
	MessageKey.REPORT_LABEL_QUALIFICATION to Res.string.signature_label_qualification,
	MessageKey.REPORT_LABEL_HASH_ALGORITHM to Res.string.label_hash_algorithm,
	MessageKey.REPORT_LABEL_ENCRYPTION to Res.string.signature_label_encryption,
	MessageKey.REPORT_LABEL_PRODUCTION_TIME to Res.string.signature_label_production_time,
	MessageKey.REPORT_YES to Res.string.report_yes,
	MessageKey.REPORT_DATE_UNKNOWN to Res.string.signature_date_unknown,
	MessageKey.REPORT_SECTION_ERRORS to Res.string.signature_label_errors,
	MessageKey.REPORT_SECTION_WARNINGS to Res.string.signature_label_warnings,
	MessageKey.REPORT_SECTION_INFORMATION to Res.string.signature_label_information,
	MessageKey.REPORT_SECTION_QUALIFICATION_ERRORS to Res.string.signature_label_qualification_errors,
	MessageKey.REPORT_SECTION_QUALIFICATION_WARNINGS to Res.string.signature_label_qualification_warnings,
	MessageKey.REPORT_SECTION_QUALIFICATION_INFORMATION to Res.string.signature_label_qualification_information,
	MessageKey.REPORT_SECTION_CERTIFICATE to Res.string.signature_section_certificate,
	MessageKey.REPORT_LABEL_SUBJECT to Res.string.signature_label_subject,
	MessageKey.REPORT_LABEL_ISSUER to Res.string.signature_label_issuer,
	MessageKey.REPORT_LABEL_SERIAL to Res.string.signature_label_serial,
	MessageKey.REPORT_LABEL_VALID_FROM to Res.string.signature_label_valid_from,
	MessageKey.REPORT_LABEL_VALID_TO to Res.string.signature_label_valid_to,
	MessageKey.REPORT_LABEL_KEY_USAGES to Res.string.signature_label_key_usages,
	MessageKey.REPORT_LABEL_PUBLIC_KEY to Res.string.signature_label_public_key,
	MessageKey.REPORT_SECTION_CERTIFICATE_CHAIN to Res.string.report_section_certificate_chain,
	MessageKey.REPORT_TRUSTED_VIA to Res.string.report_trusted_via,
	MessageKey.REPORT_SECTION_REVOCATION to Res.string.report_section_revocation,
	MessageKey.REPORT_SECTION_TIMESTAMPS to Res.string.report_section_timestamps,
	MessageKey.REPORT_SECTION_DOCUMENT_TIMESTAMPS to Res.string.report_section_document_timestamps,
	MessageKey.REPORT_SECTION_TRUSTED_LIST_WARNINGS to Res.string.signature_trusted_list_warnings,
	MessageKey.REPORT_TIMESTAMP_SIGNATURE to Res.string.validation_ts_signature,
	MessageKey.REPORT_TIMESTAMP_ARCHIVE to Res.string.validation_ts_archive,
	MessageKey.REPORT_TIMESTAMP_DOCUMENT to Res.string.validation_ts_document,
	MessageKey.REPORT_TIMESTAMP_CONTENT to Res.string.validation_ts_content,
	MessageKey.REPORT_KEY_USAGE_DIGITAL_SIGNATURE to Res.string.report_key_usage_digital_signature,
	MessageKey.REPORT_KEY_USAGE_NON_REPUDIATION to Res.string.report_key_usage_non_repudiation,
	MessageKey.REPORT_KEY_USAGE_KEY_ENCIPHERMENT to Res.string.report_key_usage_key_encipherment,
	MessageKey.REPORT_KEY_USAGE_DATA_ENCIPHERMENT to Res.string.report_key_usage_data_encipherment,
	MessageKey.REPORT_KEY_USAGE_KEY_AGREEMENT to Res.string.report_key_usage_key_agreement,
	MessageKey.REPORT_KEY_USAGE_KEY_CERT_SIGN to Res.string.report_key_usage_key_cert_sign,
	MessageKey.REPORT_KEY_USAGE_CRL_SIGN to Res.string.report_key_usage_crl_sign,
	MessageKey.REPORT_KEY_USAGE_ENCIPHER_ONLY to Res.string.report_key_usage_encipher_only,
	MessageKey.REPORT_KEY_USAGE_DECIPHER_ONLY to Res.string.report_key_usage_decipher_only,
)

/**
 * The affected-entity count plural for each warning key whose summary embeds a count, keyed so a
 * localizing frontend can render the phrase ("2 certificates") in its own locale with correct plural
 * agreement. Keys absent here carry no count.
 */
private val WARNING_COUNT_PLURAL: Map<MessageKey, PluralStringResource> = mapOf(
	MessageKey.WARNING_REVOCATION_NOT_FOUND to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_ACCESS_POINT_MISSING to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_STATUS_UNKNOWN to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_POE_MISSING to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_REVOCATION_POE_STALE_GENERIC to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_FRESH_REVOCATION_MISSING_GENERIC to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_CERTIFICATE_REVOKED to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED to Res.plurals.warning_affected_certificates,
	MessageKey.WARNING_TIMESTAMP_BROKEN to Res.plurals.warning_affected_timestamps,
	MessageKey.WARNING_TIMESTAMP_UNTRUSTED to Res.plurals.warning_affected_timestamps,
	MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE to Res.plurals.warning_affected_trusted_lists,
	MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED to Res.plurals.warning_affected_trusted_lists,
	MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE to Res.plurals.warning_affected_trusted_lists,
)

/** The keys that name configuration layers among their arguments, as [ConfigLayer.phrase] writes them. */
private val LAYER_NAMING_KEYS: Set<MessageKey> =
	setOf(MessageKey.CONFIG_HASH_SELECTED_BUT_DISABLED, MessageKey.CONFIG_ENCRYPTION_SELECTED_BUT_DISABLED)

/**
 * The name of each configuration layer inside the sentence of a [LAYER_NAMING_KEYS] key. A Czech or Slovak name
 * holds its preposition, as in "v profilu", since the preposition and the case the sentence needs belong to the name.
 */
private val LAYER_RES: Map<ConfigLayer, StringResource> = mapOf(
	ConfigLayer.GLOBAL to Res.string.config_layer_global,
	ConfigLayer.PROFILE to Res.string.config_layer_profile,
	ConfigLayer.OPERATION to Res.string.config_layer_operation,
)

/**
 * Resolve this text to the active locale: the translated Compose Resource if there is one, else the
 * bundled English.
 *
 * A sanitized warning whose sentence embeds an affected-entity count (see [WARNING_COUNT_PLURAL])
 * carries, as its first argument, the English count phrase the sanitizer bakes for headless callers.
 * The count is read back from that phrase and rendered as a locale-correct plural, so a translated
 * sentence reads "2 certifikáty" rather than the English "2 certificates" spliced in, wherever the
 * warning is shown. Any further arguments (e.g. a locale-independent due time) pass through.
 *
 * An error that names configuration layers (see [LAYER_NAMING_KEYS]) carries their English names, which
 * [localizedLayers] replaces by those of the active locale in the same way. Every argument is shown as
 * [shownArgs] writes it.
 */
@Composable
fun LocalizableText.localized(): String = when (this) {
	is LocalizableText.Literal -> value
	is LocalizableText.Keyed -> {
		val res = MESSAGE_RES[key]
		val plural = WARNING_COUNT_PLURAL[key]
		when {
			res == null -> english()
			key in LAYER_NAMING_KEYS -> stringResource(res, *shownArgs().map { localizedLayers(it) }.toTypedArray())
			plural == null -> stringResource(res, *shownArgs().toTypedArray())
			else -> {
				val count = affectedCount()
				val phrase = pluralStringResource(plural, count, count)
				stringResource(res, phrase, *shownArgs().drop(1).toTypedArray())
			}
		}
	}
}

/**
 * Resolve this text to the active locale outside the composition, to the same words as [localized] does in it.
 */
private suspend fun LocalizableText.resolve(): String = when (this) {
	is LocalizableText.Literal -> value
	is LocalizableText.Keyed -> {
		val res = MESSAGE_RES[key]
		val plural = WARNING_COUNT_PLURAL[key]
		when {
			res == null -> english()
			key in LAYER_NAMING_KEYS -> getString(res, *shownArgs().map { resolveLayers(it) }.toTypedArray())
			plural == null -> getString(res, *shownArgs().toTypedArray())
			else -> {
				val count = affectedCount()
				val phrase = getPluralString(plural, count, count)
				getString(res, phrase, *shownArgs().drop(1).toTypedArray())
			}
		}
	}
}

/**
 * The arguments of this message as [EnglishMessages][cz.pizavo.omnisign.domain.model.text.EnglishMessages] writes them
 * too: a name from a certificate or a token may hold a line break or a mark that reverses the text after it, which
 * [shownInReport] shows as an escape.
 */
private fun LocalizableText.Keyed.shownArgs(): List<String> = args.map(::shownInReport)

/**
 * The configuration layers the English argument [text] names, in the active locale, or [text] itself when it names
 * none, as an algorithm's name does.
 */
@Composable
private fun localizedLayers(text: String): String =
	ConfigLayer.fromPhrase(text)
		?.map { stringResource(LAYER_RES.getValue(it)) }
		?.reduce { joined, next -> stringResource(Res.string.config_layers_joined, joined, next) }
		?: text

/** The same words for [text] as [localizedLayers] gives, outside the composition. */
private suspend fun resolveLayers(text: String): String =
	ConfigLayer.fromPhrase(text)
		?.map { getString(LAYER_RES.getValue(it)) }
		?.reduce { joined, next -> getString(Res.string.config_layers_joined, joined, next) }
		?: text

/**
 * The count at the start of the English phrase that a sanitized warning carries as its first argument, such as
 * the 2 of "2 certificates", or 1 when there is none.
 */
private fun LocalizableText.Keyed.affectedCount(): Int =
	args.firstOrNull()?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 1

/**
 * Return what [render] makes with a function that gives a text in the language the app shows at this moment, for a
 * document written outside the composition, such as an exported report.
 *
 * Compose resolves a string outside the composition only from a coroutine, while [render] is an ordinary function.
 * It is therefore called until every text it asks for is resolved: the first call, whose result is dropped, tells
 * which texts these are, and the second is given them in the app's language. A text whose argument is itself a
 * rendered text, such as the trust source a certificate is trusted via, takes one call more.
 */
suspend fun <T> renderInAppLanguage(render: ((LocalizableText) -> String) -> T): T {
	val resolved = mutableMapOf<LocalizableText, String>()
	while (true) {
		val missing = mutableSetOf<LocalizableText>()
		val result = render { text -> resolved[text] ?: text.english().also { missing += text } }
		if (missing.isEmpty()) return result
		missing.forEach { resolved[it] = it.resolve() }
	}
}

/**
 * Resolve each message in this list to the active locale via [localized].
 */
@Composable
fun List<LocalizableText>.localizedMessages(): List<String> {
	val resolved = ArrayList<String>(size)
	for (message in this) resolved += message.localized()
	return resolved
}

/**
 * Resolve a sanitized warning's [AnnotatedWarning.summary] to the active locale via [localized],
 * which re-derives the plural count from the baked count phrase (equal to the [AnnotatedWarning.affectedIds]
 * count). [localizedCountPhrase] locates the same phrase for the clickable span.
 */
@Composable
fun AnnotatedWarning.localizedSummary(): String = summary.localized()

/**
 * The localized, pluralized count phrase (e.g. "2 certificates") a warning's summary embeds, or null
 * when the warning carries no count or names no specific entity. The count comes from
 * [AnnotatedWarning.affectedIds] so the phrase agrees with what the "show affected" affordance lists,
 * letting a caller locate it within [localizedSummary] to render it as the clickable span.
 */
@Composable
fun AnnotatedWarning.localizedCountPhrase(): String? {
	val keyed = summary as? LocalizableText.Keyed ?: return null
	val plural = WARNING_COUNT_PLURAL[keyed.key] ?: return null
	if (affectedIds.isEmpty()) return null
	return pluralStringResource(plural, affectedIds.size, affectedIds.size)
}

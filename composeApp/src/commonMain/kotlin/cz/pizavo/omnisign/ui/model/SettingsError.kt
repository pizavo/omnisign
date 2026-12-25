package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.Composable
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/** An error surfaced on the settings dialog, emitted by the VM as locale-agnostic data; the UI resolves it via [resolve]. */
sealed interface SettingsError {
	/** The scheduler run-time fields are out of range. */
	data object SchedulerTimeInvalid : SettingsError

	/** The scheduler log file is not an absolute path, which a scheduled run could not rely on. */
	data object SchedulerLogFileNotAbsolute : SettingsError

	/** The PKCS#11 probe timeout is outside 1–120 seconds. */
	data object Pkcs11ProbeTimeoutInvalid : SettingsError

	/** The trusted-list refresh interval is below 1 hour, or too large a number of hours to hold. */
	data object TrustedListRefreshIntervalInvalid : SettingsError

	/** The renewal staleness threshold is below 1 day while its warning is on. */
	data object StalenessThresholdInvalid : SettingsError

	/** A TSA password was entered without the username the credential store keeps it under. */
	data object TsaPasswordNeedsUsername : SettingsError

	/**
	 * A TSA password was entered, but the credential store keeps passwords in memory only, so it
	 * would be lost when the application exits while the configuration still pointed at it.
	 */
	data object TsaPasswordNotKept : SettingsError

	/** The proxy host is not a host name or an IP address, as a scheme or a port in it makes it. */
	data object ProxyHostInvalid : SettingsError

	/** The proxy port is not a whole number from 1 to 65535. */
	data object ProxyPortInvalid : SettingsError

	/** The bypass entry [entry] is not a host name, `*.` and a domain, or `*`. */
	data class ProxyBypassInvalid(val entry: String) : SettingsError

	/** A proxy password was entered without the username the credential store keeps it under. */
	data object ProxyPasswordNeedsUsername : SettingsError

	/**
	 * A proxy password was entered, but the credential store keeps passwords in memory only, so it
	 * would be lost when the application exits while the configuration still pointed at it.
	 */
	data object ProxyPasswordNotKept : SettingsError

	/**
	 * A timestamp server password and a proxy password were entered, and the credential store kept the first
	 * one but not the second, for [reason], so no setting was saved. [tsaPasswordStored] tells whether the
	 * timestamp server password is in the store nevertheless, as it could not be taken back.
	 */
	data class ProxyPasswordNotStored(val reason: LocalizableText, val tsaPasswordStored: Boolean) : SettingsError

	/** Refreshing a trusted list failed; [reason] is the underlying cause. */
	data class RefreshFailed(val reason: String) : SettingsError

	/** Installing the OS scheduler failed; [reason] is the underlying cause, or `null` when it gave none. */
	data class SchedulerInstallFailed(val reason: String?) : SettingsError

	/**
	 * Removing the renewal job from the OS scheduler failed, so it may go on running; [reason] is the underlying
	 * cause, or `null` when the OS scheduler gave none.
	 */
	data class SchedulerRemovalFailed(val reason: String?) : SettingsError

	/** The choice of the title bar could not be saved, though the other settings were. */
	data object TitleBarNotSaved : SettingsError

	/** The exported configuration archive could not be saved; [reason] is the underlying cause. */
	data class ArchiveNotSaved(val reason: String) : SettingsError

	/** The configuration archive chosen for import could not be read; [reason] is the underlying cause. */
	data class ArchiveNotRead(val reason: String) : SettingsError

	/** A domain error carried as localizable [text] (resolved to the active locale by the UI). */
	data class Domain(val text: LocalizableText) : SettingsError
}

/**
 * Resolve this settings error to its localized, human-readable message.
 */
@Composable
fun SettingsError.resolve(): String = when (this) {
	SettingsError.SchedulerTimeInvalid -> stringResource(Res.string.settings_error_scheduler_time_invalid)
	SettingsError.SchedulerLogFileNotAbsolute ->
		stringResource(Res.string.settings_error_scheduler_log_file_not_absolute)
	SettingsError.Pkcs11ProbeTimeoutInvalid -> stringResource(Res.string.settings_error_pkcs11_probe_timeout_invalid)
	SettingsError.TrustedListRefreshIntervalInvalid ->
		stringResource(Res.string.settings_error_tl_refresh_interval_invalid)
	SettingsError.StalenessThresholdInvalid -> stringResource(Res.string.settings_error_staleness_threshold_invalid)
	SettingsError.TsaPasswordNeedsUsername -> stringResource(Res.string.settings_error_tsa_password_needs_username)
	SettingsError.TsaPasswordNotKept -> stringResource(Res.string.settings_error_tsa_password_not_kept)
	SettingsError.ProxyHostInvalid -> stringResource(Res.string.settings_error_proxy_host_invalid)
	SettingsError.ProxyPortInvalid -> stringResource(Res.string.settings_error_proxy_port_invalid)
	is SettingsError.ProxyBypassInvalid -> stringResource(Res.string.settings_error_proxy_bypass_invalid, entry)
	SettingsError.ProxyPasswordNeedsUsername ->
		stringResource(Res.string.settings_error_proxy_password_needs_username)
	SettingsError.ProxyPasswordNotKept -> stringResource(Res.string.settings_error_proxy_password_not_kept)
	is SettingsError.ProxyPasswordNotStored -> stringResource(
		if (tsaPasswordStored) Res.string.settings_error_proxy_password_not_stored_tsa_stored
		else Res.string.settings_error_proxy_password_not_stored,
		reason.localized(),
	)
	is SettingsError.RefreshFailed -> stringResource(Res.string.settings_error_refresh_failed, reason)
	is SettingsError.SchedulerInstallFailed -> stringResource(
		Res.string.settings_error_scheduler_install_failed,
		reason ?: stringResource(Res.string.settings_error_reason_unknown),
	)
	is SettingsError.SchedulerRemovalFailed -> stringResource(
		Res.string.settings_error_scheduler_removal_failed,
		reason ?: stringResource(Res.string.settings_error_reason_unknown),
	)
	SettingsError.TitleBarNotSaved -> stringResource(Res.string.settings_error_title_bar_not_saved)
	is SettingsError.ArchiveNotSaved -> stringResource(Res.string.settings_error_archive_not_saved, reason)
	is SettingsError.ArchiveNotRead -> stringResource(Res.string.settings_error_archive_not_read, reason)
	is SettingsError.Domain -> text.localized()
}

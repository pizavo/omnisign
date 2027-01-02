package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.*
import cz.pizavo.omnisign.domain.model.config.enums.*
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.ui.platform.isBlankOrAbsoluteFilePath
import kotlinx.datetime.LocalDate

/**
 * Mutable-friendly UI state for the global configuration edit dialog.
 *
 * All fields mirror [GlobalConfig] but use primitive/nullable types suitable
 * for two-way data binding with Compose text fields and selectors. Nested
 * configs ([OcspConfig], [CrlConfig], [ValidationConfig]) are flattened into
 * top-level properties so that each form control maps to a single field.
 *
 * The defaults are those of a [GlobalConfig] and a [SchedulerConfig] that set nothing, so a dialog
 * shown before its load completes, or after a load fails, shows what a save would write.
 *
 * @property defaultHashAlgorithm Default hash algorithm for signing.
 * @property defaultEncryptionAlgorithm Default encryption algorithm, or `null` for auto-detect.
 * @property addSignatureTimestamp Whether the default level includes a signature timestamp and revocation data (B-LT),
 *   or the signature timestamp alone while a B-T default is kept (see [appliedTo]).
 * @property addArchivalTimestamp Whether the default level includes an archival document timestamp (B-LTA).
 * @property disabledHashAlgorithms Hash algorithms disabled globally.
 * @property disabledEncryptionAlgorithms Encryption algorithms disabled globally.
 * @property timestampEnabled Whether the timestamp server section is active.
 * @property timestampUrl TSA endpoint URL.
 * @property timestampUsername HTTP Basic auth username for the TSA.
 * @property timestampPassword HTTP Basic auth password for the current edit session, held as
 *   [Sensitive] so the state's string form never shows it, and cleared once a save that stored it in
 *   the credential store completes. While the timestamp server section is on, a save refuses one
 *   entered without a [timestampUsername].
 * @property hasStoredPassword Whether the OS credential store holds a password under the credential key of
 *   [loadedTimestampServer].
 * @property loadedTimestampServer The timestamp server as the configuration named it when the dialog loaded it, or
 *   as the last save wrote it; a save without a new [timestampPassword] keeps its credential key while the form
 *   stays on its server (see [savedTimestampServer]).
 * @property timestampTimeout TSA request timeout in milliseconds, stored as a string for the text field.
 * @property timestampHashAlgorithm The hash algorithm timestamp requests digest with.
 * @property ocspTimeout OCSP request timeout in milliseconds, stored as a string.
 * @property crlTimeout CRL request timeout in milliseconds, stored as a string.
 * @property proxy The HTTP proxy of online requests, as its fields edit it.
 * @property validationPolicyType Validation policy source.
 * @property customPolicyPath Path to a custom validation policy file.
 * @property checkRevocation Whether to check certificate revocation status.
 * @property allowExpiredCertificate Whether to allow signing with an expired signing certificate.
 * @property useEuLotl Whether to use the EU List of Trusted Lists.
 * @property alertIfNotEuLotl Whether the validation UI flags signatures not anchored on the EU LOTL.
 * @property algorithmConstraints The stored levels and dates for expired algorithms, as the configuration held them
 *   when the dialog loaded it. What the next save makes of them is [pendingAlgorithmConstraints].
 * @property followValidationPolicy Whether the next save removes the levels and dates in [algorithmConstraints], so
 *   that the validation policy's own apply. Off until the user asks for it, so that no other save does.
 * @property chosenAlgorithmDates The dates the user has chosen for single algorithms since the configuration was
 *   loaded or saved, by the entry of the validation policy each one is for, and `null` for the policy's own date. The
 *   next save writes them over the stored ones, also over those [followValidationPolicy] leaves.
 * @property customTrustedLists Registered external trusted list sources.
 * @property trustedCertificates Global-scope directly-trusted certificates currently in the
 *   app-managed trust store (the baseline loaded when the dialog opened). The form lists them all,
 *   those in [pendingTrustedCertRemovals] marked as being removed, and then [pendingTrustedCertAdds].
 * @property pendingTrustedCertAdds Certificates staged to be added to the global scope on save.
 * @property pendingTrustedCertRemovals Fingerprints of baseline certificates staged for removal on save.
 * @property trustedCertsAvailable Whether a trust store is bound: the desktop's own, or on the web
 *   the server's, read through a read-only remote store. `false` only where neither is bound.
 * @property trustedCertsReadError Why the trust store could not list [trustedCertificates] the last time,
 *   which are empty then, or `null` when it could. The form shows it in place of the certificates, so
 *   that it does not say that there are none.
 * @property trustedCertAddError Error from the last failed certificate add attempt, or `null`. Emitted
 *   as locale-agnostic data; the UI resolves it to a message via [TrustedCertAddError.resolve].
 * @property customPkcs11Libraries User-registered PKCS#11 middleware libraries.
 * @property pkcs11ProbeTimeout Seconds to wait for a single PKCS#11 library probe, stored as a
 *   string for the text field. A save refuses a value outside 1–120.
 * @property trustedListRefreshInterval Process-global trusted-list refresh interval in hours,
 *   stored as a string for the text field. A save refuses a value below 1 or above [Int.MAX_VALUE],
 *   which is the CLI option's limit too and keeps the refresh scheduler's milliseconds well within
 *   a `Long`.
 * @property renewalJobs Renewal jobs managed in this edit session.
 * @property availableProfiles Names of profiles available for the renewal job profile dropdown.
 * @property activeProfile The currently active profile name, used as the default selection when adding a renewal job.
 * @property schedulerCliPath Manual fallback path to the OmniSign executable, used only when auto-detection is unavailable.
 * @property schedulerAutoDetectedPath Auto-detected executable path of the running process, or `null` when unavailable.
 *   When present, this path takes precedence over [schedulerCliPath] for scheduler installation and is shown as
 *   read-only info in the UI. The editable [schedulerCliPath] field is hidden.
 * @property schedulerHour Hour of the day (0–23) for the daily scheduler run.
 * @property schedulerMinute Minute (0–59) for the daily scheduler run.
 * @property schedulerLogFile Optional append-only log file path for scheduler output.
 * @property stalenessNotificationEnabled Whether to warn (via OS notification) when renewal has gone
 *   too long without a successful run.
 * @property stalenessThresholdDays Days without a successful run before the staleness warning fires,
 *   stored as a string for the text field. A save refuses a value below 1 while the warning is on,
 *   and coerces one to 1 while it is off, as the field is then hidden.
 * @property schedulerStatus Whether the OS scheduler job is currently registered, and whether the user switched it off
 *   there (read-only, queried on load and after a save).
 * @property schedulerSwitchOn Whether the next save switches the OS scheduler job on again after the user switched it
 *   off. Off until they ask for it, so that no other save does; see [canSwitchSchedulerOn] for when it can be asked.
 * @property schedulerInstallPending Whether the OS scheduler job is missing where Save can register
 *   it: the last save wrote the configuration but could not register the job, or the dialog loaded
 *   renewal jobs and an executable path while the job was not registered, in both cases on a system
 *   whose OS scheduler can register the job at all, which on Linux takes a systemd user instance. A job
 *   the last save or import could not remove from such a system counts as well. It counts as an unsaved
 *   change, so Save stays enabled to try again, and is left out of [contentEquals].
 * @property schedulerNeedsLingering Whether the registered OS scheduler job stops running while the
 *   user is logged out, as a systemd user timer does on Linux until lingering is enabled for their
 *   account (read-only, queried on load and after a save while the job is registered and switched on,
 *   and `false` while it is not).
 * @property renewalRunRecord Status of the most recent renewal batch run (read-only, queried on load), or `null` when none has run or no backend is available.
 * @property renewalRunInFlight Whether a renewal run is executing right now (read-only, queried on
 *   load). Tells a [RenewalRunRecord.runStartedAt] marker belonging to a live run apart from one a
 *   killed run left behind, so only the latter is reported as interrupted.
 * @property saving Whether a save operation is currently in progress.
 * @property error Error from the last failed operation, or `null`. Emitted as locale-agnostic data;
 *   the UI resolves it to a message via [SettingsError.resolve].
 * @property tlAddError Human-readable error from the last failed trusted list add attempt, or `null`.
 * @property renewalJobAddError Error from the last failed renewal job add attempt, or `null`. Emitted as
 *   locale-agnostic data; the UI resolves it to a message via [RenewalJobAddError.resolve].
 * @property useNativeTitleBar Whether to use the native OS title bar instead of the merged custom toolbar on Linux.
 *   This preference is persisted separately from [GlobalConfig] and requires an application restart to take effect.
 * @property showNativeTitleBarOption Whether the native title bar toggle should be visible in the settings dialog.
 *   Set to `true` only on Linux JVM desktop where the toggle is meaningful.
 */
data class GlobalConfigEditState(
	val defaultHashAlgorithm: HashAlgorithm = HashAlgorithm.SHA256,
	val defaultEncryptionAlgorithm: EncryptionAlgorithm? = null,
	val addSignatureTimestamp: Boolean = false,
	val addArchivalTimestamp: Boolean = false,
	val disabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
	val disabledEncryptionAlgorithms: Set<EncryptionAlgorithm> = emptySet(),
	val timestampEnabled: Boolean = false,
	val timestampUrl: String = "",
	val timestampUsername: String = "",
	val timestampPassword: Sensitive<String> = Sensitive(""),
	val hasStoredPassword: Boolean = false,
	val loadedTimestampServer: TimestampServerConfig? = null,
	val timestampTimeout: String = TimestampServerConfig.DEFAULT_TIMEOUT_MS.toString(),
	val timestampHashAlgorithm: HashAlgorithm = TimestampServerConfig.DEFAULT_HASH_ALGORITHM,
	val ocspTimeout: String = DEFAULTS.ocsp.timeout.toString(),
	val crlTimeout: String = DEFAULTS.crl.timeout.toString(),
	val proxy: ProxyEditState = ProxyEditState(),
	val validationPolicyType: ValidationPolicyType = ValidationPolicyType.DEFAULT_ETSI,
	val customPolicyPath: String = "",
	val checkRevocation: Boolean = true,
	val allowExpiredCertificate: Boolean = false,
	val useEuLotl: Boolean = true,
	val alertIfNotEuLotl: Boolean = false,
	val algorithmConstraints: AlgorithmConstraintsConfig = DEFAULTS.validation.algorithmConstraints,
	val followValidationPolicy: Boolean = false,
	val chosenAlgorithmDates: Map<AlgorithmDateKey, LocalDate?> = emptyMap(),
	val customTrustedLists: List<CustomTrustedListConfig> = emptyList(),
	val trustedCertificates: List<TrustedCertificate> = emptyList(),
	val pendingTrustedCertAdds: List<PendingTrustedCert> = emptyList(),
	val pendingTrustedCertRemovals: Set<String> = emptySet(),
	val trustedCertsAvailable: Boolean = true,
	val trustedCertsReadError: LocalizableText? = null,
	val trustedCertAddError: TrustedCertAddError? = null,
	val customPkcs11Libraries: List<CustomPkcs11Library> = emptyList(),
	val pkcs11ProbeTimeout: String = DEFAULTS.pkcs11ProbeTimeoutSeconds.toString(),
	val trustedListRefreshInterval: String = DEFAULTS.trustedListRefreshIntervalHours.toString(),
	val renewalJobs: List<RenewalJob> = emptyList(),
	val availableProfiles: List<String> = emptyList(),
	val activeProfile: String? = null,
	val schedulerCliPath: String = "",
	val schedulerAutoDetectedPath: String? = null,
	val schedulerHour: String = SCHEDULER_DEFAULTS.runAtHour.toString(),
	val schedulerMinute: String = SCHEDULER_DEFAULTS.runAtMinute.toString(),
	val schedulerLogFile: String = "",
	val stalenessNotificationEnabled: Boolean = SCHEDULER_DEFAULTS.stalenessNotificationEnabled,
	val stalenessThresholdDays: String = SCHEDULER_DEFAULTS.stalenessThresholdDays.toString(),
	val schedulerStatus: SchedulerStatus = SchedulerStatus.NOT_INSTALLED,
	val schedulerSwitchOn: Boolean = false,
	val schedulerInstallPending: Boolean = false,
	val schedulerNeedsLingering: Boolean = false,
	val renewalRunRecord: RenewalRunRecord? = null,
	val renewalRunInFlight: Boolean = false,
	val saving: Boolean = false,
	val error: SettingsError? = null,
	val tlAddError: String? = null,
	val renewalJobAddError: RenewalJobAddError? = null,
	val useNativeTitleBar: Boolean = false,
	val showNativeTitleBarOption: Boolean = false,
) {

	/**
	 * Derive the PAdES [SignatureLevel] from the current checkbox state.
	 *
	 * - Both timestamps → B-LTA
	 * - Signature timestamp only → B-LT
	 * - Neither → B-B
	 */
	val effectiveSignatureLevel: SignatureLevel
		get() = when {
			addArchivalTimestamp -> SignatureLevel.PADES_BASELINE_LTA
			addSignatureTimestamp -> SignatureLevel.PADES_BASELINE_LT
			else -> SignatureLevel.PADES_BASELINE_B
		}

	/**
	 * The executable path that will actually be used for the OS scheduler.
	 *
	 * Prefers [schedulerAutoDetectedPath] when available, falling back to
	 * the manually entered [schedulerCliPath].
	 */
	val effectiveSchedulerExecutablePath: String?
		get() = schedulerAutoDetectedPath ?: schedulerCliPath.trim().ifBlank { null }

	/**
	 * Whether the user can have the next save switch the OS scheduler job on again ([schedulerSwitchOn]): they
	 * switched it off, and the save updates it rather than removes it, as it does without renewal jobs or an
	 * executable path.
	 */
	val canSwitchSchedulerOn: Boolean
		get() = schedulerStatus == SchedulerStatus.SWITCHED_OFF && renewalJobs.isNotEmpty() &&
				effectiveSchedulerExecutablePath != null

	/**
	 * Whether the [pkcs11ProbeTimeout] string represents a valid timeout (1–120 seconds).
	 * Empty strings are treated as valid (defaults are applied on save).
	 */
	val isPkcs11ProbeTimeoutValid: Boolean
		get() = pkcs11ProbeTimeout.isEmpty() || pkcs11ProbeTimeout.toLongOrNull()?.let { it in 1..120 } == true

	/**
	 * Whether the [trustedListRefreshInterval] string represents a valid interval
	 * (a whole number of hours from 1 to [Int.MAX_VALUE]). Empty strings are treated as valid
	 * (the default is applied on save).
	 */
	val isTrustedListRefreshIntervalValid: Boolean
		get() = trustedListRefreshInterval.isEmpty() ||
				trustedListRefreshInterval.toIntOrNull()?.let { it >= 1 } == true

	/**
	 * Whether the [schedulerHour] string represents a valid hour (0–23).
	 * Empty strings are treated as valid (defaults are applied on save).
	 */
	val isSchedulerHourValid: Boolean
		get() = schedulerHour.isEmpty() || schedulerHour.toIntOrNull()?.let { it in 0..23 } == true

	/**
	 * Whether the [schedulerMinute] string represents a valid minute (0–59).
	 * Empty strings are treated as valid (defaults are applied on save).
	 */
	val isSchedulerMinuteValid: Boolean
		get() = schedulerMinute.isEmpty() || schedulerMinute.toIntOrNull()?.let { it in 0..59 } == true

	/**
	 * Whether the [stalenessThresholdDays] string represents a valid threshold (a positive whole
	 * number of days). Empty strings are treated as valid (the default is applied on save).
	 */
	val isStalenessThresholdDaysValid: Boolean
		get() = stalenessThresholdDays.isEmpty() || stalenessThresholdDays.toIntOrNull()?.let { it >= 1 } == true

	/**
	 * Whether any scheduler time field contains an out-of-range value.
	 */
	val hasSchedulerTimeError: Boolean
		get() = !isSchedulerHourValid || !isSchedulerMinuteValid

	/**
	 * Whether the [schedulerLogFile] is blank or an absolute path ([isBlankOrAbsoluteFilePath]). A
	 * scheduled run does not start in a folder the user chooses (on Windows it starts in `System32`), so
	 * a relative log file would not be where the user looks for it, and on Windows the task could not
	 * open it and would never start OmniSign.
	 */
	val isSchedulerLogFileValid: Boolean
		get() = isBlankOrAbsoluteFilePath(schedulerLogFile)

	/**
	 * Whether a save writes a timestamp server: its section is on and names a URL. A save with the
	 * section off, or without a URL, leaves the timestamp server out of the configuration.
	 */
	private val savesTimestampServer: Boolean
		get() = timestampEnabled && timestampUrl.isNotBlank()

	/**
	 * Whether a save stores the [timestampPassword] in the credential store: one was entered, with
	 * the [timestampUsername] its key names ([newPasswordKey]), for a timestamp server the save writes,
	 * whose credential key then names it. A password entered for a timestamp server the save leaves out is
	 * dropped with the rest of its section, as nothing would refer to it.
	 */
	val storesTimestampPassword: Boolean
		get() = savesTimestampServer && timestampPassword.value.isNotEmpty() && timestampUsername.isNotBlank()

	/**
	 * The credential key a save stores a newly entered [timestampPassword] under, which names the
	 * [timestampUsername] and the timestamp server, as [TimestampServerConfig.credentialKeyFor] builds it.
	 */
	val newPasswordKey: String
		get() = TimestampServerConfig.credentialKeyFor(timestampUrl.trim(), timestampUsername)

	/**
	 * The credential key of [loadedTimestampServer] while the form's [timestampUrl] stays on its server, as
	 * [TimestampServerConfig.credentialKeyKeptFor] tells, otherwise `null`, so that a password stored for one
	 * server is never sent to another.
	 */
	private val keptPasswordKey: String?
		get() = loadedTimestampServer?.credentialKeyKeptFor(timestampUrl.trim())

	/**
	 * Whether a save without a new [timestampPassword] keeps using the password stored earlier: one is stored
	 * ([hasStoredPassword]), and the save writes a timestamp server with a username on the server it was stored for.
	 */
	val keepsStoredPassword: Boolean
		get() = hasStoredPassword && savesTimestampServer && timestampUsername.isNotBlank() && keptPasswordKey != null

	/**
	 * Whether a save without a new [timestampPassword] stops using the password stored earlier because the form's
	 * [timestampUrl] names another server than the one it was stored for.
	 */
	val leavesStoredPasswordBehind: Boolean
		get() = hasStoredPassword && savesTimestampServer && timestampUsername.isNotBlank() && keptPasswordKey == null

	/**
	 * The timestamp server a save writes, or `null` when it leaves it out (see [savesTimestampServer]). Its
	 * credential key is [newPasswordKey] when a new [timestampPassword] is entered, as the save stores the password
	 * there, the key of [loadedTimestampServer] while the form stays on its server, also after the user was renamed,
	 * so the password stored earlier is still found, and none without a username or on another server. The key does
	 * not depend on [hasStoredPassword], so a credential store that could not be read when the dialog loaded does not
	 * cost the configuration its key.
	 */
	val savedTimestampServer: TimestampServerConfig?
		get() {
			if (!savesTimestampServer) return null
			val effectiveUsername = timestampUsername.ifBlank { null }
			return TimestampServerConfig(
				url = timestampUrl.trim(),
				username = effectiveUsername,
				credentialKey = when {
					effectiveUsername == null -> null
					timestampPassword.value.isNotEmpty() -> newPasswordKey
					else -> keptPasswordKey
				},
				timeout = timestampTimeout.toIntOrNull() ?: TimestampServerConfig.DEFAULT_TIMEOUT_MS,
				hashAlgorithm = timestampHashAlgorithm,
			)
		}

	/**
	 * The error a save reports for a scheduler field out of its range, or `null` when the OS scheduler
	 * job can be registered as entered: a run time out of range ([hasSchedulerTimeError]), or a log
	 * file that is not an absolute path ([isSchedulerLogFileValid]). An import, which no save checks,
	 * registers no job with such a field and shows this error instead.
	 */
	val schedulerFieldError: SettingsError?
		get() = when {
			hasSchedulerTimeError -> SettingsError.SchedulerTimeInvalid
			!isSchedulerLogFileValid -> SettingsError.SchedulerLogFileNotAbsolute
			else -> null
		}

	/**
	 * The error a save reports for the first field whose value is out of its range, or `null` when
	 * every field can be saved as entered. The scheduler fields come first ([schedulerFieldError]), a
	 * log file that is not an absolute path counting as out of range. The staleness threshold counts
	 * only while its warning is on, as the field is hidden otherwise. A TSA password entered without a
	 * username counts too, while the timestamp server section is on: the credential store keeps the
	 * password under a key that names the username, so a save would otherwise drop it without a word.
	 * The proxy's fields come last ([ProxyEditState.fieldError]).
	 */
	val invalidFieldError: SettingsError?
		get() = schedulerFieldError ?: when {
			!isPkcs11ProbeTimeoutValid -> SettingsError.Pkcs11ProbeTimeoutInvalid
			!isTrustedListRefreshIntervalValid -> SettingsError.TrustedListRefreshIntervalInvalid
			stalenessNotificationEnabled && !isStalenessThresholdDaysValid -> SettingsError.StalenessThresholdInvalid
			timestampEnabled && timestampPassword.value.isNotEmpty() && timestampUsername.isBlank() ->
				SettingsError.TsaPasswordNeedsUsername
			else -> proxy.fieldError
		}

	/**
	 * Compare only the persistable content fields of two states, ignoring
	 * transient UI properties like [saving], [error], and [tlAddError].
	 *
	 * The levels and dates for expired algorithms are compared as a save leaves them, so a date that was
	 * changed and then changed back is no change.
	 */
	fun contentEquals(other: GlobalConfigEditState): Boolean =
		defaultHashAlgorithm == other.defaultHashAlgorithm &&
				defaultEncryptionAlgorithm == other.defaultEncryptionAlgorithm &&
				addSignatureTimestamp == other.addSignatureTimestamp &&
				addArchivalTimestamp == other.addArchivalTimestamp &&
				disabledHashAlgorithms == other.disabledHashAlgorithms &&
				disabledEncryptionAlgorithms == other.disabledEncryptionAlgorithms &&
				timestampEnabled == other.timestampEnabled &&
				timestampUrl == other.timestampUrl &&
				timestampUsername == other.timestampUsername &&
				timestampPassword == other.timestampPassword &&
				hasStoredPassword == other.hasStoredPassword &&
				timestampTimeout == other.timestampTimeout &&
				timestampHashAlgorithm == other.timestampHashAlgorithm &&
				ocspTimeout == other.ocspTimeout &&
				crlTimeout == other.crlTimeout &&
				proxy == other.proxy &&
				validationPolicyType == other.validationPolicyType &&
				customPolicyPath == other.customPolicyPath &&
				checkRevocation == other.checkRevocation &&
				allowExpiredCertificate == other.allowExpiredCertificate &&
				useEuLotl == other.useEuLotl &&
				alertIfNotEuLotl == other.alertIfNotEuLotl &&
				pendingAlgorithmConstraints == other.pendingAlgorithmConstraints &&
				customTrustedLists == other.customTrustedLists &&
				pendingTrustedCertAdds == other.pendingTrustedCertAdds &&
				pendingTrustedCertRemovals == other.pendingTrustedCertRemovals &&
				customPkcs11Libraries == other.customPkcs11Libraries &&
				pkcs11ProbeTimeout == other.pkcs11ProbeTimeout &&
				trustedListRefreshInterval == other.trustedListRefreshInterval &&
				renewalJobs == other.renewalJobs &&
				schedulerCliPath == other.schedulerCliPath &&
				schedulerHour == other.schedulerHour &&
				schedulerMinute == other.schedulerMinute &&
				schedulerLogFile == other.schedulerLogFile &&
				schedulerSwitchOn == other.schedulerSwitchOn &&
				stalenessNotificationEnabled == other.stalenessNotificationEnabled &&
				stalenessThresholdDays == other.stalenessThresholdDays &&
				useNativeTitleBar == other.useNativeTitleBar

	/** The fields of the timestamp server section, as the profile editor has them too. */
	private val timestampServerFields: TimestampServerFields
		get() = TimestampServerFields(
			enabled = timestampEnabled,
			url = timestampUrl,
			username = timestampUsername,
			password = timestampPassword,
			loaded = loadedTimestampServer,
			timeout = timestampTimeout,
			hashAlgorithm = timestampHashAlgorithm,
		)

	/**
	 * This form as it is to be saved over [stored], the form that the configuration as it is stored by then would
	 * show: with every setting the user changed since the form was [loaded] as it is here, and every other one as it
	 * is stored, so that what the CLI or an import changed while the dialog was open stays.
	 *
	 * Of the disabled algorithms only those the user added or removed count as changed ([setToSave]), and of the
	 * trusted lists, the PKCS#11 libraries and the renewal jobs those with the names the user added, changed or
	 * removed ([namedToSave]). Fields that make sense only together are one setting: the two timestamp checkboxes,
	 * the validation policy and its file, the hour and the minute of the daily run, the timestamp server with its
	 * login ([TimestampServerFields.putOnto]) and the proxy with its own ([ProxyEditState.putOnto]). The levels and
	 * dates for expired algorithms are the stored ones, over which [savedAlgorithmConstraints] puts what the user
	 * asked for.
	 *
	 * What no configuration holds stays as it is in this form: the staged certificates, the request to switch the OS
	 * scheduler job on, the title bar, and whether passwords are stored ([hasStoredPassword]), which has to be asked
	 * again when the timestamp server is now another one than the form was loaded with.
	 *
	 * @param stored The form of the configuration as it is stored when this form is saved.
	 * @param loaded This form as it was loaded, or as its last save left it.
	 */
	fun putOnto(stored: GlobalConfigEditState, loaded: GlobalConfigEditState): GlobalConfigEditState {
		/** The value to save of one [setting], or of several that are one setting together. */
		fun <T> value(setting: (GlobalConfigEditState) -> T): T =
			valueToSave(setting(this), setting(loaded), setting(stored))

		val (signatureTimestamp, archivalTimestamp) = value { it.addSignatureTimestamp to it.addArchivalTimestamp }
		val (policyType, policyPath) = value { it.validationPolicyType to it.customPolicyPath }
		val (hour, minute) = value { it.schedulerHour to it.schedulerMinute }
		val server = timestampServerFields.putOnto(stored.timestampServerFields, loaded.timestampServerFields)
		return copy(
			defaultHashAlgorithm = value { it.defaultHashAlgorithm },
			defaultEncryptionAlgorithm = value { it.defaultEncryptionAlgorithm },
			addSignatureTimestamp = signatureTimestamp,
			addArchivalTimestamp = archivalTimestamp,
			disabledHashAlgorithms =
				setToSave(disabledHashAlgorithms, loaded.disabledHashAlgorithms, stored.disabledHashAlgorithms),
			disabledEncryptionAlgorithms = setToSave(
				disabledEncryptionAlgorithms,
				loaded.disabledEncryptionAlgorithms,
				stored.disabledEncryptionAlgorithms,
			),
			timestampEnabled = server.enabled,
			timestampUrl = server.url,
			timestampUsername = server.username,
			timestampPassword = server.password,
			loadedTimestampServer = server.loaded,
			timestampTimeout = server.timeout,
			timestampHashAlgorithm = server.hashAlgorithm,
			ocspTimeout = value { it.ocspTimeout },
			crlTimeout = value { it.crlTimeout },
			proxy = proxy.putOnto(stored.proxy, loaded.proxy),
			validationPolicyType = policyType,
			customPolicyPath = policyPath,
			checkRevocation = value { it.checkRevocation },
			allowExpiredCertificate = value { it.allowExpiredCertificate },
			useEuLotl = value { it.useEuLotl },
			alertIfNotEuLotl = value { it.alertIfNotEuLotl },
			algorithmConstraints = stored.algorithmConstraints,
			customTrustedLists = namedToSave(
				customTrustedLists, loaded.customTrustedLists, stored.customTrustedLists,
			) { it.name },
			customPkcs11Libraries = namedToSave(
				customPkcs11Libraries, loaded.customPkcs11Libraries, stored.customPkcs11Libraries,
			) { it.name },
			pkcs11ProbeTimeout = value { it.pkcs11ProbeTimeout },
			trustedListRefreshInterval = value { it.trustedListRefreshInterval },
			renewalJobs = namedToSave(renewalJobs, loaded.renewalJobs, stored.renewalJobs) { it.name },
			availableProfiles = stored.availableProfiles,
			activeProfile = stored.activeProfile,
			schedulerCliPath = value { it.schedulerCliPath },
			schedulerHour = hour,
			schedulerMinute = minute,
			schedulerLogFile = value { it.schedulerLogFile },
			stalenessNotificationEnabled = value { it.stalenessNotificationEnabled },
			stalenessThresholdDays = value { it.stalenessThresholdDays },
		)
	}

	/**
	 * Apply every setting of this form to [app], the whole stored configuration: the global ones
	 * ([appliedTo]), the renewal jobs, each under its name, and the settings of the OS scheduler, with
	 * [effectiveSchedulerExecutablePath] as the program it starts. A form that was open while [app] could change
	 * goes through [putOnto] first.
	 */
	fun appliedTo(app: AppConfig): AppConfig = app.copy(
		global = appliedTo(app.global),
		renewalJobs = renewalJobs.associateBy { it.name },
		schedulerConfig = SchedulerConfig(
			cliExecutablePath = effectiveSchedulerExecutablePath,
			runAtHour = savedRunHour,
			runAtMinute = savedRunMinute,
			logFilePath = savedSchedulerLogFile,
			stalenessNotificationEnabled = stalenessNotificationEnabled,
			stalenessThresholdDays = stalenessThresholdDays.toIntOrNull()?.coerceAtLeast(1)
				?: SCHEDULER_DEFAULTS.stalenessThresholdDays,
		),
	)

	/** The hour the daily job runs at, as a save writes it. */
	val savedRunHour: Int
		get() = schedulerHour.toIntOrNull()?.coerceIn(0, 23) ?: SCHEDULER_DEFAULTS.runAtHour

	/** The minute the daily job runs at, as a save writes it. */
	val savedRunMinute: Int
		get() = schedulerMinute.toIntOrNull()?.coerceIn(0, 59) ?: SCHEDULER_DEFAULTS.runAtMinute

	/** The log file of the daily job, as a save writes it, or `null` for none. */
	val savedSchedulerLogFile: String?
		get() = schedulerLogFile.trim().ifBlank { null }

	/**
	 * Apply the settings this dialog edits to [base], the global configuration as it is saved,
	 * and return the result. Every field of the form is written, so a form that was open while [base]
	 * could change goes through [putOnto] first.
	 *
	 * Everything the dialog does not edit is kept from [base], so a save does not erase what the
	 * CLI or an import set there: the trusted certificate references, and the algorithm expiration
	 * levels and dates, of which only [followValidationPolicy] and [chosenAlgorithmDates] change any
	 * ([savedAlgorithmConstraints]).
	 *
	 * A default signature level the two timestamp checkboxes cannot express, B-T, is kept the same
	 * way: it shows as the signature timestamp ticked, as B-LT does, and is kept unless the boxes are
	 * changed. The timestamp server is [savedTimestampServer], whose credential key comes from the form
	 * and [loadedTimestampServer] rather than from [base], so that a key the CLI saved while the dialog was open
	 * cannot pair a username from the form with a password stored for another.
	 *
	 * The proxy is [ProxyEditState.saved], whose credential key comes from the form in the same way.
	 *
	 * The [timestampPassword] is intentionally **not** included in the returned config
	 * because passwords are persisted separately through the OS credential store.
	 */
	fun appliedTo(base: GlobalConfig): GlobalConfig {
		return base.copy(
			defaultHashAlgorithm = defaultHashAlgorithm,
			defaultEncryptionAlgorithm = defaultEncryptionAlgorithm,
			defaultSignatureLevel = if (effectiveSignatureLevel == checkboxLevel(base.defaultSignatureLevel)) {
				base.defaultSignatureLevel
			} else {
				effectiveSignatureLevel
			},
			disabledHashAlgorithms = disabledHashAlgorithms,
			disabledEncryptionAlgorithms = disabledEncryptionAlgorithms,
			timestampServer = savedTimestampServer,
			ocsp = base.ocsp.copy(timeout = ocspTimeout.toIntOrNull() ?: DEFAULTS.ocsp.timeout),
			crl = base.crl.copy(timeout = crlTimeout.toIntOrNull() ?: DEFAULTS.crl.timeout),
			proxy = proxy.saved,
			validation = base.validation.copy(
				policyType = validationPolicyType,
				customPolicyPath = customPolicyPath.ifBlank { null },
				checkRevocation = checkRevocation,
				allowExpiredCertificate = allowExpiredCertificate,
				useEuLotl = useEuLotl,
				alertIfNotEuLotl = alertIfNotEuLotl,
				customTrustedLists = customTrustedLists,
				algorithmConstraints = savedAlgorithmConstraints(base.validation.algorithmConstraints),
			),
			customPkcs11Libraries = customPkcs11Libraries,
			pkcs11ProbeTimeoutSeconds = (pkcs11ProbeTimeout.toLongOrNull() ?: DEFAULTS.pkcs11ProbeTimeoutSeconds)
				.coerceIn(1, 120),
			trustedListRefreshIntervalHours = (trustedListRefreshInterval.toLongOrNull()
				?: DEFAULTS.trustedListRefreshIntervalHours).coerceAtLeast(1),
		)
	}

	/**
	 * The levels and dates for expired algorithms that a save writes where the configuration holds [stored]: those
	 * themselves, or, with [followValidationPolicy], none, so that the validation policy's own apply, and in either
	 * case the [chosenAlgorithmDates] over them. Everything else [stored] holds is kept, and a date keeps the spelling
	 * its key has there.
	 */
	fun savedAlgorithmConstraints(stored: AlgorithmConstraintsConfig): AlgorithmConstraintsConfig {
		val kept = if (followValidationPolicy) {
			stored.copy(
				expirationLevel = null,
				expirationLevelAfterUpdate = null,
				expirationDateOverrides = emptyMap(),
			)
		} else {
			stored
		}
		val (replaced, others) = kept.expirationDateOverrides.entries
			.partition { AlgorithmDateKey.parse(it.key) in chosenAlgorithmDates }
		val chosen = chosenAlgorithmDates.mapNotNull { (key, date) ->
			val text = replaced.firstOrNull { AlgorithmDateKey.parse(it.key) == key }?.key ?: key.text
			date?.let { text to it.toString() }
		}
		return kept.copy(expirationDateOverrides = others.associate { it.toPair() } + chosen)
	}

	/** The levels and dates for expired algorithms as the next save leaves them, going by those that were loaded. */
	val pendingAlgorithmConstraints: AlgorithmConstraintsConfig
		get() = savedAlgorithmConstraints(algorithmConstraints)

	/**
	 * This form with [date] chosen for [algorithm]. The date the validation policy gives it is not written into the
	 * settings: the algorithm follows the policy again instead ([followingValidationPolicyFor]).
	 */
	fun withAlgorithmDate(algorithm: ExpiringAlgorithm, date: LocalDate): GlobalConfigEditState =
		if (date == algorithm.date) {
			followingValidationPolicyFor(algorithm)
		} else {
			copy(chosenAlgorithmDates = chosenAlgorithmDates + (algorithm.key to date))
		}

	/**
	 * This form with [algorithm] following the validation policy again, whichever one that is by then: the date the
	 * settings hold for it, stored or chosen since, is removed with the next save. Everything else stays.
	 */
	fun followingValidationPolicyFor(algorithm: ExpiringAlgorithm): GlobalConfigEditState =
		copy(chosenAlgorithmDates = chosenAlgorithmDates + (algorithm.key to null))

	/**
	 * This form with every algorithm following the validation policy: the levels and dates that are stored are removed
	 * with the next save, and those chosen so far are dropped. A date chosen after that is saved again.
	 */
	fun followingValidationPolicy(): GlobalConfigEditState =
		copy(followValidationPolicy = true, chosenAlgorithmDates = emptyMap())

	/**
	 * This form after a save of [saved], the form as it was when the save started: it holds the levels and dates for
	 * expired algorithms the save left, and of what the user asked for only what they changed while it ran.
	 *
	 * A request to follow the validation policy made meanwhile shows in the dates the save wrote that are no longer
	 * chosen, also where [saved] held such a request already. It takes back the dates the save wrote, so those chosen
	 * since are then kept whether the save wrote them too or not.
	 */
	fun withAlgorithmConstraintsSavedAs(saved: GlobalConfigEditState): GlobalConfigEditState {
		val follow = followValidationPolicy &&
			(!saved.followValidationPolicy || saved.chosenAlgorithmDates.keys.any { it !in chosenAlgorithmDates })
		return copy(
			algorithmConstraints = saved.pendingAlgorithmConstraints,
			followValidationPolicy = follow,
			chosenAlgorithmDates = chosenAlgorithmDates.filter { (key, date) ->
				follow || key !in saved.chosenAlgorithmDates || date != saved.chosenAlgorithmDates[key]
			},
		)
	}

	companion object {

		/** A global configuration that sets nothing, whose values the edit state's defaults and save fallbacks take. */
		private val DEFAULTS = GlobalConfig()

		/** Scheduler settings that set nothing, whose values the edit state's scheduler defaults take. */
		private val SCHEDULER_DEFAULTS = SchedulerConfig()

		/**
		 * The level the two timestamp checkboxes show for [level], as [from] sets them: B-B and B-LTA
		 * as themselves, and B-T and B-LT as B-LT, with only the signature timestamp ticked.
		 */
		private fun checkboxLevel(level: SignatureLevel): SignatureLevel = when (level) {
			SignatureLevel.PADES_BASELINE_B -> SignatureLevel.PADES_BASELINE_B
			SignatureLevel.PADES_BASELINE_T, SignatureLevel.PADES_BASELINE_LT -> SignatureLevel.PADES_BASELINE_LT
			SignatureLevel.PADES_BASELINE_LTA -> SignatureLevel.PADES_BASELINE_LTA
		}

		/**
		 * Build a [GlobalConfigEditState] from an existing [GlobalConfig].
		 *
		 * @param config The source global configuration.
		 * @param hasStoredPassword Whether a TSA password is already persisted in the credential store.
		 * @param hasStoredProxyPassword Whether a proxy password is stored under the key of the config's proxy.
		 * @param renewalJobs Current renewal jobs from [cz.pizavo.omnisign.domain.model.config.AppConfig.renewalJobs].
		 * @param availableProfiles Profile names available for the renewal job profile dropdown.
		 * @param activeProfile The currently active profile name, or `null` if none is active.
		 * @param schedulerConfig Persisted scheduler settings.
		 * @param schedulerStatus Whether the OS scheduler job is currently registered, and whether it is switched off.
		 * @param schedulerAutoDetectedPath Auto-detected executable path, or `null` when unavailable.
		 * @param trustedCertificates Global-scope certificates currently in the app-managed trust store.
		 * @return A new edit state pre-populated with the config's values.
		 */
		fun from(
			config: GlobalConfig,
			hasStoredPassword: Boolean = false,
			hasStoredProxyPassword: Boolean = false,
			renewalJobs: Map<String, RenewalJob> = emptyMap(),
			availableProfiles: List<String> = emptyList(),
			activeProfile: String? = null,
			schedulerConfig: SchedulerConfig = SchedulerConfig(),
			schedulerStatus: SchedulerStatus = SchedulerStatus.NOT_INSTALLED,
			schedulerAutoDetectedPath: String? = null,
			trustedCertificates: List<TrustedCertificate> = emptyList(),
		): GlobalConfigEditState {
			val level = config.defaultSignatureLevel
			return GlobalConfigEditState(
				defaultHashAlgorithm = config.defaultHashAlgorithm,
				defaultEncryptionAlgorithm = config.defaultEncryptionAlgorithm,
				addSignatureTimestamp = level != SignatureLevel.PADES_BASELINE_B,
				addArchivalTimestamp = level == SignatureLevel.PADES_BASELINE_LTA,
				disabledHashAlgorithms = config.disabledHashAlgorithms,
				disabledEncryptionAlgorithms = config.disabledEncryptionAlgorithms,
				timestampEnabled = config.timestampServer != null,
				timestampUrl = config.timestampServer?.url.orEmpty(),
				timestampUsername = config.timestampServer?.username.orEmpty(),
				timestampPassword = Sensitive(""),
				hasStoredPassword = hasStoredPassword,
				loadedTimestampServer = config.timestampServer,
				timestampTimeout = (config.timestampServer?.timeout ?: TimestampServerConfig.DEFAULT_TIMEOUT_MS).toString(),
				timestampHashAlgorithm = config.timestampServer?.hashAlgorithm
					?: TimestampServerConfig.DEFAULT_HASH_ALGORITHM,
				ocspTimeout = config.ocsp.timeout.toString(),
				crlTimeout = config.crl.timeout.toString(),
				proxy = ProxyEditState.from(config.proxy, hasStoredProxyPassword),
				validationPolicyType = config.validation.policyType ?: ValidationPolicyType.DEFAULT_ETSI,
				customPolicyPath = config.validation.customPolicyPath.orEmpty(),
				checkRevocation = config.validation.checkRevocation ?: true,
				allowExpiredCertificate = config.validation.allowExpiredCertificate ?: false,
				useEuLotl = config.validation.useEuLotl ?: true,
				alertIfNotEuLotl = config.validation.alertIfNotEuLotl ?: false,
				algorithmConstraints = config.validation.algorithmConstraints,
				customTrustedLists = config.validation.customTrustedLists,
				trustedCertificates = trustedCertificates,
				customPkcs11Libraries = config.customPkcs11Libraries,
				pkcs11ProbeTimeout = config.pkcs11ProbeTimeoutSeconds.toString(),
				trustedListRefreshInterval = config.trustedListRefreshIntervalHours.toString(),
				renewalJobs = renewalJobs.values.toList(),
				availableProfiles = availableProfiles,
				activeProfile = activeProfile,
				schedulerCliPath = schedulerConfig.cliExecutablePath.orEmpty(),
				schedulerAutoDetectedPath = schedulerAutoDetectedPath,
				schedulerHour = schedulerConfig.runAtHour.toString(),
				schedulerMinute = schedulerConfig.runAtMinute.toString(),
				schedulerLogFile = schedulerConfig.logFilePath.orEmpty(),
				stalenessNotificationEnabled = schedulerConfig.stalenessNotificationEnabled,
				stalenessThresholdDays = schedulerConfig.stalenessThresholdDays.toString(),
				schedulerStatus = schedulerStatus,
			)
		}
	}
}

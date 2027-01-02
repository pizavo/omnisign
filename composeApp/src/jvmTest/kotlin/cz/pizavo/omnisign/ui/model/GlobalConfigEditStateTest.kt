package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.time.Instant

/**
 * Unit tests for [GlobalConfigEditState] computed properties and mapping, including what a save
 * keeps of the configuration it is applied to. A save keeps the levels and dates for expired algorithms
 * as the configuration holds them, unless the user chose to follow the validation policy, and then
 * removes just those.
 */
class GlobalConfigEditStateTest : FunSpec({

	test("effectiveSignatureLevel returns B-B when neither checkbox is checked") {
		val state = GlobalConfigEditState(addSignatureTimestamp = false, addArchivalTimestamp = false)
		state.effectiveSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
	}

	test("effectiveSignatureLevel returns B-LT when only signature timestamp is checked") {
		val state = GlobalConfigEditState(addSignatureTimestamp = true, addArchivalTimestamp = false)
		state.effectiveSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LT
	}

	test("effectiveSignatureLevel returns B-LTA when both checkboxes are checked") {
		val state = GlobalConfigEditState(addSignatureTimestamp = true, addArchivalTimestamp = true)
		state.effectiveSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}

	test("appliedTo maps effectiveSignatureLevel to defaultSignatureLevel") {
		val state = GlobalConfigEditState(addSignatureTimestamp = true, addArchivalTimestamp = true)
		state.appliedTo(GlobalConfig()).defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}

	test("from derives addSignatureTimestamp from B-LT level") {
		val config = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LT)
		val state = GlobalConfigEditState.from(config)
		state.addSignatureTimestamp shouldBe true
		state.addArchivalTimestamp shouldBe false
	}

	test("from derives both timestamps from B-LTA level") {
		val config = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA)
		val state = GlobalConfigEditState.from(config)
		state.addSignatureTimestamp shouldBe true
		state.addArchivalTimestamp shouldBe true
	}

	test("from derives neither timestamp from B-B level") {
		val config = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B)
		val state = GlobalConfigEditState.from(config)
		state.addSignatureTimestamp shouldBe false
		state.addArchivalTimestamp shouldBe false
	}

	test("contentEquals detects change in addSignatureTimestamp") {
		val a = GlobalConfigEditState(addSignatureTimestamp = false)
		val b = GlobalConfigEditState(addSignatureTimestamp = true)
		a.contentEquals(b) shouldBe false
	}

	test("asking for the scheduler to be switched on is a change to save, its status is not") {
		val state = GlobalConfigEditState()
		state.contentEquals(state.copy(schedulerSwitchOn = true)) shouldBe false
		state.contentEquals(state.copy(schedulerStatus = SchedulerStatus.SWITCHED_OFF)) shouldBe true
	}

	test("contentEquals ignores transient fields") {
		val a = GlobalConfigEditState(saving = false, error = null)
		val b = GlobalConfigEditState(saving = true, error = SettingsError.Domain(LocalizableText.Literal("fail")))
		a.contentEquals(b) shouldBe true
	}

	test("round-trip from and appliedTo preserves B-LT level") {
		val original = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LT)
		val state = GlobalConfigEditState.from(original)
		state.appliedTo(original).defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LT
	}

	test("round-trip from and appliedTo keeps a B-T level, which the checkboxes show as the signature timestamp") {
		val original = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T)
		val state = GlobalConfigEditState.from(original)

		state.addSignatureTimestamp shouldBe true
		state.addArchivalTimestamp shouldBe false
		state.appliedTo(original).defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_T
	}

	test("a B-T level that is unticked and ticked again before the save is kept") {
		val original = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T)
		val state = GlobalConfigEditState.from(original)
			.copy(addSignatureTimestamp = false)
			.copy(addSignatureTimestamp = true)

		state.appliedTo(original).defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_T
	}

	test("the timestamp hash algorithm is loaded from the timestamp server and saved back with it") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", hashAlgorithm = HashAlgorithm.SHA384),
		)

		val state = GlobalConfigEditState.from(base)
		state.timestampHashAlgorithm shouldBe HashAlgorithm.SHA384
		state.appliedTo(base).timestampServer?.hashAlgorithm shouldBe HashAlgorithm.SHA384
		state.copy(timestampHashAlgorithm = HashAlgorithm.SHA256).appliedTo(base)
			.timestampServer?.hashAlgorithm shouldBe HashAlgorithm.SHA256
		state.contentEquals(state.copy(timestampHashAlgorithm = HashAlgorithm.SHA256)) shouldBe false
	}

	test("a configuration without a timestamp server shows the default timestamp hash algorithm") {
		GlobalConfigEditState.from(GlobalConfig()).timestampHashAlgorithm shouldBe
				TimestampServerConfig.DEFAULT_HASH_ALGORITHM
	}

	test("the TSA timeout is loaded from the timestamp server and saved back with it, a blank one as the default") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(url = "https://tsa.example.com", timeout = 5000),
		)

		val state = GlobalConfigEditState.from(base)
		state.timestampTimeout shouldBe "5000"
		state.appliedTo(base).timestampServer?.timeout shouldBe 5000
		state.copy(timestampTimeout = "").appliedTo(base).timestampServer?.timeout shouldBe
				TimestampServerConfig.DEFAULT_TIMEOUT_MS
	}

	test("appliedTo saves the level the checkboxes show once they are changed") {
		val bt = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T)
		val lt = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LT)
		val lta = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA)

		GlobalConfigEditState.from(bt).copy(addSignatureTimestamp = false).appliedTo(bt)
			.defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
		GlobalConfigEditState.from(bt).copy(addArchivalTimestamp = true).appliedTo(bt)
			.defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
		GlobalConfigEditState.from(lt).copy(addSignatureTimestamp = false).appliedTo(lt)
			.defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
		GlobalConfigEditState.from(lta).copy(addArchivalTimestamp = false).appliedTo(lta)
			.defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LT
		GlobalConfigEditState.from(lta).copy(addSignatureTimestamp = false, addArchivalTimestamp = false)
			.appliedTo(lta).defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
	}

	test("appliedTo keeps the stored password's key without a new password while the URL stays on its server") {
		val key = "b@https://tsa.example.com/tsr"
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com/tsr", username = "b", credentialKey = key,
			),
		)
		val stored = GlobalConfigEditState.from(base, hasStoredPassword = true)

		listOf(
			stored,
			stored.copy(timestampUsername = "c"),
			stored.copy(timestampUrl = "https://TSA.example.com:443/other"),
			GlobalConfigEditState.from(base, hasStoredPassword = false),
		).forEach { form ->
			form.appliedTo(base).timestampServer?.credentialKey shouldBe key
		}
	}

	test("appliedTo names no key once the URL moves to another server without a new password") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "b", credentialKey = "k",
			),
		)

		GlobalConfigEditState.from(base, hasStoredPassword = true).copy(timestampUrl = "https://other.example.com")
			.appliedTo(base).timestampServer?.credentialKey.shouldBeNull()
	}

	test("appliedTo names the new password's key, the username at the URL, when a new password is entered") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "b", credentialKey = "k",
			),
		)
		val state = GlobalConfigEditState.from(base, hasStoredPassword = true).copy(
			timestampUrl = " https://other.example.com/tsr ",
			timestampUsername = "c",
			timestampPassword = Sensitive("secret"),
		)

		state.newPasswordKey shouldBe "c@https://other.example.com/tsr"
		state.appliedTo(base).timestampServer?.credentialKey shouldBe "c@https://other.example.com/tsr"
	}

	test("appliedTo keeps the key of the timestamp server the settings were loaded with, not of the one saved over") {
		val loaded = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "u", credentialKey = "a",
			),
		)
		val current = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "u", credentialKey = "b",
			),
		)

		GlobalConfigEditState.from(loaded, hasStoredPassword = true).appliedTo(current)
			.timestampServer?.credentialKey shouldBe "a"
	}

	test("appliedTo names no credential key without a username, a password entered or not") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "u", credentialKey = "k",
			),
		)
		val unnamed = GlobalConfigEditState.from(base, hasStoredPassword = true).copy(timestampUsername = " ")

		listOf(unnamed, unnamed.copy(timestampPassword = Sensitive("secret"))).forEach { form ->
			form.appliedTo(base).timestampServer?.credentialKey.shouldBeNull()
		}
	}

	test("keepsStoredPassword and leavesStoredPasswordBehind tell whether the stored password goes with the save") {
		val base = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example.com", username = "u", credentialKey = "k",
			),
		)
		val stored = GlobalConfigEditState.from(base, hasStoredPassword = true)
		val moved = stored.copy(timestampUrl = "https://other.example.com")

		stored.keepsStoredPassword shouldBe true
		stored.leavesStoredPasswordBehind shouldBe false
		moved.keepsStoredPassword shouldBe false
		moved.leavesStoredPasswordBehind shouldBe true
		listOf(
			GlobalConfigEditState.from(base, hasStoredPassword = false),
			moved.copy(timestampUsername = " "),
			moved.copy(timestampEnabled = false),
			moved.copy(timestampUrl = " "),
		).forEach { form ->
			form.keepsStoredPassword shouldBe false
			form.leavesStoredPasswordBehind shouldBe false
		}
	}

	test("storesTimestampPassword holds only for a password with a username, for a timestamp server the save writes") {
		val entered = GlobalConfigEditState(
			timestampEnabled = true,
			timestampUrl = "https://tsa.example.com",
			timestampUsername = "u",
			timestampPassword = Sensitive("secret"),
		)

		entered.storesTimestampPassword shouldBe true
		entered.copy(timestampPassword = Sensitive("")).storesTimestampPassword shouldBe false
		entered.copy(timestampUsername = " ").storesTimestampPassword shouldBe false
		entered.copy(timestampEnabled = false).storesTimestampPassword shouldBe false
		entered.copy(timestampUrl = " ").storesTimestampPassword shouldBe false
	}

	test("contentEquals detects change in useNativeTitleBar") {
		val a = GlobalConfigEditState(useNativeTitleBar = false)
		val b = GlobalConfigEditState(useNativeTitleBar = true)
		a.contentEquals(b) shouldBe false
	}

	test("contentEquals ignores showNativeTitleBarOption as transient") {
		val a = GlobalConfigEditState(showNativeTitleBarOption = false)
		val b = GlobalConfigEditState(showNativeTitleBarOption = true)
		a.contentEquals(b) shouldBe true
	}

	test("contentEquals returns true when useNativeTitleBar matches") {
		val a = GlobalConfigEditState(useNativeTitleBar = true)
		val b = GlobalConfigEditState(useNativeTitleBar = true)
		a.contentEquals(b) shouldBe true
	}

	test("default useNativeTitleBar is false") {
		GlobalConfigEditState().useNativeTitleBar shouldBe false
	}

	test("default showNativeTitleBarOption is false") {
		GlobalConfigEditState().showNativeTitleBarOption shouldBe false
	}

	test("round-trip from and appliedTo preserves trustedListRefreshIntervalHours") {
		val original = GlobalConfig(trustedListRefreshIntervalHours = 48)
		val state = GlobalConfigEditState.from(original)
		state.trustedListRefreshInterval shouldBe "48"
		state.appliedTo(original).trustedListRefreshIntervalHours shouldBe 48L
	}

	test("from shows the built-in validation defaults for settings the global configuration leaves unset") {
		val state = GlobalConfigEditState.from(GlobalConfig(validation = ValidationConfig()))

		state.validationPolicyType shouldBe ValidationPolicyType.DEFAULT_ETSI
		state.checkRevocation shouldBe true
		state.useEuLotl shouldBe true
	}

	test("round-trip from and appliedTo preserves validation settings that differ from the defaults") {
		val original = GlobalConfig(
			validation = ValidationConfig(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				checkRevocation = false,
				useEuLotl = false,
			),
		)

		val validation = GlobalConfigEditState.from(original).appliedTo(original).validation

		validation.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
		validation.checkRevocation shouldBe false
		validation.useEuLotl shouldBe false
	}

	test("appliedTo clamps a sub-hour trusted-list interval up to 1") {
		val state = GlobalConfigEditState(trustedListRefreshInterval = "0")
		state.appliedTo(GlobalConfig()).trustedListRefreshIntervalHours shouldBe 1L
	}

	test("appliedTo falls back to 4h when the interval string is blank") {
		val state = GlobalConfigEditState(trustedListRefreshInterval = "")
		state.appliedTo(GlobalConfig()).trustedListRefreshIntervalHours shouldBe 4L
	}

	test("round-trip from and appliedTo preserves pkcs11ProbeTimeoutSeconds") {
		val original = GlobalConfig(pkcs11ProbeTimeoutSeconds = 60)
		val state = GlobalConfigEditState.from(original)
		state.pkcs11ProbeTimeout shouldBe "60"
		state.appliedTo(original).pkcs11ProbeTimeoutSeconds shouldBe 60L
	}

	test("appliedTo clamps the probe timeout into the 1..120 range") {
		GlobalConfigEditState(pkcs11ProbeTimeout = "0").appliedTo(GlobalConfig()).pkcs11ProbeTimeoutSeconds shouldBe 1L
		GlobalConfigEditState(pkcs11ProbeTimeout = "999").appliedTo(GlobalConfig())
			.pkcs11ProbeTimeoutSeconds shouldBe 120L
	}

	test("appliedTo falls back to 30s when the probe timeout string is blank") {
		val state = GlobalConfigEditState(pkcs11ProbeTimeout = "")
		state.appliedTo(GlobalConfig()).pkcs11ProbeTimeoutSeconds shouldBe 30L
	}

	test("contentEquals detects change in trustedListRefreshInterval") {
		val a = GlobalConfigEditState(trustedListRefreshInterval = "24")
		val b = GlobalConfigEditState(trustedListRefreshInterval = "12")
		a.contentEquals(b) shouldBe false
	}

	test("isTrustedListRefreshIntervalValid accepts blank and 1 to Int.MAX_VALUE hours, rejects zero and more") {
		GlobalConfigEditState(trustedListRefreshInterval = "").isTrustedListRefreshIntervalValid shouldBe true
		GlobalConfigEditState(trustedListRefreshInterval = "1").isTrustedListRefreshIntervalValid shouldBe true
		GlobalConfigEditState(trustedListRefreshInterval = Int.MAX_VALUE.toString())
			.isTrustedListRefreshIntervalValid shouldBe true
		GlobalConfigEditState(trustedListRefreshInterval = "0").isTrustedListRefreshIntervalValid shouldBe false
		GlobalConfigEditState(trustedListRefreshInterval = "2147483648").isTrustedListRefreshIntervalValid shouldBe false
		GlobalConfigEditState(trustedListRefreshInterval = "3000000000000").isTrustedListRefreshIntervalValid shouldBe false
	}

	test("from populates the trusted certificate baseline") {
		val cert = TrustedCertificate(
			fingerprint = "sha256-aa",
			subjectDN = "CN=ca",
			notBefore = Instant.parse("2024-01-01T00:00:00Z"),
			notAfter = Instant.parse("2030-01-01T00:00:00Z"),
			type = TrustedCertificateType.CA,
		)
		val state = GlobalConfigEditState.from(GlobalConfig(), trustedCertificates = listOf(cert))
		state.trustedCertificates shouldHaveSize 1
	}

	test("contentEquals detects a staged certificate addition") {
		val a = GlobalConfigEditState()
		val b = GlobalConfigEditState(
			pendingTrustedCertAdds = listOf(
				PendingTrustedCert(
					source = "ca.pem",
					type = TrustedCertificateType.CA,
					bytes = byteArrayOf(1),
					fingerprint = "sha256-ca",
					subjectDN = "CN=ca",
					notAfter = Instant.parse("2030-01-01T00:00:00Z"),
				),
			),
		)
		a.contentEquals(b) shouldBe false
	}

	test("contentEquals detects a staged certificate removal") {
		val a = GlobalConfigEditState()
		val b = GlobalConfigEditState(pendingTrustedCertRemovals = setOf("sha256-aa"))
		a.contentEquals(b) shouldBe false
	}

	test("contentEquals ignores the trusted certificate baseline") {
		val cert = TrustedCertificate(
			fingerprint = "sha256-aa",
			subjectDN = "CN=ca",
			notBefore = Instant.parse("2024-01-01T00:00:00Z"),
			notAfter = Instant.parse("2030-01-01T00:00:00Z"),
			type = TrustedCertificateType.CA,
		)
		val a = GlobalConfigEditState()
		val b = GlobalConfigEditState(trustedCertificates = listOf(cert))
		a.contentEquals(b) shouldBe true
	}

	test("appliedTo keeps the expiration date overrides and the trusted certificate references") {
		val base = GlobalConfig(
			validation = ValidationConfig(
				trustedCertificates = listOf(TrustedCertificateRef(path = "certs/root.pem", type = TrustedCertificateType.CA)),
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevel = AlgorithmConstraintLevel.WARN,
					expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01", "RSA:1900" to "2030-12-31"),
				),
			),
		)

		val validation = GlobalConfigEditState.from(base).copy(checkRevocation = false).appliedTo(base).validation

		validation.checkRevocation shouldBe false
		validation.trustedCertificates shouldBe base.validation.trustedCertificates
		validation.algorithmConstraints shouldBe base.validation.algorithmConstraints
	}

	test("appliedTo leaves the levels and dates a configuration does not set unset") {
		val base = GlobalConfig()

		val constraints = GlobalConfigEditState.from(base).copy(checkRevocation = false)
			.appliedTo(base).validation.algorithmConstraints

		constraints shouldBe AlgorithmConstraintsConfig()
	}

	test("appliedTo removes the levels and dates for expired algorithms, and nothing else, to follow the policy") {
		val base = GlobalConfig(
			disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160),
			validation = ValidationConfig(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				customPolicyPath = "/etc/omnisign/policy.xml",
				trustedCertificates = listOf(
					TrustedCertificateRef(path = "certs/root.pem", type = TrustedCertificateType.CA),
				),
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevel = AlgorithmConstraintLevel.WARN,
					expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
					expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01", "RSA:1900" to "2030-12-31"),
				),
			),
		)
		val form = GlobalConfigEditState.from(base)

		form.algorithmConstraints shouldBe base.validation.algorithmConstraints
		form.followValidationPolicy shouldBe false
		form.copy(followValidationPolicy = true).appliedTo(base) shouldBe form.appliedTo(base).let {
			it.copy(validation = it.validation.copy(algorithmConstraints = AlgorithmConstraintsConfig()))
		}
	}

	test("choosing to follow the validation policy is a change to save") {
		val state = GlobalConfigEditState(
			algorithmConstraints = AlgorithmConstraintsConfig(expirationLevel = AlgorithmConstraintLevel.WARN),
		)

		state.contentEquals(state.copy(followValidationPolicy = true)) shouldBe false
	}

	test("the default state is the one a configuration that sets nothing loads into, so it saves the same") {
		val state = GlobalConfigEditState()
		val loaded = GlobalConfigEditState.from(GlobalConfig())

		state.contentEquals(loaded) shouldBe true
		state.appliedTo(GlobalConfig()) shouldBe loaded.appliedTo(GlobalConfig())
	}

	test("appliedTo writes the renewal jobs and the daily job's settings with the global ones, and nothing else") {
		val app = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")), activeProfile = "work")
		val job = RenewalJob(name = "archive", globs = listOf("archive/*.pdf"))
		val scheduler = SchedulerConfig(
			cliExecutablePath = "/opt/omnisign/bin/OmniSign",
			runAtHour = 5,
			runAtMinute = 55,
			logFilePath = "renewal.log",
			stalenessNotificationEnabled = false,
			stalenessThresholdDays = 21,
		)
		val state = GlobalConfigEditState.from(
			config = app.global,
			renewalJobs = mapOf("archive" to job),
			schedulerConfig = scheduler,
		)
		val saved = state.appliedTo(app)
		val global = state.appliedTo(app.global)

		saved shouldBe app.copy(global = global, renewalJobs = mapOf("archive" to job), schedulerConfig = scheduler)
		state.copy(
			renewalJobs = emptyList(),
			schedulerHour = "",
			schedulerMinute = "",
			schedulerLogFile = " ",
			stalenessThresholdDays = "",
		).appliedTo(saved) shouldBe app.copy(
			global = global,
			schedulerConfig = SchedulerConfig(
				cliExecutablePath = scheduler.cliExecutablePath,
				stalenessNotificationEnabled = false,
			),
		)
	}

	test("toString does not show the TSA password") {
		GlobalConfigEditState(timestampPassword = Sensitive("secret123")).toString() shouldNotContain "secret123"
	}

	test("invalidFieldError names the first field out of its range, and nothing when every field is in range") {
		val valid = GlobalConfigEditState()

		valid.invalidFieldError.shouldBeNull()
		valid.copy(schedulerHour = "24").invalidFieldError shouldBe SettingsError.SchedulerTimeInvalid
		valid.copy(pkcs11ProbeTimeout = "0").invalidFieldError shouldBe SettingsError.Pkcs11ProbeTimeoutInvalid
		valid.copy(pkcs11ProbeTimeout = "121").invalidFieldError shouldBe SettingsError.Pkcs11ProbeTimeoutInvalid
		valid.copy(trustedListRefreshInterval = "0").invalidFieldError shouldBe
				SettingsError.TrustedListRefreshIntervalInvalid
		valid.copy(stalenessNotificationEnabled = true, stalenessThresholdDays = "0").invalidFieldError shouldBe
				SettingsError.StalenessThresholdInvalid
		valid.copy(schedulerMinute = "60", pkcs11ProbeTimeout = "0").invalidFieldError shouldBe
				SettingsError.SchedulerTimeInvalid
		valid.copy(timestampEnabled = true, timestampPassword = Sensitive("secret")).invalidFieldError shouldBe
				SettingsError.TsaPasswordNeedsUsername
		valid.copy(timestampEnabled = true, timestampPassword = Sensitive("secret"), timestampUsername = "u")
			.invalidFieldError.shouldBeNull()
	}

	test("invalidFieldError ignores the staleness threshold while its warning is off") {
		GlobalConfigEditState(stalenessNotificationEnabled = false, stalenessThresholdDays = "0")
			.invalidFieldError.shouldBeNull()
	}

	test("invalidFieldError ignores a TSA password without a username while the timestamp server section is off") {
		GlobalConfigEditState(timestampEnabled = false, timestampPassword = Sensitive("secret"))
			.invalidFieldError.shouldBeNull()
	}

	test("invalidFieldError takes a username of spaces only for none when a TSA password is entered") {
		GlobalConfigEditState(timestampEnabled = true, timestampUsername = "   ", timestampPassword = Sensitive("secret"))
			.invalidFieldError shouldBe SettingsError.TsaPasswordNeedsUsername
	}

	test("invalidFieldError refuses a scheduler log file that is not an absolute path, after the scheduler time") {
		val valid = GlobalConfigEditState()
		val absolute = Path("renew.log").absolutePathString()

		valid.copy(schedulerLogFile = "renew.log").invalidFieldError shouldBe SettingsError.SchedulerLogFileNotAbsolute
		valid.copy(schedulerLogFile = "logs/renew.log", pkcs11ProbeTimeout = "0").invalidFieldError shouldBe
				SettingsError.SchedulerLogFileNotAbsolute
		valid.copy(schedulerHour = "24", schedulerLogFile = "renew.log").invalidFieldError shouldBe
				SettingsError.SchedulerTimeInvalid
		valid.copy(schedulerLogFile = " $absolute ").invalidFieldError.shouldBeNull()
		valid.copy(schedulerLogFile = "  ").invalidFieldError.shouldBeNull()
	}

	test("from shows the configured proxy and whether its password is stored") {
		val proxy = HttpProxyConfig(host = "proxy.example", port = 3128, username = "alice", credentialKey = "key")

		val state = GlobalConfigEditState.from(GlobalConfig(proxy = proxy), hasStoredProxyPassword = true)

		state.proxy shouldBe ProxyEditState.from(proxy, hasStoredPassword = true)
	}

	test("appliedTo writes the proxy the form names, and none once its section is off") {
		val base = GlobalConfig(proxy = HttpProxyConfig(host = "old.example", port = 8080))
		val form = GlobalConfigEditState.from(base)
		val moved = form.copy(proxy = form.proxy.copy(host = "proxy.example", port = "3128"))

		form.appliedTo(base).proxy shouldBe base.proxy
		moved.appliedTo(base).proxy shouldBe HttpProxyConfig(host = "proxy.example", port = 3128)
		moved.copy(proxy = moved.proxy.copy(enabled = false)).appliedTo(base).proxy.shouldBeNull()
	}

	test("invalidFieldError names a proxy field it cannot save after every other field") {
		val badProxy = GlobalConfigEditState(proxy = ProxyEditState(enabled = true, host = "proxy.example", port = "0"))

		badProxy.invalidFieldError shouldBe SettingsError.ProxyPortInvalid
		badProxy.copy(pkcs11ProbeTimeout = "0").invalidFieldError shouldBe SettingsError.Pkcs11ProbeTimeoutInvalid
		badProxy.copy(timestampEnabled = true, timestampPassword = Sensitive("secret")).invalidFieldError shouldBe
				SettingsError.TsaPasswordNeedsUsername
	}

	test("contentEquals detects a change of the proxy") {
		val state = GlobalConfigEditState()

		state.contentEquals(state.copy(proxy = ProxyEditState(enabled = true))) shouldBe false
		state.contentEquals(state.copy(proxy = ProxyEditState())) shouldBe true
	}
})


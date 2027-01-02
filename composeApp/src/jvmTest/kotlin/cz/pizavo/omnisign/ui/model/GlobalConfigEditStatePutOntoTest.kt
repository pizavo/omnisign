package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AlgorithmDateKey
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import java.lang.reflect.Modifier
import kotlin.time.Instant

/**
 * Verifies [GlobalConfigEditState.putOnto], with which the settings dialog saves only what the user changed, for each
 * setting there is: a table holds a change of the user and one of another program to each of them. A test goes
 * through the properties of [GlobalConfigEditState] and fails for one that the table lacks, so that a setting added
 * later has to be given its place in [GlobalConfigEditState.putOnto] too.
 */
class GlobalConfigEditStatePutOntoTest : FunSpec({

	/**
	 * A setting that the user and another program both change.
	 *
	 * @property name What the setting is, for the message of a failure.
	 * @property mine The change the user makes in the form.
	 * @property theirs The change another program makes to the stored configuration, as its form shows it.
	 * @property saved What is saved once both changed it, from the stored form and from the user's: by default the
	 *   stored form with the user's change.
	 */
	class Setting(
		val name: String,
		val mine: (GlobalConfigEditState) -> GlobalConfigEditState,
		val theirs: (GlobalConfigEditState) -> GlobalConfigEditState,
		val saved: (stored: GlobalConfigEditState, form: GlobalConfigEditState) -> GlobalConfigEditState =
			{ stored, _ -> mine(stored) },
	)

	/** A renewal job of one file, whose buffer is there to be changed. */
	fun job(name: String, days: Int = 90) =
		RenewalJob(name = name, globs = listOf("/docs/$name.pdf"), renewalBufferDays = days)

	/** A trusted list whose source is there to be changed. */
	fun list(name: String, host: String = "example.com") = CustomTrustedListConfig(name, "https://$host/$name.xml")

	/** A PKCS#11 library whose path is there to be changed. */
	fun library(name: String, folder: String = "/opt") = CustomPkcs11Library(name, "$folder/$name.so")

	val tsa = "https://tsa.example.com"
	val otherTsa = "https://tsa.example.org"
	val md5 = AlgorithmDateKey.of("MD5", null)
	val sha1 = AlgorithmDateKey.of("SHA1", null)

	val loadedConfig = AppConfig(
		global = GlobalConfig(
			disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL, HashAlgorithm.RIPEMD160),
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA, EncryptionAlgorithm.PLAIN_ECDSA),
			timestampServer = TimestampServerConfig(
				url = tsa,
				username = "alice",
				credentialKey = TimestampServerConfig.credentialKeyFor(tsa, "alice"),
				timeout = 5_000,
			),
			proxy = HttpProxyConfig(
				host = "proxy.example",
				port = 3128,
				username = "alice",
				credentialKey = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice"),
				bypassHosts = listOf("localhost"),
			),
			validation = ValidationConfig(
				customTrustedLists = listOf(list("a"), list("b"), list("c")),
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationDateOverrides = mapOf(md5.text to "2030-01-01"),
				),
			),
			customPkcs11Libraries = listOf(library("a"), library("b"), library("c")),
		),
		renewalJobs = listOf("a", "b", "c").associateWith { job(it) },
		schedulerConfig = SchedulerConfig(cliExecutablePath = "/opt/omnisign/a", runAtHour = 3, runAtMinute = 30),
	)
	val loaded = GlobalConfigEditState.from(
		config = loadedConfig.global,
		renewalJobs = loadedConfig.renewalJobs,
		schedulerConfig = loadedConfig.schedulerConfig,
	)

	/** The timestamp server another program chose, with a timeout and a hash algorithm of its own. */
	fun otherServer(form: GlobalConfigEditState) = form.copy(
		timestampUrl = otherTsa,
		timestampUsername = "bob",
		loadedTimestampServer = TimestampServerConfig(
			url = otherTsa,
			username = "bob",
			credentialKey = TimestampServerConfig.credentialKeyFor(otherTsa, "bob"),
			timeout = 7_000,
			hashAlgorithm = HashAlgorithm.SHA384,
		),
		timestampTimeout = "7000",
		timestampHashAlgorithm = HashAlgorithm.SHA384,
	)

	/** [stored] with every field of the timestamp server as [form] has it. */
	fun serverOfForm(stored: GlobalConfigEditState, form: GlobalConfigEditState) = stored.copy(
		timestampEnabled = form.timestampEnabled,
		timestampUrl = form.timestampUrl,
		timestampUsername = form.timestampUsername,
		timestampPassword = form.timestampPassword,
		loadedTimestampServer = form.loadedTimestampServer,
		timestampTimeout = form.timestampTimeout,
		timestampHashAlgorithm = form.timestampHashAlgorithm,
	)

	/** The proxy another program chose, with other hosts that are reached directly. */
	fun otherProxy(form: GlobalConfigEditState) = form.copy(
		proxy = ProxyEditState.from(
			HttpProxyConfig(
				host = "other.example",
				port = 8080,
				username = "bob",
				credentialKey = HttpProxyConfig.credentialKeyFor("other.example", 8080, "bob"),
				bypassHosts = listOf("*.internal.example"),
			),
		),
	)

	/** [stored] with the proxy as [form] has it, but for the hosts reached directly. */
	fun proxyOfForm(stored: GlobalConfigEditState, form: GlobalConfigEditState) =
		stored.copy(proxy = form.proxy.copy(bypassHosts = stored.proxy.bypassHosts))

	/** A setting in which the user changes one thing about the timestamp server, and another program all of it. */
	fun server(name: String, mine: (GlobalConfigEditState) -> GlobalConfigEditState) =
		Setting(name, mine, ::otherServer, ::serverOfForm)

	/** A setting in which the user changes one thing about the proxy, and another program all of it. */
	fun proxy(name: String, mine: (ProxyEditState) -> ProxyEditState) =
		Setting(name, { it.copy(proxy = mine(it.proxy)) }, ::otherProxy, ::proxyOfForm)

	/** A setting with two values, which both switch over. */
	fun switch(name: String, change: (GlobalConfigEditState) -> GlobalConfigEditState) = Setting(name, change, change)

	/** A setting that only the form has, as no configuration holds it. */
	fun formOnly(name: String, mine: (GlobalConfigEditState) -> GlobalConfigEditState) = Setting(name, mine, { it })

	val staged = PendingTrustedCert(
		source = "ca.pem",
		type = TrustedCertificateType.CA,
		bytes = byteArrayOf(1),
		fingerprint = "sha256-new",
		subjectDN = "CN=new",
		notAfter = Instant.parse("2030-01-01T00:00:00Z"),
	)

	val settings = listOf(
		Setting(
			"the hash algorithm",
			mine = { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) },
			theirs = { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) },
		),
		Setting(
			"the encryption algorithm",
			mine = { it.copy(defaultEncryptionAlgorithm = EncryptionAlgorithm.ECDSA) },
			theirs = { it.copy(defaultEncryptionAlgorithm = EncryptionAlgorithm.RSA) },
		),
		Setting(
			"the signature timestamp",
			mine = { it.copy(addSignatureTimestamp = true, addArchivalTimestamp = false) },
			theirs = { it.copy(addSignatureTimestamp = true, addArchivalTimestamp = true) },
		),
		Setting(
			"the archival timestamp",
			mine = { it.copy(addSignatureTimestamp = true, addArchivalTimestamp = true) },
			theirs = { it.copy(addSignatureTimestamp = true, addArchivalTimestamp = false) },
		),
		Setting(
			"the disabled hash algorithms",
			mine = { it.copy(disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.SHA3_256)) },
			theirs = { it.copy(disabledHashAlgorithms = it.disabledHashAlgorithms + HashAlgorithm.SHA3_384) },
			saved = { stored, _ ->
				stored.copy(
					disabledHashAlgorithms =
						setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.SHA3_256, HashAlgorithm.SHA3_384),
				)
			},
		),
		Setting(
			"the disabled encryption algorithms",
			mine = { it.copy(disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA)) },
			theirs = {
				it.copy(
					disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.PLAIN_ECDSA, EncryptionAlgorithm.EDDSA),
				)
			},
			saved = { stored, _ -> stored.copy(disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.EDDSA)) },
		),
		server("whether there is a timestamp server") { it.copy(timestampEnabled = false) },
		server("the timestamp server's URL") { it.copy(timestampUrl = "https://tsa.example.net") },
		server("the timestamp server's username") { it.copy(timestampUsername = "carol") },
		server("the timestamp server's password") { it.copy(timestampPassword = Sensitive("secret")) },
		Setting("the timestamp server's timeout", { it.copy(timestampTimeout = "9000") }, ::otherServer),
		Setting(
			"the timestamp server's hash algorithm",
			{ it.copy(timestampHashAlgorithm = HashAlgorithm.SHA256) },
			::otherServer,
		),
		formOnly("whether a password is stored") { it.copy(hasStoredPassword = true) },
		Setting("the OCSP timeout", { it.copy(ocspTimeout = "1") }, { it.copy(ocspTimeout = "2") }),
		Setting("the CRL timeout", { it.copy(crlTimeout = "1") }, { it.copy(crlTimeout = "2") }),
		proxy("whether there is a proxy") { it.copy(enabled = false) },
		proxy("the proxy's host") { it.copy(host = "proxy.example.net") },
		proxy("the proxy's port") { it.copy(port = "3129") },
		proxy("the proxy's username") { it.copy(username = "carol") },
		proxy("the proxy's password") { it.copy(password = Sensitive("secret")) },
		Setting(
			"the hosts reached without the proxy",
			{ it.copy(proxy = it.proxy.copy(bypassHosts = "localhost, 127.0.0.1")) },
			::otherProxy,
		),
		Setting(
			"the validation policy",
			mine = { it.copy(validationPolicyType = ValidationPolicyType.CUSTOM_FILE) },
			theirs = { it.copy(customPolicyPath = "/policies/theirs.xml") },
			saved = { stored, form ->
				stored.copy(validationPolicyType = form.validationPolicyType, customPolicyPath = form.customPolicyPath)
			},
		),
		Setting(
			"the file of the validation policy",
			mine = { it.copy(customPolicyPath = "/policies/mine.xml") },
			theirs = { it.copy(customPolicyPath = "/policies/theirs.xml") },
		),
		switch("the revocation check") { it.copy(checkRevocation = false) },
		switch("expired certificates") { it.copy(allowExpiredCertificate = true) },
		switch("the EU list") { it.copy(useEuLotl = false) },
		switch("the alert for the EU list") { it.copy(alertIfNotEuLotl = true) },
		Setting(
			"following the validation policy for expired algorithms",
			mine = { it.followingValidationPolicy() },
			theirs = {
				it.copy(
					algorithmConstraints = it.algorithmConstraints.copy(
						expirationLevel = AlgorithmConstraintLevel.WARN,
					),
				)
			},
		),
		Setting(
			"the date of an expired algorithm",
			mine = { it.copy(chosenAlgorithmDates = mapOf(md5 to LocalDate(2031, 1, 1))) },
			theirs = {
				it.copy(
					algorithmConstraints = it.algorithmConstraints.copy(
						expirationDateOverrides = mapOf(md5.text to "2032-01-01", sha1.text to "2033-01-01"),
					),
				)
			},
		),
		Setting(
			"the trusted lists",
			mine = { it.copy(customTrustedLists = listOf(list("b", "mine.example"), list("c"), list("d"))) },
			theirs = {
				it.copy(customTrustedLists = listOf(list("a"), list("b", "theirs"), list("c", "theirs"), list("e")))
			},
			saved = { stored, _ ->
				stored.copy(
					customTrustedLists = listOf(list("b", "mine.example"), list("c", "theirs"), list("e"), list("d")),
				)
			},
		),
		Setting(
			"the PKCS#11 libraries",
			mine = { it.copy(customPkcs11Libraries = listOf(library("b", "/mine"), library("c"), library("d"))) },
			theirs = {
				it.copy(
					customPkcs11Libraries =
						listOf(library("a"), library("b", "/theirs"), library("c", "/theirs"), library("e")),
				)
			},
			saved = { stored, _ ->
				stored.copy(
					customPkcs11Libraries =
						listOf(library("b", "/mine"), library("c", "/theirs"), library("e"), library("d")),
				)
			},
		),
		Setting(
			"the renewal jobs",
			mine = { it.copy(renewalJobs = listOf(job("b", 10), job("c"), job("d"))) },
			theirs = { it.copy(renewalJobs = listOf(job("a"), job("b", 20), job("c", 20), job("e"))) },
			saved = { stored, _ -> stored.copy(renewalJobs = listOf(job("b", 10), job("c", 20), job("e"), job("d"))) },
		),
		formOnly("the certificates staged to be added") { it.copy(pendingTrustedCertAdds = listOf(staged)) },
		formOnly("the certificates staged to be removed") { it.copy(pendingTrustedCertRemovals = setOf("sha256-old")) },
		Setting("the PKCS#11 timeout", { it.copy(pkcs11ProbeTimeout = "11") }, { it.copy(pkcs11ProbeTimeout = "12") }),
		Setting(
			"the refresh of the trusted lists",
			{ it.copy(trustedListRefreshInterval = "11") },
			{ it.copy(trustedListRefreshInterval = "12") },
		),
		Setting(
			"the program of the daily job",
			{ it.copy(schedulerCliPath = "/opt/mine") },
			{ it.copy(schedulerCliPath = "/opt/theirs") },
		),
		Setting(
			"the hour of the daily job",
			mine = { it.copy(schedulerHour = "4") },
			theirs = { it.copy(schedulerHour = "5", schedulerMinute = "50") },
			saved = { stored, form ->
				stored.copy(schedulerHour = form.schedulerHour, schedulerMinute = form.schedulerMinute)
			},
		),
		Setting(
			"the minute of the daily job",
			mine = { it.copy(schedulerMinute = "40") },
			theirs = { it.copy(schedulerHour = "5", schedulerMinute = "50") },
			saved = { stored, form ->
				stored.copy(schedulerHour = form.schedulerHour, schedulerMinute = form.schedulerMinute)
			},
		),
		Setting(
			"the log file of the daily job",
			{ it.copy(schedulerLogFile = "/var/log/mine.log") },
			{ it.copy(schedulerLogFile = "/var/log/theirs.log") },
		),
		formOnly("the request to switch the daily job on") { it.copy(schedulerSwitchOn = true) },
		switch("the staleness warning") { it.copy(stalenessNotificationEnabled = false) },
		Setting(
			"the days until the staleness warning",
			{ it.copy(stalenessThresholdDays = "11") },
			{ it.copy(stalenessThresholdDays = "12") },
		),
		formOnly("the title bar") { it.copy(useNativeTitleBar = true) },
	)

	val noSettings = listOf<(GlobalConfigEditState) -> GlobalConfigEditState>(
		{
			it.copy(
				trustedCertificates = listOf(
					TrustedCertificate(
						fingerprint = "sha256-ca",
						subjectDN = "CN=ca",
						notBefore = Instant.parse("2024-01-01T00:00:00Z"),
						notAfter = Instant.parse("2030-01-01T00:00:00Z"),
						type = TrustedCertificateType.CA,
					),
				),
			)
		},
		{ it.copy(trustedCertsAvailable = false) },
		{ it.copy(trustedCertsReadError = LocalizableText.Literal("unreadable")) },
		{ it.copy(trustedCertAddError = TrustedCertAddError.AlreadyTrusted) },
		{ it.copy(availableProfiles = listOf("work")) },
		{ it.copy(activeProfile = "work") },
		{ it.copy(schedulerAutoDetectedPath = "/opt/omnisign/b") },
		{ it.copy(schedulerStatus = SchedulerStatus.INSTALLED) },
		{ it.copy(schedulerInstallPending = true) },
		{ it.copy(schedulerNeedsLingering = true) },
		{ it.copy(renewalRunRecord = RenewalRunRecord(Instant.fromEpochSeconds(0), RenewalRunOutcome.SUCCESS)) },
		{ it.copy(renewalRunInFlight = true) },
		{ it.copy(saving = true) },
		{ it.copy(error = SettingsError.SchedulerTimeInvalid) },
		{ it.copy(tlAddError = "no list") },
		{ it.copy(renewalJobAddError = RenewalJobAddError.GlobRequired) },
		{ it.copy(showNativeTitleBarOption = true) },
		{ it.copy(loadedTimestampServer = null) },
	)

	val fields = GlobalConfigEditState::class.java.declaredFields
		.filterNot { Modifier.isStatic(it.modifiers) }
		.onEach { it.isAccessible = true }

	/** The names of the properties in which [form] differs from the one that was loaded. */
	fun changedIn(form: GlobalConfigEditState): Set<String> =
		fields.filter { it.get(form) != it.get(loaded) }.map { it.name }.toSet()

	/** The stored form once another program changed every setting of the table that it can. */
	val changedByOthers = settings.fold(loaded) { form, setting -> setting.theirs(form) }
		.copy(availableProfiles = listOf("theirs"), activeProfile = "theirs")

	test("every property of the form is a setting of the table or no setting at all") {
		for (setting in settings) {
			withClue(setting.name) { setting.mine(loaded).contentEquals(loaded) shouldBe false }
		}
		for (change in noSettings) {
			withClue(changedIn(change(loaded)).joinToString()) { change(loaded).contentEquals(loaded) shouldBe true }
		}

		val known = settings.flatMap { changedIn(it.mine(loaded)) } + noSettings.flatMap { changedIn(it(loaded)) } +
			"algorithmConstraints"
		(fields.map { it.name } - known.toSet()).shouldBeEmpty()
	}

	test("a setting the user left alone is saved as it is stored by then") {
		for (setting in settings) {
			withClue(setting.name) {
				loaded.putOnto(stored = setting.theirs(loaded), loaded = loaded) shouldBe setting.theirs(loaded)
			}
		}
		loaded.putOnto(stored = changedByOthers, loaded = loaded) shouldBe changedByOthers
	}

	test("a setting the user changed is saved as in the form, with every other one as it is stored by then") {
		for (setting in settings) {
			val form = setting.mine(loaded)
			withClue(setting.name) {
				form.putOnto(stored = changedByOthers, loaded = loaded) shouldBe setting.saved(changedByOthers, form)
			}
		}
	}

	test("while nobody else changed anything, the form is saved as it is") {
		for (setting in settings) {
			val form = setting.mine(loaded)
			withClue(setting.name) { form.putOnto(stored = loaded, loaded = loaded) shouldBe form }
		}
	}

	test("a login entered for the timestamp server keeps the timeout and the hash another program gave it") {
		val tuned = loaded.copy(timestampTimeout = "7000", timestampHashAlgorithm = HashAlgorithm.SHA256)
		val form = loaded.copy(timestampPassword = Sensitive("secret"))

		form.putOnto(stored = tuned, loaded = loaded) shouldBe
			form.copy(timestampTimeout = "7000", timestampHashAlgorithm = HashAlgorithm.SHA256)
	}

	test("a password goes with the server it was stored for, whichever of the two servers is saved") {
		val timeoutChanged = loaded.copy(timestampTimeout = "9000").putOnto(changedByOthers, loaded)
		timeoutChanged.savedTimestampServer shouldBe changedByOthers.loadedTimestampServer?.copy(timeout = 9_000)

		val renamed = loaded.copy(timestampUsername = "carol").putOnto(changedByOthers, loaded)
		renamed.savedTimestampServer shouldBe loadedConfig.global.timestampServer?.copy(username = "carol")

		val sent = loaded.copy(timestampUrl = otherTsa).putOnto(changedByOthers, loaded)
		sent.savedTimestampServer?.credentialKey shouldBe null
	}

	test("a password goes with the proxy it was stored for, whichever of the two proxies is saved") {
		val bypassChanged = loaded.copy(proxy = loaded.proxy.copy(bypassHosts = "mine"))
			.putOnto(changedByOthers, loaded)
		bypassChanged.proxy.saved shouldBe changedByOthers.proxy.loaded?.copy(bypassHosts = listOf("mine"))

		val renamed = loaded.copy(proxy = loaded.proxy.copy(username = "bob")).putOnto(changedByOthers, loaded)
		renamed.proxy.saved shouldBe HttpProxyConfig(
			host = "proxy.example",
			port = 3128,
			username = "bob",
			credentialKey = null,
			bypassHosts = listOf("*.internal.example"),
		)
	}

	test("the hosts reached directly stay those of the form when nobody else's proxy is stored any more") {
		val withoutProxy = loaded.copy(proxy = ProxyEditState.from(null))

		loaded.copy(proxy = loaded.proxy.copy(port = "3129")).putOnto(withoutProxy, loaded).proxy.saved
			.shouldBe(loadedConfig.global.proxy?.copy(port = 3129, credentialKey = null))
		loaded.copy(proxy = loaded.proxy.copy(bypassHosts = "mine")).putOnto(withoutProxy, loaded)
			.proxy.saved shouldBe null
	}
})

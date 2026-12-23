package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that [withoutServerInternals] leaves out the PKCS#11 libraries and every path on the
 * server's file system, in the global settings and in each profile, the proxy of the server's
 * online requests, and the credentials a URL may hold, and keeps everything else.
 */
class ServerInternalsTest : FunSpec({

	val webList = CustomTrustedListConfig(name = "web", source = "https://tl.example.org/tl.xml")
	val upperCaseWebList = CustomTrustedListConfig(name = "upper", source = "HTTP://tl.example.org/tl.xml")
	val fileList = CustomTrustedListConfig(name = "file", source = "file:///srv/omnisign/tl.xml")
	val barePathList = CustomTrustedListConfig(name = "bare", source = "/srv/omnisign/tl.xml")
	val pinnedList = CustomTrustedListConfig(
		name = "pinned",
		source = "https://tl.example.org/pinned.xml",
		signingCertPath = "/srv/omnisign/tl-signer.pem",
	)
	val inlineCertificate = TrustedCertificateRef(inline = "MIIB", type = TrustedCertificateType.CA)
	val fileCertificate = TrustedCertificateRef(path = "certs/ca.pem", type = TrustedCertificateType.TSA)

	/** Validation settings that hold one of each kind of path, beside the settings that are no path. */
	fun validationWithPaths(policyPath: String) = ValidationConfig(
		policyType = ValidationPolicyType.CUSTOM_FILE,
		customPolicyPath = policyPath,
		checkRevocation = false,
		customTrustedLists = listOf(webList, fileList, barePathList, pinnedList, upperCaseWebList),
		trustedCertificates = listOf(fileCertificate, inlineCertificate),
	)

	val timestampServer = TimestampServerConfig(url = "https://tsa.example.org", username = "seal")

	val config = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA384,
			timestampServer = timestampServer,
			validation = validationWithPaths("/srv/omnisign/policy.xml"),
			customPkcs11Libraries = listOf(CustomPkcs11Library(name = "hsm", path = "/opt/hsm/lib/libhsm.so")),
			pkcs11ProbeTimeoutSeconds = 45,
			trustedListRefreshIntervalHours = 8,
		),
		profiles = mapOf(
			"archive" to ProfileConfig(
				name = "archive",
				description = "Archival",
				hashAlgorithm = HashAlgorithm.SHA512,
				validation = validationWithPaths("/srv/omnisign/archive-policy.xml"),
			),
			"plain" to ProfileConfig(name = "plain"),
		),
		activeProfile = "archive",
		tlDrafts = mapOf("draft" to CustomTrustedListDraft(name = "draft")),
		renewalJobs = mapOf(
			"nightly" to RenewalJob(
				name = "nightly",
				globs = listOf("/srv/archive/**/*.pdf"),
				logFile = "/var/log/omnisign-nightly.log",
			),
		),
		schedulerConfig = SchedulerConfig(
			cliExecutablePath = "/opt/omnisign/bin/omnisign",
			runAtHour = 4,
			logFilePath = "/var/log/omnisign-renewal.log",
			stalenessThresholdDays = 9,
		),
	)

	/** The configuration as the export leaves it, made in each test, so that a failure fails that test. */
	fun exported() = config.withoutServerInternals()

	test("the global settings lose their PKCS#11 libraries and keep the settings that are no path") {
		exported().global.customPkcs11Libraries.shouldBeEmpty()
		exported().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
		exported().global.timestampServer shouldBe timestampServer
		exported().global.pkcs11ProbeTimeoutSeconds shouldBe 45
		exported().global.trustedListRefreshIntervalHours shouldBe 8
	}

	test("the global settings lose the proxy of the server's online requests, its password included") {
		val proxied = config.withOutboundProxy(
			OutboundProxyConfig(host = "proxy.example", port = 3128, username = "alice"),
			Sensitive("s3cret"),
		)

		proxied.withoutServerInternals().global.proxy.shouldBeNull()
		proxied.withoutServerInternals().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("a custom validation policy keeps its type without its file, in the global settings and a profile") {
		listOf(exported().global.validation, exported().profiles.getValue("archive").validation!!).forEach {
			it.customPolicyPath.shouldBeNull()
			it.policyType shouldBe ValidationPolicyType.CUSTOM_FILE
			it.checkRevocation shouldBe false
		}
	}

	test("only the trusted lists fetched from a web address without a signing certificate are kept") {
		listOf(exported().global.validation, exported().profiles.getValue("archive").validation!!).forEach {
			it.customTrustedLists shouldBe listOf(webList, upperCaseWebList)
		}
	}

	test("a trusted certificate given by its path is left out, and one given inline is kept") {
		listOf(exported().global.validation, exported().profiles.getValue("archive").validation!!).forEach {
			it.trustedCertificates shouldBe listOf(inlineCertificate)
		}
	}

	test("the profiles keep what is no path, and one without validation settings stays without them") {
		val archive = exported().profiles.getValue("archive")
		archive.description shouldBe "Archival"
		archive.hashAlgorithm shouldBe HashAlgorithm.SHA512
		exported().profiles.getValue("plain") shouldBe ProfileConfig(name = "plain")
		exported().profiles.keys shouldBe setOf("archive", "plain")
		exported().activeProfile shouldBe "archive"
	}

	test("the trusted-list drafts and the renewal jobs are left out") {
		exported().tlDrafts.shouldBeEmpty()
		exported().renewalJobs.shouldBeEmpty()
	}

	test("the scheduler loses its program and log file and keeps its time and staleness settings") {
		exported().schedulerConfig shouldBe SchedulerConfig(runAtHour = 4, stalenessThresholdDays = 9)
	}

	test("a configuration without server internals is exported as it is") {
		val plain = AppConfig(
			global = GlobalConfig(validation = ValidationConfig(customTrustedLists = listOf(webList))),
			profiles = mapOf("plain" to ProfileConfig(name = "plain", validation = ValidationConfig())),
		)
		plain.withoutServerInternals() shouldBe plain
	}

	val sharedWeb = CustomTrustedListConfig(name = "shared", source = "https://tl.example.org/shared.xml")
	val sharedFile = CustomTrustedListConfig(name = "shared", source = "file:///srv/omnisign/shared.xml")
	val replacedWeb = CustomTrustedListConfig(name = "web", source = "https://tl.example.org/replaced.xml")
	val shadowing = AppConfig(
		global = GlobalConfig(validation = ValidationConfig(customTrustedLists = listOf(sharedWeb, webList))),
		profiles = mapOf(
			"local" to ProfileConfig(
				name = "local",
				validation = ValidationConfig(customTrustedLists = listOf(sharedFile)),
			),
			"replacing" to ProfileConfig(
				name = "replacing",
				validation = ValidationConfig(customTrustedLists = listOf(replacedWeb)),
			),
			"inheriting" to ProfileConfig(name = "inheriting"),
		),
	)

	/** The custom trusted lists [config] trusts under the profile [name], or under the global settings alone. */
	fun trustedLists(config: AppConfig, name: String?): List<CustomTrustedListConfig> =
		ResolvedConfig.resolve(config.global, name?.let { config.profiles.getValue(it) }, null)
			.getOrNull().shouldNotBeNull().validation.customTrustedLists

	test("a global trusted list that a profile replaces with one read from a file on the server is left out too") {
		val exported = shadowing.withoutServerInternals()
		exported.global.validation.customTrustedLists shouldBe listOf(webList)
		exported.profiles.getValue("local").validation!!.customTrustedLists.shouldBeEmpty()
		exported.profiles.getValue("replacing").validation!!.customTrustedLists shouldBe listOf(replacedWeb)
	}

	test("no profile trusts a list after the export that it did not trust on the server") {
		val exported = shadowing.withoutServerInternals()
		(listOf(null) + shadowing.profiles.keys).forEach { name ->
			trustedLists(shadowing, name).containsAll(trustedLists(exported, name)) shouldBe true
		}
		trustedLists(exported, "local") shouldBe listOf(webList)
	}

	val sharedPath = sharedFile.copy(source = "/srv/omnisign/shared.xml")

	/** Checks that [config] trusts no list named `shared` after the export, and nowhere more than on the server. */
	fun shouldLeaveOutShared(config: AppConfig) {
		val exported = config.withoutServerInternals()
		(listOf(null) + config.profiles.keys).forEach { name ->
			trustedLists(config, name).containsAll(trustedLists(exported, name)) shouldBe true
			trustedLists(exported, name).map { it.name } shouldNotContain "shared"
		}
	}

	test("a list that a later global list of the same name read from a file replaced is left out everywhere") {
		shouldLeaveOutShared(
			AppConfig(
				global = GlobalConfig(
					validation = ValidationConfig(customTrustedLists = listOf(sharedWeb, webList, sharedPath)),
				),
				profiles = mapOf(
					"inheriting" to ProfileConfig(name = "inheriting"),
					"own" to ProfileConfig(
						name = "own",
						validation = ValidationConfig(customTrustedLists = listOf(replacedWeb)),
					),
				),
			),
		)
	}

	listOf(
		"https://user:secret@tl.example.org/shared.xml",
		"https://secret@tl.example.org/shared.xml",
		"HTTPS://tl.example.org/shared.xml?token=secret",
		"https://user:se/cret@tl.example.org/shared.xml",
		"https://AAAA/ZZZZ==@tl.example.org/shared.xml",
		"https://user:/ZZZZ@tl.example.org/shared.xml",
		"https://user:12?34@tl.example.org/shared.xml",
	).forEach { source ->
		test("the list downloaded from $source is left out with every list of its name") {
			val keyed = ValidationConfig(customTrustedLists = listOf(sharedWeb.copy(source = source), webList))
			val plain = ValidationConfig(customTrustedLists = listOf(sharedWeb, webList))

			shouldLeaveOutShared(
				AppConfig(
					global = GlobalConfig(validation = keyed),
					profiles = mapOf("replacing" to ProfileConfig(name = "replacing", validation = plain)),
				),
			)
			shouldLeaveOutShared(
				AppConfig(
					global = GlobalConfig(validation = plain),
					profiles = mapOf("keyed" to ProfileConfig(name = "keyed", validation = keyed)),
				),
			)
		}
	}

	test("a timestamp server stays without the credentials in its URL, in the global settings and a profile") {
		val keyed = timestampServer.copy(url = "https://seal:secret@tsa.example.org/tsr?key=secret")
		val withoutCredentials = AppConfig(
			global = GlobalConfig(timestampServer = keyed),
			profiles = mapOf("archive" to ProfileConfig(name = "archive", timestampServer = keyed)),
		).withoutServerInternals()

		val shown = timestampServer.copy(url = "https://...@tsa.example.org/tsr?...")
		withoutCredentials.global.timestampServer shouldBe shown
		withoutCredentials.profiles.getValue("archive").timestampServer shouldBe shown
	}

	test("a list that a later list of the same name read from a file replaced in one profile is left out too") {
		shouldLeaveOutShared(
			AppConfig(
				global = GlobalConfig(validation = ValidationConfig(customTrustedLists = listOf(webList))),
				profiles = mapOf(
					"twice" to ProfileConfig(
						name = "twice",
						validation = ValidationConfig(customTrustedLists = listOf(sharedWeb, sharedFile)),
					),
					"inheriting" to ProfileConfig(name = "inheriting"),
				),
			),
		)
	}
})

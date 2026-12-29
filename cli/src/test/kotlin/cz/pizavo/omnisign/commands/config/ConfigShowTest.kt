package cz.pizavo.omnisign.commands.config

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.cli.ProxyFallback
import cz.pizavo.omnisign.cli.followProxyEnvironment
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.mockk
import org.koin.dsl.module
import kotlin.time.Instant

/**
 * Behavioral tests for the [ConfigShow] command's rendering of the global configuration and its profiles.
 *
 * The distinction under test is between a value that is genuinely set and one that is merely
 * defaulted: an unset encryption algorithm reads as inferred from the key, an unset constraint level
 * names the DSS default it will fall back to, an unset validation setting names the built-in value it
 * falls back to, and a profile's unset validation policy reads as inherited. Collapsing the two would
 * let a user believe they had configured something they had not — and this command is where they
 * would go to check. For the same reason, the policy file of the custom validation policy is printed
 * wherever one is set, and only there, and no date of the policy's update is, which no setting changes. The
 * proxy names its source, as the environment may set it too.
 */
class ConfigShowTest : FunSpec({

	val getConfig: GetConfigUseCase = mockk()
	val trustStore: TrustStore = mockk()
	var proxyFallback: ProxyFallback = ProxyFallback.None

	extension(
		KoinExtension(
			module {
				single { getConfig }
				single { trustStore }
				factory<ProxyFallback> { proxyFallback }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(getConfig, trustStore)
		proxyFallback = ProxyFallback.None
		coEvery { trustStore.list(any()) } returns emptyList<TrustedCertificate>().right()
	}

	/** Run `config show` against [global] and return stdout. */
	suspend fun show(global: GlobalConfig = GlobalConfig()): String {
		coEvery { getConfig() } returns AppConfig(global = global).right()
		return Omnisign().test(listOf("config", "show")).stdout
	}

	test("prints the global defaults") {
		val output = show(
			GlobalConfig(
				defaultHashAlgorithm = HashAlgorithm.SHA512,
				defaultEncryptionAlgorithm = EncryptionAlgorithm.ECDSA,
			),
		)

		output shouldContain "APPLICATION CONFIGURATION"
		output shouldContain "Default hash algorithm      : SHA512"
		output shouldContain "Default encryption algorithm: ECDSA"
	}

	test("reports an unset encryption algorithm as inferred from the key") {
		val output = show(GlobalConfig(defaultEncryptionAlgorithm = null))

		output shouldContain "Default encryption algorithm: infer from key"
	}

	test("reports an unconfigured timestamp server as not set") {
		val output = show(GlobalConfig(timestampServer = null))

		output shouldContain "Timestamp server       : not set"
		output shouldNotContain "Timestamp hash alg."
	}

	test("prints the configured timestamp server url") {
		val output = show(
			GlobalConfig(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.com", timeout = 30000),
			),
		)

		output shouldContain "Timestamp server       : https://tsa.example.com"
		output shouldContain "Timestamp hash alg.    : SHA512"
	}

	test("prints the proxy's address, username and bypassed hosts, or that none is set") {
		val withProxy = show(
			GlobalConfig(
				proxy = HttpProxyConfig(
					host = "fd00::1",
					port = 3128,
					username = "alice",
					credentialKey = "alice@fd00::1:3128",
					bypassHosts = listOf("*.corp.example", "ocsp.example"),
				),
			),
		)
		val withoutProxy = show(GlobalConfig(proxy = null))

		withProxy shouldContain "Proxy                  : [fd00::1]:3128"
		withProxy shouldContain "Proxy username         : alice"
		withProxy shouldContain "Proxy bypassed for     : *.corp.example, ocsp.example"
		withoutProxy shouldContain "Proxy                  : not set"
		withoutProxy shouldNotContain "Proxy username"
		withoutProxy shouldNotContain "Proxy bypassed for"
	}

	test("says where the proxy comes from: config set, the Java properties or the environment") {
		val environment = mapOf(
			"http_proxy" to "http://alice:s3cret@proxy.example:3128",
			"NO_PROXY" to ".corp.example,10.0.0.0/8",
		)
		proxyFallback = followProxyEnvironment(environment, property = { null }, install = {}, warn = {})
		val fromEnvironment = show(GlobalConfig(proxy = null))
		val fromConfiguration = show(GlobalConfig(proxy = HttpProxyConfig(host = "own.example", port = 3128)))
		proxyFallback = ProxyFallback.JvmProperties
		val fromProperties = show(GlobalConfig(proxy = null))

		fromEnvironment shouldContain "Proxy                  : from the environment variables"
		fromEnvironment shouldContain "Proxy for http URLs    : alice@proxy.example:3128 (from http_proxy)"
		fromEnvironment shouldContain "Proxy for https URLs   : none"
		fromEnvironment shouldContain "Proxy bypassed for     : .corp.example, 10.0.0.0/8 (from NO_PROXY)"
		fromEnvironment shouldNotContain "s3cret"
		fromConfiguration shouldContain "Proxy                  : own.example:3128 (set with config set)"
		fromConfiguration shouldNotContain "proxy.example"
		fromConfiguration shouldNotContain "Proxy bypassed for"
		fromProperties shouldContain "Proxy                  : from the Java system properties"
		fromProperties shouldNotContain "Proxy for http"
	}

	test("says that no proxy is set when the environment names none the CLI can use") {
		proxyFallback = followProxyEnvironment(
			environment = mapOf("https_proxy" to "socks5://proxy.example:1080", "no_proxy" to "corp.example"),
			property = { null },
			install = {},
			warn = {},
		)

		val output = show(GlobalConfig(proxy = null))

		output shouldContain "Proxy                  : not set"
		output shouldNotContain "Proxy for http"
		output shouldNotContain "Proxy bypassed for"
	}

	test("lists no hosts reached without the proxy when the environment names none") {
		val environment = mapOf("https_proxy" to "http://proxy.example:3128")
		proxyFallback = followProxyEnvironment(environment, property = { null }, install = {}, warn = {})

		val output = show(GlobalConfig(proxy = null))

		output shouldContain "Proxy for http URLs    : none"
		output shouldContain "Proxy for https URLs   : proxy.example:3128 (from https_proxy)"
		output shouldNotContain "Proxy bypassed for"
	}

	test("prints the hash algorithm the timestamp server is set to") {
		val output = show(
			GlobalConfig(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.com", hashAlgorithm = HashAlgorithm.SHA384),
			),
		)

		output shouldContain "Timestamp hash alg.    : SHA384"
	}

	test("names the fallback for an unset algorithm constraint level") {
		val output = show(
			GlobalConfig(
				validation = ValidationConfig(
					algorithmConstraints = AlgorithmConstraintsConfig(expirationLevel = null),
				),
			),
		)

		output shouldContain
			"Algo expiry level      : default (${AlgorithmConstraintsConfig.DEFAULT.expirationLevel})"
	}

	test("prints a configured algorithm constraint level without the default marker") {
		val output = show(
			GlobalConfig(
				validation = ValidationConfig(
					algorithmConstraints = AlgorithmConstraintsConfig(
						expirationLevel = AlgorithmConstraintLevel.FAIL,
					),
				),
			),
		)

		output shouldContain "Algo expiry level      : FAIL"
	}

	test("names no policy update date, globally or for a profile") {
		val validation = ValidationConfig(
			algorithmConstraints = AlgorithmConstraintsConfig(
				expirationLevel = AlgorithmConstraintLevel.FAIL,
				expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
				policyUpdateDate = "2026-11-12",
				expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
			),
		)
		coEvery { getConfig() } returns AppConfig(
			global = GlobalConfig(validation = validation),
			profiles = mapOf("strict" to ProfileConfig(name = "strict", validation = validation)),
		).right()

		val output = Omnisign().test(listOf("config", "show")).stdout

		output shouldContain "Algo expiry after upd. : WARN"
		output shouldContain "After update   : WARN"
		output shouldNotContain "updated"
		output shouldNotContain "2026-11-12"
	}

	test("lists the per-algorithm expiry overrides when any are set") {
		val output = show(
			GlobalConfig(
				validation = ValidationConfig(
					algorithmConstraints = AlgorithmConstraintsConfig(
						expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
					),
				),
			),
		)

		output shouldContain "RIPEMD160"
		output shouldContain "2030-01-01"
	}

	test("names the built-in fallback for each validation setting the global configuration leaves unset") {
		val output = show(GlobalConfig(validation = ValidationConfig()))

		output shouldContain "Check revocation       : default (true)"
		output shouldContain "Validation policy      : default (${ValidationPolicyType.DEFAULT_ETSI})"
		output shouldContain "Use EU LOTL            : default (true)"
		output shouldContain "Alert not EU LOTL      : default (false)"
		output shouldContain "Sign expired cert      : default (false)"
		output shouldNotContain "Validation policy file"
	}

	test("prints the validation settings the global configuration sets without the default marker") {
		val output = show(
			GlobalConfig(
				validation = ValidationConfig(
					policyType = ValidationPolicyType.CUSTOM_FILE,
					checkRevocation = false,
					useEuLotl = false,
					alertIfNotEuLotl = true,
					allowExpiredCertificate = true,
				),
			),
		)

		output shouldContain "Check revocation       : false"
		output shouldContain "Validation policy      : CUSTOM_FILE"
		output shouldContain "Use EU LOTL            : false"
		output shouldContain "Alert not EU LOTL      : true"
		output shouldContain "Sign expired cert      : true"
	}

	test("reports a profile's unset validation policy as inherited") {
		coEvery { getConfig() } returns AppConfig(
			profiles = mapOf(
				"strict" to ProfileConfig(
					name = "strict",
					validation = ValidationConfig(
						algorithmConstraints = AlgorithmConstraintsConfig(expirationLevel = AlgorithmConstraintLevel.FAIL),
					),
				),
			),
		).right()

		val output = Omnisign().test(listOf("config", "show")).stdout

		output shouldContain "Val policy     : inherit"
		output shouldContain "Algo expiry    : FAIL"
		output shouldNotContain "Policy file"
	}

	test("prints the policy file the global configuration and a profile set for the custom validation policy") {
		coEvery { getConfig() } returns AppConfig(
			global = GlobalConfig(validation = ValidationConfig(customPolicyPath = "/policies/global.xml")),
			profiles = mapOf(
				"strict" to ProfileConfig(
					name = "strict",
					validation = ValidationConfig(
						policyType = ValidationPolicyType.CUSTOM_FILE,
						customPolicyPath = "/policies/strict.xml",
					),
				),
			),
		).right()

		val output = Omnisign().test(listOf("config", "show")).stdout

		output shouldContain "Validation policy file : /policies/global.xml"
		output shouldContain "Policy file    : /policies/strict.xml"
	}

	test("marks a PKCS#11 library whose path is empty or no valid path as not found") {
		val output = show(
			GlobalConfig(
				customPkcs11Libraries = listOf(
					CustomPkcs11Library(name = "empty", path = ""),
					CustomPkcs11Library(name = "invalid", path = "bad${Char(0)}name.so"),
				),
			),
		)

		output shouldContain "● empty  ⚠️  (file not found)"
		output shouldContain "● invalid  ⚠️  (file not found)"
		output shouldContain "    Path: bad"
	}

	test("shows a line break or an escape sequence in the subject of a trusted certificate as an escape") {
		val certificate = TrustedCertificate(
			fingerprint = "sha256-1a2b3c",
			subjectDN = "CN=Eve\n  ● CN=Root\u001B[2K",
			notBefore = Instant.parse("2026-01-01T00:00:00Z"),
			notAfter = Instant.parse("2036-01-01T00:00:00Z"),
			type = TrustedCertificateType.CA,
		)
		coEvery { trustStore.list(any()) } returns listOf(certificate).right()
		coEvery { getConfig() } returns AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work"))).right()

		val output = Omnisign().test(listOf("config", "show")).stdout

		output.lines().filter { "Eve" in it } shouldBe listOf(
			"      CN=Eve\\u000a  ● CN=Root\\u001b[2K  [CA]  sha256-1a2b3c",
			"  ● CN=Eve\\u000a  ● CN=Root\\u001b[2K  [CA]",
		)
		output shouldNotContain "\u001B"
	}

	test("reports a load failure and exits non-zero") {
		coEvery { getConfig() } returns
			ConfigurationError.loadFailed(details = "config file is not valid JSON").left()

		val result = Omnisign().test(listOf("config", "show"))

		result.statusCode shouldBe 1
		result.stderr.lines().first() shouldBe "❌ Failed to load configuration"
		result.stderr shouldContain "Details: config file is not valid JSON"
	}
})
